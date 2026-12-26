package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Lower statements in evaluation order. Only sequence rules need to inspect both loop bodies together. */
final class FlowAnalyzer {
    private final List<String> fields;
    private final JavaFlowEmitter bindings;
    private int sequence;

    FlowAnalyzer(List<String> fields, JavaFlowEmitter bindings) {
        this.bindings = bindings;
        this.fields = fields;
    }

    JavaFlowEmitter.Bodies lower(BlockStmt reader, BlockStmt writer) {
        return lower(reader, writer, null, null);
    }

    JavaFlowEmitter.Bodies lower(
            BlockStmt reader, BlockStmt writer, MinecraftJavaAdapter decode, MinecraftJavaAdapter encode) {
        // A loop suffix or a fixed byte array is a single transfer with a checked inverse.
        Optional<SequenceFlow.Summary> sequence = Optional.empty();
        if (reader.findFirst(ArrayCreationExpr.class).isPresent()
                || reader.findFirst(DoStmt.class).isPresent()
                || reader.findFirst(ForStmt.class).isPresent()) {
            if (decode != null) reader.getStatements().forEach(decode::prepare);
            if (encode != null) writer.getStatements().forEach(encode::prepare);
            sequence = SequenceFlow.match(reader, writer, fields);
            decode = encode = null;
        }
        var input = new Body(false).analyze(reader, decode, sequence);
        var output = new Body(true).analyze(writer, encode, sequence);
        return bindings.emit(new CodecFlow.Program<>(input, output));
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

        List<Instruction<Statement>> analyze(
                BlockStmt body, MinecraftJavaAdapter prepare, Optional<SequenceFlow.Summary> summary) {
            var statements = body.getStatements();
            int prefixLength = summary.map(s -> writing ? s.writerPrefix() : s.readerPrefix())
                    .orElse(statements.size());
            var program = new ArrayList<Instruction<Statement>>();
            for (var statement : statements.subList(0, prefixLength)) {
                if (prepare != null) prepare.prepare(statement);
                if (!writing
                        && statement instanceof ReturnStmt result
                        && statement == body.getStatement(statements.size() - 1))
                    construct(result.getExpression().orElseThrow(() -> unknown(statement)));
                else step(statement);
                program.add(new Instruction<>(effects, List.of(statement)));
                effects.clear();
            }
            summary.ifPresent(sequence -> {
                var aggregate = new Variable(String.join(",", sequence.fields()), true);
                Step transfer = writing ? new Write(sequence.port(), aggregate) : new Read(aggregate, sequence.port());
                program.add(new Instruction<>(List.of(transfer), statements.subList(prefixLength, statements.size())));
            });
            return program;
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
            effects.add(new Assign(target, value));
        }

        Variable read(Port port) {
            if (writing) throw unknown(port);
            var target = temp();
            effects.add(new Read(target, port));
            return target;
        }

        // Arrow cases have no fall-through and evaluate the selector exactly once.
        private Dispatch dispatch(SwitchStmt selection) {
            if (!(value(selection.getSelector()) instanceof Variable selector))
                throw new Unsupported("Unsupported loop or switch");
            List<Arm> arms = new ArrayList<>();
            List<Step> fallback = List.of();
            for (var entry : selection.getEntries()) {
                if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP
                        || entry.getStatements().size() != 1
                        || entry.getGuard().isPresent()) throw new Unsupported("Unsupported loop or switch");
                var body = new Body(this).steps(entry.getStatement(0));
                if (entry.getLabels().isEmpty()) fallback = body;
                else if (entry.getLabels().size() == 1 && entry.getLabels().get(0) instanceof IntegerLiteralExpr tag)
                    arms.add(new Arm(tag.asNumber().intValue(), body));
                else throw new Unsupported("Unsupported loop or switch");
            }
            return new Dispatch(selector, arms, fallback);
        }

        // Only canonical counted loops can be unrolled without loading or running source code.
        private Repeat repeat(ForStmt loop) {
            var match = SequenceFlow.counted(loop).orElseThrow(() -> new Unsupported("Unsupported loop or switch"));
            var size = match.expression("limit", IntegerLiteralExpr.class)
                    .orElseThrow(() -> new Unsupported("Unsupported loop or switch"));
            return new Repeat(match.name("i"), size.asNumber().intValue(), new Body(this).steps(loop.getBody()));
        }

        void step(Statement statement) {
            if (statement instanceof SwitchStmt selection) {
                effects.add(dispatch(selection));
                return;
            }
            if (statement instanceof ForStmt loop) {
                effects.add(repeat(loop));
                return;
            }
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
            var op = JavaFlowEmitter.Transfer.of(call).orElse(null);
            if (op != null) {
                if (!writing || !op.writing() || !usesBuffer(call)) throw unknown(call);
                var argument = value(call.getArgument(1));
                effects.add(new Write(op.port(), op.movement() ? new Member(argument, "payload") : argument));
                return;
            }
            if (scope == null && bindings.helpers.containsKey(method)) {
                helper(call);
                return;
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
                case CastExpr cast -> new Cast(cast.getTypeAsString(), value(cast.getExpression()));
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
            Operator op = ConstantEvaluator.operator(expression.getOperator());
            Value left = value(expression.getLeft());
            if (op != Operator.LOGICAL_AND && op != Operator.LOGICAL_OR)
                return new Binary(op, left, value(expression.getRight()));
            var rhs = new Body(this);
            Value right = rhs.value(expression.getRight());
            if (rhs.effects.isEmpty()) return new Binary(op, left, right);
            var result = temp();
            rhs.assign(result, right);
            boolean or = op == Operator.LOGICAL_OR;
            var skip = List.<Step>of(new Assign(result, new Constant(or)));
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
            var names = bindings.components.get(object.getTypeAsString());
            if (names == null) throw unknown(object);
            if (names.size() != object.getArguments().size()) throw unknown(object);
            return new Product(
                    names, object.getArguments().stream().map(this::value).toList());
        }

        Value call(MethodCallExpr call) {
            var method = call.getNameAsString();
            var scope = call.getScope().orElse(null);
            var op = JavaFlowEmitter.Transfer.of(call).orElse(null);
            if (op != null) {
                if (op.writing() || !usesBuffer(call)) throw unknown(call);
                if (!op.movement()) return read(op.port());
                var count = value(call.getArgument(1));
                return new Product(List.of("stepCount", "payload"), List.of(count, read(op.port())));
            }
            if (scope == null && bindings.helpers.containsKey(method)) return helper(call);
            if (scope == null) throw unknown(call);
            if (writing
                    && scope.equals(JavaAst.name("value"))
                    && fields.contains(method)
                    && call.getArguments().isEmpty()) return new Variable(method, true);
            if (method.equals("clamp")
                    && scope.equals(JavaAst.name("Math"))
                    && call.getArguments().size() == 3
                    && literalBound(call.getArgument(1))
                    && literalBound(call.getArgument(2)))
                return new Clamp(value(call.getArgument(0)), bound(call.getArgument(1)), bound(call.getArgument(2)));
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

        private Number bound(Expression value) {
            if (value instanceof UnaryExpr negative)
                return -bound(negative.getExpression()).doubleValue();
            if (value instanceof DoubleLiteralExpr d) return d.asDouble();
            if (value instanceof IntegerLiteralExpr i) return i.asNumber();
            throw unknown(value);
        }

        boolean literalBound(Expression bound) {
            return bound instanceof LiteralExpr
                    || bound instanceof UnaryExpr negative
                            && negative.getOperator() == UnaryExpr.Operator.MINUS
                            && negative.getExpression() instanceof LiteralExpr;
        }

        Value helper(MethodCallExpr call) {
            var method = bindings.helpers.get(call.getNameAsString());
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
