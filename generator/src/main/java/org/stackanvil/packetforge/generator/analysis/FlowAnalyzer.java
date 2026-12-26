package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.flow.SymbolicExecution;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Lower statements in evaluation order. Only sequence rules need to inspect both loop bodies together. */
final class FlowAnalyzer {
    private final List<String> fields;
    private final Map<String, String> fieldNames = new HashMap<>();
    private final JavaFlowEmitter bindings;

    FlowAnalyzer(List<String> fields, JavaFlowEmitter bindings) {
        this.bindings = bindings;
        this.fields = fields;
        fields.forEach(name -> fieldNames.put(ImperativeContext.local(name), name));
    }

    CodecFlow layout(BlockStmt reader, BlockStmt writer) {
        var summary = SequenceFlow.match(reader, writer, fields);
        int reads = summary.map(SequenceFlow.Summary::readerPrefix)
                .orElse(reader.getStatements().size());
        int writes = summary.map(SequenceFlow.Summary::writerPrefix)
                .orElse(writer.getStatements().size());
        try {
            var tail = summary.map(s -> new Field(s.port(reader, reads), s.port(writer, writes)));
            return SymbolicExecution.trace(wire -> {
                var packet = new HashMap<String, Object>();
                new Body(wire, packet, "input", false).run(reader, reads);
                var last = tail.map(pair -> wire.read(pair.reader()));
                new Body(wire, packet, "output", true).run(writer, writes);
                tail.ifPresent(pair -> wire.write(pair.writer(), last.orElseThrow()));
            });
        } catch (SymbolicExecution.Mismatch failure) {
            throw new SourceIndex.InvalidLayout(failure);
        }
    }

    private static Unsupported unknown(Object node) {
        return new Unsupported("Unmodeled serialization expression: " + node);
    }

    /** Locals live for one call. Only decoded packet fields cross into the writer. */
    private final class Body {
        final SymbolicExecution wire;
        final Map<String, Object> packet;
        final Map<String, Object> locals = new HashMap<>();
        final Set<String> arguments = new HashSet<>(), active = new HashSet<>();
        final boolean writing;
        String buffer;

        Body(SymbolicExecution wire, Map<String, Object> packet, String buffer, boolean writing) {
            this.wire = wire;
            this.packet = packet;
            this.writing = writing;
            this.buffer = buffer;
        }

        void run(BlockStmt block, int count) {
            for (var statement : block.getStatements().subList(0, count)) {
                if (!writing
                        && statement instanceof ReturnStmt result
                        && statement == block.getStatements().getLast().orElseThrow())
                    construct(result.getExpression().orElseThrow(() -> unknown(result)));
                else step(statement);
            }
        }

        void step(Statement statement) {
            wire.charge();
            switch (statement) {
                case BlockStmt block -> block.getStatements().forEach(this::step);
                case SwitchStmt selection -> dispatch(selection);
                case ForStmt loop -> repeat(loop);
                case IfStmt branch -> {
                    if (wire.test(value(branch.getCondition()))) step(branch.getThenStmt());
                    else branch.getElseStmt().ifPresent(this::step);
                }
                case ExpressionStmt stmt -> evaluate(stmt.getExpression());
                default -> throw unknown(statement);
            }
        }

        void dispatch(SwitchStmt selection) {
            var selector = value(selection.getSelector());
            Statement fallback = null, selected = null;
            for (var entry : selection.getEntries()) {
                if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP
                        || entry.getStatements().size() != 1
                        || entry.getGuard().isPresent()) throw unknown(entry);
                if (entry.getLabels().isEmpty()) fallback = entry.getStatement(0);
                else if (entry.getLabels().size() == 1 && entry.getLabels().get(0) instanceof IntegerLiteralExpr tag) {
                    if (selected == null
                            && wire.matches(selector, tag.asNumber().intValue())) selected = entry.getStatement(0);
                } else throw unknown(entry);
            }
            if (selected != null) step(selected);
            else if (fallback != null) step(fallback);
        }

        void repeat(ForStmt loop) {
            var match = SequenceFlow.counted(loop).orElseThrow(() -> unknown(loop));
            int count = match.expression("limit", IntegerLiteralExpr.class)
                    .orElseThrow(() -> unknown(loop))
                    .asNumber()
                    .intValue();
            String index = match.name("i");
            for (int i = 0; i < count; i++) {
                locals.put(index, i);
                step(loop.getBody());
            }
            locals.remove(index);
        }

        void evaluate(Expression expression) {
            switch (expression) {
                case VariableDeclarationExpr declaration -> {
                    for (var local : declaration.getVariables())
                        local.getInitializer().ifPresent(init -> locals.put(local.getNameAsString(), value(init)));
                }
                case AssignExpr assignment
                when assignment.getTarget() instanceof NameExpr name -> {
                    String target = name.getNameAsString();
                    if (arguments.contains(target)) throw unknown(assignment);
                    var result = switch (assignment.getOperator()) {
                        case ASSIGN -> value(assignment.getValue());
                        case BINARY_OR -> wire.binary(value(name), Operator.OR, value(assignment.getValue()));
                        default -> throw unknown(assignment);
                    };
                    if (fieldNames.containsKey(target)) packet.put(fieldNames.get(target), result);
                    else locals.put(target, result);
                }
                case MethodCallExpr call -> procedure(call);
                default -> throw unknown(expression);
            }
        }

        void construct(Expression expression) {
            if (expression instanceof ConditionalExpr c) construct(choose(c));
            else if (expression instanceof ObjectCreationExpr object
                    && object.getArguments().size() == fields.size()) packet.putAll(product(fields, object));
            else throw unknown(expression);
        }

        Expression choose(ConditionalExpr c) {
            return wire.test(value(c.getCondition())) ? c.getThenExpr() : c.getElseExpr();
        }

        Map<String, Object> product(List<String> names, ObjectCreationExpr object) {
            if (names == null || names.size() != object.getArguments().size()) throw unknown(object);
            Map<String, Object> result = new HashMap<>();
            for (int i = 0; i < names.size(); i++) result.put(names.get(i), value(object.getArgument(i)));
            return result;
        }

        Object member(Object owner, String name) {
            if (!(owner instanceof Map<?, ?> parts) || !parts.containsKey(name))
                throw wire.mismatch("unknown projected member " + name);
            return parts.get(name);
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
                wire.write(op.port(), op.movement() ? member(argument, "payload") : argument);
                return;
            }
            if (scope == null && bindings.helpers.containsKey(method)) {
                helper(call);
                return;
            }
            if (writing
                    && AstPattern.calls(call, "ifPresent", 1)
                    && scope instanceof MethodCallExpr map
                    && AstPattern.calls(map, "map", 1)
                    && map.getScope().isPresent()
                    && map.getArgument(0) instanceof LambdaExpr mapper
                    && mapper.getParameters().size() == 1
                    && mapper.getExpressionBody().isPresent()
                    && call.getArgument(0) instanceof LambdaExpr consumer
                    && consumer.getParameters().size() == 1) {
                var optional = value(map.getScope().orElseThrow());
                if (present(optional)) {
                    var child = new Body(wire, packet, buffer, writing);
                    child.locals.putAll(locals);
                    child.active.addAll(active);
                    child.arguments.addAll(arguments);
                    child.parameter(mapper.getParameter(0).getNameAsString(), optional);
                    child.parameter(
                            consumer.getParameter(0).getNameAsString(),
                            child.value(mapper.getExpressionBody().orElseThrow()));
                    child.step(consumer.getBody());
                }
                return;
            }
            throw unknown(call);
        }

        boolean present(Object v) {
            return wire.test(wire.binary(v, Operator.NE, null));
        }

        Object value(Expression expression) {
            wire.charge();
            return switch (expression) {
                case NameExpr n -> {
                    String name = n.getNameAsString();
                    if (fieldNames.containsKey(name)) yield member(packet, fieldNames.get(name));
                    if (!locals.containsKey(name)) throw new SymbolicExecution.OutsideSubset();
                    yield locals.get(name);
                }
                case EnclosedExpr e -> value(e.getInner());
                case CastExpr cast -> wire.cast(cast.getTypeAsString(), value(cast.getExpression()));
                case BooleanLiteralExpr b -> b.getValue();
                case IntegerLiteralExpr i -> i.asNumber().intValue();
                case NullLiteralExpr ignored -> null;
                case UnaryExpr u
                when u.getOperator() == UnaryExpr.Operator.MINUS && u.getExpression() instanceof IntegerLiteralExpr i ->
                    -i.asNumber().intValue();
                case UnaryExpr u
                when u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT -> !wire.test(value(u.getExpression()));
                case FieldAccessExpr f -> f.toString();
                case BinaryExpr b -> {
                    var op = ConstantEvaluator.operator(b.getOperator());
                    var left = value(b.getLeft());
                    yield switch (op) {
                        case LOGICAL_AND -> wire.test(left) && wire.test(value(b.getRight()));
                        case LOGICAL_OR -> wire.test(left) || wire.test(value(b.getRight()));
                        default -> wire.binary(left, op, value(b.getRight()));
                    };
                }
                case ConditionalExpr c -> value(choose(c));
                case MethodCallExpr call -> call(call);
                case ObjectCreationExpr object -> product(bindings.components.get(object.getTypeAsString()), object);
                default -> throw unknown(expression);
            };
        }

        Object call(MethodCallExpr call) {
            var method = call.getNameAsString();
            var scope = call.getScope().orElse(null);
            var op = JavaFlowEmitter.Transfer.of(call).orElse(null);
            if (op != null) {
                if (writing || op.writing() || !usesBuffer(call)) throw unknown(call);
                if (!op.movement()) return wire.read(op.port());
                var count = value(call.getArgument(1));
                return Map.of("stepCount", count, "payload", wire.read(op.port()));
            }
            if (scope == null && bindings.helpers.containsKey(method)) return helper(call);
            if (scope == null) throw unknown(call);
            if (writing
                    && scope.equals(JavaAst.name("value"))
                    && fields.contains(method)
                    && call.getArguments().isEmpty()) return member(packet, method);
            if (AstPattern.calls(call, "clamp", 3) && scope.equals(JavaAst.name("Math")))
                return wire.clamp(value(call.getArgument(0)), bound(call.getArgument(1)), bound(call.getArgument(2)));
            if (AstPattern.calls(call, "empty", 0) && scope.toString().equals("net.kyori.adventure.text.Component"))
                return call;
            if (AstPattern.calls(call, "empty", 0)
                    && Set.of("Optional", "java.util.Optional").contains(scope.toString())) return null;
            if (AstPattern.calls(call, "of", 0)
                    && Set.of("List", "java.util.List").contains(scope.toString())) return List.of();
            if (AstPattern.calls(call, "of", 1) && scope.toString().equals("java.util.Optional"))
                return value(call.getArgument(0));
            if (AstPattern.calls(call, "orElseThrow", 0)
                    || AstPattern.calls(call, "orElseThrow", 1)
                            && call.getArgument(0) instanceof LambdaExpr fallback
                            && fallback.getParameters().isEmpty()
                            && fallback.getExpressionBody().orElse(null) instanceof ObjectCreationExpr)
                return value(scope);
            if (AstPattern.calls(call, "isPresent", 0)) return present(value(scope));
            if (call.getArguments().isEmpty()
                    && (scope instanceof MethodCallExpr
                            || scope instanceof NameExpr name && arguments.contains(name.getNameAsString())))
                return member(value(scope), method);
            throw unknown(call);
        }

        private Number bound(Expression value) {
            if (value instanceof UnaryExpr negative
                    && negative.getOperator() == UnaryExpr.Operator.MINUS
                    && negative.getExpression() instanceof LiteralExpr)
                return -bound(negative.getExpression()).doubleValue();
            if (value instanceof DoubleLiteralExpr d) return d.asDouble();
            if (value instanceof IntegerLiteralExpr i) return i.asNumber();
            throw unknown(value);
        }

        void parameter(String name, Object argument) {
            arguments.add(name);
            locals.put(name, argument);
        }

        Object helper(MethodCallExpr call) {
            var method = bindings.helpers.get(call.getNameAsString());
            var nested = new Body(wire, packet, buffer, writing);
            nested.active.addAll(active);
            if (!nested.active.add(method.getNameAsString())
                    || method.getParameters().size() != call.getArguments().size()) throw unknown(call);
            for (int i = 0; i < method.getParameters().size(); i++) {
                var parameter = method.getParameter(i);
                if (parameter.getTypeAsString().equals("ByteBuf")) {
                    if (!call.getArgument(i).equals(JavaAst.name(buffer))) throw unknown(call);
                    nested.buffer = parameter.getNameAsString();
                } else {
                    nested.parameter(parameter.getNameAsString(), value(call.getArgument(i)));
                }
            }
            var body = method.getBody().orElseThrow();
            for (var statement : body.getStatements()) {
                if (statement instanceof ReturnStmt result
                        && statement == body.getStatements().getLast().orElseThrow()) {
                    return nested.value(result.getExpression().orElseThrow());
                }
                nested.step(statement);
            }

            if (!method.getType().isVoidType()) throw unknown(call);
            return null;
        }
    }
}
