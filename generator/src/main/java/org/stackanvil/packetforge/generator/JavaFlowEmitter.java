package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.function.Function;
import org.stackanvil.packetforge.generator.Analyzer.Wire;

/** Renders verified operations without consulting Minecraft source or re-matching methods. */
final class JavaFlowEmitter {
    record Binding(Wire wire, boolean primitiveCall) {
        Expression coerce(Expression value) {
            return primitiveCall
                            && Set.of("boolean", "byte", "short", "int", "long", "float", "double")
                                    .contains(wire.type())
                    ? JavaAst.castEnclosed(wire.type(), value)
                    : value;
        }

        Expression decoded(Expression value) {
            var result = coerce(value);
            return primitiveCall && wire.shape().equals("UNSIGNED_BYTE")
                    ? JavaAst.cast("short", JavaAst.cast("int", JavaAst.enclosed(result)))
                    : result;
        }
    }

    record Bodies(BlockStmt reader, BlockStmt writer) {}

    static Bodies emit(CodecFlow flow, Function<Port, Binding> bindings, String model) {
        verify(flow);
        return new Bodies(
                new JavaFlowEmitter(bindings, model, false).block(flow.reader()),
                new JavaFlowEmitter(bindings, model, true).block(flow.writer()));
    }

    static Bodies emitBound(CodecFlow flow, List<List<Statement>> fragments) {
        verify(flow);
        return new Bodies(expand(flow.reader(), fragments), expand(flow.writer(), fragments));
    }

    private static BlockStmt expand(List<Step> steps, List<List<Statement>> fragments) {
        var block = new BlockStmt();
        for (var step : steps) {
            if (!(step instanceof Region region)) throw new IllegalStateException("Missing Java fragment");
            for (var statement : fragments.get(region.binding())) block.addStatement(statement.clone());
        }
        return block;
    }

    private static void verify(CodecFlow flow) {
        try {
            SymbolicExecution.verify(flow);
        } catch (SymbolicExecution.Mismatch failure) {
            throw new SourceIndex.Unsupported(failure);
        }
    }

    private final Function<Port, Binding> bindings;
    private final boolean writing;
    private final String model;

    private JavaFlowEmitter(Function<Port, Binding> bindings, String model, boolean writing) {
        this.bindings = bindings;
        this.writing = writing;
        this.model = model;
    }

    private BlockStmt block(List<Step> steps) {
        var result = new BlockStmt();
        for (Step step : steps) result.addStatement(statement(step));
        return result;
    }

    private Statement statement(Step step) {
        return switch (step) {
            case Region ignored -> throw new IllegalStateException("Missing Java bindings");
            case SetBits bits ->
                new ExpressionStmt(new AssignExpr(
                        value(bits.variable()), JavaAst.integer(bits.mask()), AssignExpr.Operator.BINARY_OR));
            case Dispatch dispatch -> {
                var selection = new SwitchStmt().setSelector(value(dispatch.selector()));
                for (var arm : dispatch.arms()) {
                    var entry = armBlock(arm.body());
                    entry.getLabels().add(JavaAst.integer(arm.tag()));
                    selection.getEntries().add(entry);
                }
                if (!dispatch.fallback().isEmpty())
                    selection.getEntries().add(armBlock(dispatch.fallback()).setDefault(true));
                yield selection;
            }
            case Construct construct ->
                JavaAst.returnValue(JavaAst.object(
                        model, construct.arguments().stream().map(this::value).toArray(Expression[]::new)));
            case Read read -> {
                var binding = bindings.apply(read.port());
                Expression decoded = JavaAst.call(binding.wire().codec(), "decode", JavaAst.name("input"));
                yield assign(read.target(), binding.decoded(decoded));
            }
            case Write write -> {
                var binding = bindings.apply(write.port());
                yield new ExpressionStmt(JavaAst.call(
                        binding.wire().codec(),
                        "encode",
                        JavaAst.name("output"),
                        binding.coerce(value(write.value()))));
            }
            case Assign assign -> assign(assign.target(), value(assign.value()));
            case Branch branch -> {
                var conditional = JavaAst.ifStatement(value(branch.condition()), block(branch.yes()));
                if (!branch.no().isEmpty()) {
                    if (branch.no().size() == 1 && branch.no().getFirst() instanceof Branch nested)
                        conditional.setElseStmt(statement(nested));
                    else conditional.setElseStmt(block(branch.no()));
                }
                yield conditional;
            }
            case Repeat loop -> {
                var result = new ForStmt();
                result.getInitialization().add(JavaAst.local("int", loop.index(), JavaAst.integer(0)));
                result.setCompare(JavaAst.binary(
                        BinaryExpr.Operator.LESS, JavaAst.name(loop.index()), JavaAst.integer(loop.count())));
                result.getUpdate().add(new UnaryExpr(JavaAst.name(loop.index()), UnaryExpr.Operator.POSTFIX_INCREMENT));
                yield result.setBody(block(loop.body()));
            }
        };
    }

    private SwitchEntry armBlock(List<Step> steps) {
        var entry = new SwitchEntry().setType(SwitchEntry.Type.BLOCK);
        entry.getStatements().add(block(steps));
        return entry;
    }

    private Statement assign(Target target, Expression rhs) {
        if (!target.declaration().isEmpty())
            return JavaAst.localStatement(
                    target.declaration(), target.variable().name(), rhs);
        return new ExpressionStmt(new AssignExpr(value(target.variable()), rhs, AssignExpr.Operator.ASSIGN));
    }

    private Expression value(Value v) {
        return switch (v) {
            case Product ignored -> throw new IllegalStateException("Product requires a bound constructor");
            case Member member -> JavaAst.call(value(member.owner()), member.name());
            case Variable variable ->
                !variable.field()
                        ? JavaAst.name(variable.name())
                        : writing
                                ? JavaAst.call(JavaAst.name("value"), variable.name())
                                : JavaAst.name(ImperativeContext.local(variable.name()));
            case Constant c ->
                switch (c.value()) {
                    case null -> JavaAst.nullValue();
                    case Boolean b -> JavaAst.bool(b);
                    case Integer i -> JavaAst.integer(i);
                    default -> throw new IllegalStateException("Unknown literal " + c);
                };
            case Group group -> JavaAst.enclosed(value(group.value()));
            case Cast cast -> JavaAst.cast(cast.type(), value(cast.value()));
            case Not not -> new UnaryExpr(value(not.value()), UnaryExpr.Operator.LOGICAL_COMPLEMENT);
            case Choice choice ->
                new ConditionalExpr(value(choice.condition()), value(choice.yes()), value(choice.no()));
            case Binary binary ->
                JavaAst.binary(
                        switch (binary.operator()) {
                            case ADD -> BinaryExpr.Operator.PLUS;
                            case SUB -> BinaryExpr.Operator.MINUS;
                            case SHL -> BinaryExpr.Operator.LEFT_SHIFT;
                            case USHR -> BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT;
                            case AND -> BinaryExpr.Operator.BINARY_AND;
                            case OR -> BinaryExpr.Operator.BINARY_OR;
                            case EQ -> BinaryExpr.Operator.EQUALS;
                            case NE -> BinaryExpr.Operator.NOT_EQUALS;
                            case GT -> BinaryExpr.Operator.GREATER;
                            case LT -> BinaryExpr.Operator.LESS;
                            case LOGICAL_AND -> BinaryExpr.Operator.AND;
                            case LOGICAL_OR -> BinaryExpr.Operator.OR;
                        },
                        value(binary.left()),
                        value(binary.right()));
        };
    }
}
