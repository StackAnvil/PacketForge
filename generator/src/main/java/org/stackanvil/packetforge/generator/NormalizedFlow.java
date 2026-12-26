package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.CodecFlow.*;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

/**
 * Lowers normalized Java into ordered effects. Keep the Java bindings for emission so that
 * helper boundaries, casts, allocation guards and value normalization survive analysis.
 * Every nested read becomes a temporary at its Java evaluation point.
 */
final class NormalizedFlow {
    private final List<String> fields;
    private final Map<String, MethodDeclaration> helpers = new HashMap<>();
    // Keep source identities across JavaParser clones without parsing printed codec expressions.
    static final DataKey<String> WIRE = new DataKey<>() {};
    static final DataKey<List<String>> COMPONENTS = new DataKey<>() {};
    private final Map<String, Port> ports = new HashMap<>();
    private final List<List<Statement>> fragments = new ArrayList<>();
    private int sequence;

    NormalizedFlow(List<String> fields, Collection<MethodDeclaration> methods) {
        this.fields = fields;
        for (var method : methods) helpers.put(method.getNameAsString(), method);
    }

    JavaFlowEmitter.Bodies lower(BlockStmt reader, BlockStmt writer) {
        var summary = SequenceFlow.match(reader, writer, fields);
        var input = new Body(false).regions(reader, summary);
        var output = new Body(true).regions(writer, summary);
        return JavaFlowEmitter.emitBound(new CodecFlow(input, output), fragments);
    }

    private Region bind(List<Statement> syntax, List<Step> effects) {
        fragments.add(List.copyOf(syntax));
        return new Region(fragments.size() - 1, effects);
    }

    private Port port(String shape) {
        return ports.computeIfAbsent(shape, key -> new Port(ports.size(), key));
    }

    private Port transfer(MethodCallExpr call) {
        if (!call.containsData(WIRE)) throw unknown(call);
        return port(call.getData(WIRE));
    }

    private static Unsupported unknown(Object node) {
        return new Unsupported("Unmodeled serialization expression: " + node);
    }

    private final class Body {
        final boolean writing;
        final List<Step> effects = new ArrayList<>();
        final Map<String, Value> arguments = new HashMap<>();
        final Set<String> active = new HashSet<>();
        String prefix = "";
        String buffer;

        Body(boolean writing) {
            this.writing = writing;
            buffer = writing ? "output" : "input";
        }

        Body(Body parent) {
            this(parent.writing);
            arguments.putAll(parent.arguments);
            active.addAll(parent.active);
            prefix = parent.prefix;
            buffer = parent.buffer;
        }

        List<Step> regions(BlockStmt body, Optional<SequenceFlow.Summary> summary) {
            List<Step> regions = new ArrayList<>();
            var statements = body.getStatements();
            int prefixLength = summary.map(s -> writing ? s.writerPrefix() : s.readerPrefix())
                    .orElse(statements.size());
            for (var statement : statements.subList(0, prefixLength)) {
                if (!writing
                        && statement instanceof ReturnStmt result
                        && statement == body.getStatement(statements.size() - 1))
                    construct(result.getExpression().orElseThrow(() -> unknown(statement)));
                else step(statement);
                regions.add(bind(List.of(statement), effects));
                effects.clear();
            }
            summary.ifPresent(sequence -> {
                var aggregate = new Variable(String.join(",", sequence.fields()), true);
                Step transfer = writing
                        ? new Write(sequence.port(), aggregate)
                        : new Read(new Target(aggregate, ""), sequence.port());
                regions.add(bind(statements.subList(prefixLength, statements.size()), List.of(transfer)));
            });
            return regions;
        }

        List<Step> steps(Statement statement) {
            if (statement instanceof BlockStmt block) {
                for (var stmt : block.getStatements()) step(stmt);
            } else step(statement);
            return effects;
        }

        Variable local(String name) {
            for (String field : fields)
                if (ImperativeContext.local(field).equals(name)) return new Variable(field, true);
            return new Variable(prefix + name, false);
        }

        Variable temp() {
            return new Variable("#" + sequence++, false);
        }

        void assign(Variable target, Value value) {
            effects.add(new Assign(new Target(target, ""), value));
        }

        Variable read(Port port) {
            if (writing) throw unknown(port);
            var target = temp();
            effects.add(new Read(new Target(target, ""), port));
            return target;
        }

        void step(Statement statement) {
            if (statement instanceof IfStmt branch) {
                effects.add(new Branch(
                        value(branch.getCondition()),
                        new Body(this).steps(branch.getThenStmt()),
                        branch.getElseStmt().map(s -> new Body(this).steps(s)).orElse(List.of())));
                return;
            }
            if (!(statement instanceof ExpressionStmt stmt)) throw unknown(statement);
            switch (stmt.getExpression()) {
                case VariableDeclarationExpr declaration -> {
                    for (var variable : declaration.getVariables()) {
                        var target = local(variable.getNameAsString());
                        variable.getInitializer().ifPresent(init -> assign(target, value(init)));
                    }
                }
                case AssignExpr assignment
                when assignment.getTarget() instanceof NameExpr name -> {
                    if (arguments.containsKey(name.getNameAsString())) throw unknown(assignment);
                    var target = local(name.getNameAsString());
                    var rhs = value(assignment.getValue());
                    switch (assignment.getOperator()) {
                        case ASSIGN -> assign(target, rhs);
                        case BINARY_OR -> assign(target, new Binary(Operator.OR, target, rhs));
                        default -> throw unknown(assignment);
                    }
                }
                case MethodCallExpr call -> procedure(call);
                default -> throw unknown(statement);
            }
        }

        void construct(Expression expression) {
            if (expression instanceof ConditionalExpr choice) {
                var yes = new Body(this);
                var no = new Body(this);
                yes.construct(choice.getThenExpr());
                no.construct(choice.getElseExpr());
                effects.add(new Branch(value(choice.getCondition()), yes.effects, no.effects));
            } else if (expression instanceof ObjectCreationExpr object
                    && object.getArguments().size() == fields.size()) {
                effects.add(new Construct(
                        fields, object.getArguments().stream().map(this::value).toList()));
            } else throw unknown(expression);
        }

        boolean usesBuffer(MethodCallExpr call) {
            return !call.getArguments().isEmpty() && call.getArgument(0).equals(JavaAst.name(buffer));
        }

        void procedure(MethodCallExpr call) {
            var scope = call.getScope().orElse(null);
            var method = call.getNameAsString();
            if (helpers.containsKey(method)) {
                helper(call);
                return;
            }
            if (writing
                    && scope != null
                    && usesBuffer(call)
                    && call.getArguments().size() == 2) {
                if (method.equals("encode")) {
                    effects.add(new Write(transfer(call), value(call.getArgument(1))));
                    return;
                }
                if (method.equals("write") && scope.equals(JavaAst.name("MovementCodecs"))) {
                    effects.add(new Write(port("MOVEMENT_DELTA"), new Member(value(call.getArgument(1)), "payload")));
                    return;
                }
            }
            if (writing
                    && method.equals("ifPresent")
                    && scope instanceof MethodCallExpr map
                    && map.getNameAsString().equals("map")
                    && map.getArgument(0) instanceof LambdaExpr mapper
                    && call.getArgument(0) instanceof LambdaExpr consumer) {
                Value optional = value(map.getScope().orElseThrow());
                var present = new Body(this);
                present.arguments.put(mapper.getParameter(0).getNameAsString(), optional);
                present.arguments.put(
                        consumer.getParameter(0).getNameAsString(),
                        present.value(mapper.getExpressionBody().orElseThrow()));
                effects.add(new Branch(present(optional), present.steps(consumer.getBody()), List.of()));
                return;
            }
            throw unknown(call);
        }

        Value present(Value v) {
            return new Binary(Operator.NE, v, new Constant(null));
        }

        Value value(Expression expression) {
            return switch (expression) {
                case NameExpr n -> arguments.getOrDefault(n.getNameAsString(), local(n.getNameAsString()));
                case EnclosedExpr e -> value(e.getInner());
                case CastExpr cast -> value(cast.getExpression());
                case BooleanLiteralExpr b -> new Constant(b.getValue());
                case IntegerLiteralExpr i -> new Constant(i.asNumber().intValue());
                case NullLiteralExpr ignored -> new Constant(null);
                case UnaryExpr u
                when u.getOperator() == UnaryExpr.Operator.MINUS && u.getExpression() instanceof IntegerLiteralExpr i ->
                    new Constant(-i.asNumber().intValue());
                case UnaryExpr u
                when u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT -> new Not(value(u.getExpression()));
                case FieldAccessExpr f -> new Constant(f.toString());
                case BinaryExpr b -> binary(b);
                case ConditionalExpr c -> choice(c);
                case MethodCallExpr call -> call(call);
                case ObjectCreationExpr object -> product(object);
                default -> throw unknown(expression);
            };
        }

        // The right operand can call a helper or consume input. Evaluate its effects
        // only on the path where Java would evaluate the expression.
        Value binary(BinaryExpr expression) {
            Operator op = JavaFlow.operator(expression.getOperator());
            Value left = value(expression.getLeft());
            if (op != Operator.LOGICAL_AND && op != Operator.LOGICAL_OR)
                return new Binary(op, left, value(expression.getRight()));
            var rhs = new Body(this);
            Value right = rhs.value(expression.getRight());
            if (rhs.effects.isEmpty()) return new Binary(op, left, right);
            var result = temp();
            rhs.assign(result, right);
            boolean or = op == Operator.LOGICAL_OR;
            var skip = List.<Step>of(new Assign(new Target(result, ""), new Constant(or)));
            effects.add(new Branch(left, or ? skip : rhs.effects, or ? rhs.effects : skip));
            return result;
        }

        Value choice(ConditionalExpr c) {
            var result = temp();
            var yes = new Body(this);
            var no = new Body(this);
            yes.assign(result, yes.value(c.getThenExpr()));
            no.assign(result, no.value(c.getElseExpr()));
            effects.add(new Branch(value(c.getCondition()), yes.effects, no.effects));
            return result;
        }

        Value product(ObjectCreationExpr object) {
            if (!object.containsData(COMPONENTS)) throw unknown(object);
            var names = object.getData(COMPONENTS);
            if (names.size() != object.getArguments().size()) throw unknown(object);
            return new Product(
                    names, object.getArguments().stream().map(this::value).toList());
        }

        Value call(MethodCallExpr call) {
            var method = call.getNameAsString();
            var scope = call.getScope().orElse(null);
            if (helpers.containsKey(method)) return helper(call);
            if (scope == null) throw unknown(call);
            if (method.equals("decode")
                    && usesBuffer(call)
                    && call.getArguments().size() == 1) return read(transfer(call));
            if (method.equals("read")
                    && scope.equals(JavaAst.name("MovementCodecs"))
                    && usesBuffer(call)
                    && call.getArguments().size() == 2) {
                var count = value(call.getArgument(1));
                return new Product(List.of("stepCount", "payload"), List.of(count, read(port("MOVEMENT_DELTA"))));
            }
            if (writing
                    && scope.equals(JavaAst.name("value"))
                    && fields.contains(method)
                    && call.getArguments().isEmpty()) return new Variable(method, true);
            if (method.equals("clamp")
                    && scope.equals(JavaAst.name("Math"))
                    && call.getArguments().size() == 3
                    && literalBound(call.getArgument(1))
                    && literalBound(call.getArgument(2))) return value(call.getArgument(0));
            if (method.equals("empty") && call.getArguments().isEmpty()) return new Constant(null);
            if (method.equals("of") && call.getArguments().isEmpty()) return new Constant(List.of());
            if (method.equals("of")
                    && call.getArguments().size() == 1
                    && scope.toString().equals("java.util.Optional")) return value(call.getArgument(0));
            if (method.equals("orElseThrow")) return value(scope);
            if (method.equals("isPresent")) return present(value(scope));
            if (call.getArguments().isEmpty()
                    && (scope instanceof MethodCallExpr
                            || scope instanceof NameExpr name && arguments.containsKey(name.getNameAsString())))
                return new Member(value(scope), method);
            throw unknown(call);
        }

        boolean literalBound(Expression bound) {
            return bound instanceof LiteralExpr
                    || bound instanceof UnaryExpr negative
                            && negative.getOperator() == UnaryExpr.Operator.MINUS
                            && negative.getExpression() instanceof LiteralExpr;
        }

        Value helper(MethodCallExpr call) {
            var method = helpers.get(call.getNameAsString());
            var nested = new Body(this);
            if (!nested.active.add(method.getNameAsString())
                    || method.getParameters().size() != call.getArguments().size()) throw unknown(call);
            nested.arguments.clear();
            nested.prefix = "#" + sequence++ + ".";
            for (int i = 0; i < method.getParameters().size(); i++) {
                var parameter = method.getParameter(i);
                if (parameter.getTypeAsString().equals("ByteBuf")) {
                    if (!call.getArgument(i).equals(JavaAst.name(buffer))) throw unknown(call);
                    nested.buffer = parameter.getNameAsString();
                } else {
                    var alias = temp();
                    assign(alias, value(call.getArgument(i)));
                    nested.arguments.put(parameter.getNameAsString(), alias);
                }
            }
            var body = method.getBody().orElseThrow();
            for (var statement : body.getStatements()) {
                if (statement instanceof ReturnStmt result
                        && statement == body.getStatement(body.getStatements().size() - 1)) {
                    var returned = nested.value(result.getExpression().orElseThrow());
                    effects.addAll(nested.effects);
                    return returned;
                }
                nested.step(statement);
            }
            effects.addAll(nested.effects);
            if (!method.getType().isVoidType()) throw unknown(call);
            return new Constant(null);
        }
    }
}
