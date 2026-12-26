package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Recognizes complete bodies. An unmodeled Java construct leaves both bodies to the imperative translator. */
final class JavaFlow {
    record Output(Port port, Expression value) {}

    /** Only this boundary knows which source calls transfer bytes or construct a model. */
    interface Adapter {
        Port read(MethodCallExpr call, String buffer);

        Output write(MethodCallExpr call, String buffer);

        boolean owns(ObjectCreationExpr constructor);

        boolean field(String name);
    }

    private final Adapter adapter;
    private final String buffer;
    private final String receiver;
    private final boolean writing;

    static final class OutsideSubset extends RuntimeException {}

    private JavaFlow(Adapter adapter, String buffer, String receiver, boolean writing) {
        this.adapter = adapter;
        this.buffer = buffer;
        this.receiver = receiver;
        this.writing = writing;
    }

    static Optional<CodecFlow> parse(
            Adapter adapter,
            BlockStmt read,
            BlockStmt write,
            String input,
            String output,
            String receiver,
            List<String> recordFields) {
        try {
            var reader = new JavaFlow(adapter, input, "", false);
            var writer = new JavaFlow(adapter, output, receiver, true);
            var reads = recordFields.isEmpty() ? reader.steps(read) : reader.factory(read, recordFields);
            return Optional.of(new CodecFlow(reads, writer.steps(write)));
        } catch (OutsideSubset ignored) {
            return Optional.empty();
        }
    }

    // Only the canonical record constructor gives a reliable positional field mapping.
    private List<Step> factory(BlockStmt body, List<String> fields) {
        var statements = body.getStatements();
        if (statements.isEmpty()
                || !(statements.get(statements.size() - 1) instanceof ReturnStmt result)
                || !(result.getExpression().orElse(null) instanceof ObjectCreationExpr constructor)
                || !adapter.owns(constructor)
                || constructor.getArguments().size() != fields.size()) throw new OutsideSubset();
        List<Step> resultSteps = new ArrayList<>();
        for (int i = 0; i < statements.size() - 1; i++) resultSteps.add(step(statements.get(i)));
        resultSteps.add(new Construct(
                fields, constructor.getArguments().stream().map(this::value).toList()));
        return resultSteps;
    }

    private boolean receiver(Expression scope) {
        return scope instanceof ThisExpr
                || writing
                        && scope instanceof NameExpr name
                        && name.getNameAsString().equals(receiver);
    }

    private List<Step> steps(Statement statement) {
        if (statement instanceof BlockStmt block)
            return block.getStatements().stream().map(this::step).toList();
        return List.of(step(statement));
    }

    private Step step(Statement statement) {
        if (statement instanceof IfStmt branch)
            return new Branch(
                    value(branch.getCondition()),
                    steps(branch.getThenStmt()),
                    branch.getElseStmt().map(this::steps).orElse(List.of()));
        if (statement instanceof SwitchStmt selection) return dispatch(selection);
        if (statement instanceof ForStmt loop) return repeat(loop);
        if (!(statement instanceof ExpressionStmt stmt)) throw new OutsideSubset();
        var expression = stmt.getExpression();
        if (writing && expression instanceof MethodCallExpr call) {
            var output = adapter.write(call, buffer);
            if (output == null) throw new OutsideSubset();
            return new Write(output.port(), value(output.value()));
        }
        if (expression instanceof VariableDeclarationExpr locals
                && locals.getVariables().size() == 1) {
            var local = locals.getVariable(0);
            if (!local.getType().isPrimitiveType()) throw new OutsideSubset();
            return assign(
                    new Target(new Variable(local.getNameAsString(), false), local.getTypeAsString()),
                    local.getInitializer().orElseThrow(OutsideSubset::new));
        }
        if (expression instanceof AssignExpr assignment
                && value(assignment.getTarget()) instanceof Variable target
                && !(writing && target.field())) {
            if (assignment.getOperator() == AssignExpr.Operator.ASSIGN)
                return assign(new Target(target, ""), assignment.getValue());
            if (assignment.getOperator() == AssignExpr.Operator.BINARY_OR
                    && !target.field()
                    && assignment.getValue() instanceof IntegerLiteralExpr mask
                    && mask.asNumber().intValue() >= 0
                    && mask.asNumber().intValue() <= 127)
                return new SetBits(target, mask.asNumber().intValue());
        }
        throw new OutsideSubset();
    }

    // Arrow cases have no fall-through and evaluate the selector exactly once.
    private Dispatch dispatch(SwitchStmt selection) {
        if (!(value(selection.getSelector()) instanceof Variable selector)) throw new OutsideSubset();
        List<Arm> arms = new ArrayList<>();
        List<Step> fallback = List.of();
        for (var entry : selection.getEntries()) {
            if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP
                    || entry.getStatements().size() != 1
                    || entry.getGuard().isPresent()) throw new OutsideSubset();
            var body = steps(entry.getStatement(0));
            if (entry.getLabels().isEmpty()) fallback = body;
            else if (entry.getLabels().size() == 1 && entry.getLabels().get(0) instanceof IntegerLiteralExpr tag)
                arms.add(new Arm(tag.asNumber().intValue(), body));
            else throw new OutsideSubset();
        }
        return new Dispatch(selector, arms, fallback);
    }

    private Step assign(Target target, Expression expression) {
        if (!writing && expression instanceof MethodCallExpr call) {
            var port = adapter.read(call, buffer);
            if (port != null) return new Read(target, port);
        }
        return new Assign(target, value(expression));
    }

    // Only canonical counted loops can be unrolled without loading or running source code.
    private Repeat repeat(ForStmt loop) {
        if (loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr init)
                || init.getVariables().size() != 1
                || !init.getVariable(0).getTypeAsString().equals("int")
                || !(init.getVariable(0).getInitializer().orElse(null) instanceof IntegerLiteralExpr start)
                || start.asNumber().intValue() != 0
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.LESS
                || !(test.getRight() instanceof IntegerLiteralExpr size)
                || loop.getUpdate().size() != 1
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT) throw new OutsideSubset();
        String index = init.getVariable(0).getNameAsString();
        if (!test.getLeft().equals(new NameExpr(index))
                || !update.getExpression().equals(test.getLeft())
                || loop.getBody().findAll(AssignExpr.class).stream()
                        .anyMatch(a -> a.getTarget().equals(test.getLeft()))) throw new OutsideSubset();
        return new Repeat(index, size.asNumber().intValue(), steps(loop.getBody()));
    }

    private Value value(Expression expression) {
        return switch (expression) {
            case NameExpr n -> new Variable(n.getNameAsString(), false);
            case MethodCallExpr call
            when writing
                    && call.getArguments().isEmpty()
                    && call.getScope().filter(this::receiver).isPresent()
                    && adapter.field(call.getNameAsString()) -> new Variable(call.getNameAsString(), true);
            case FieldAccessExpr f when receiver(f.getScope()) -> new Variable(f.getNameAsString(), true);
            case IntegerLiteralExpr i -> new Constant(i.asNumber().intValue());
            case BooleanLiteralExpr b -> new Constant(b.getValue());
            case NullLiteralExpr ignored -> new Constant(null);
            case EnclosedExpr e -> new Group(value(e.getInner()));
            case CastExpr cast
            when Set.of("byte", "short", "int").contains(cast.getTypeAsString()) ->
                new Cast(cast.getTypeAsString(), value(cast.getExpression()));
            case UnaryExpr unary
            when unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT -> new Not(value(unary.getExpression()));
            case ConditionalExpr c ->
                new Choice(value(c.getCondition()), value(c.getThenExpr()), value(c.getElseExpr()));
            case BinaryExpr b -> new Binary(operator(b.getOperator()), value(b.getLeft()), value(b.getRight()));
            default -> throw new OutsideSubset();
        };
    }

    static Operator operator(BinaryExpr.Operator op) {
        return switch (op) {
            case PLUS -> Operator.ADD;
            case MINUS -> Operator.SUB;
            case LEFT_SHIFT -> Operator.SHL;
            case UNSIGNED_RIGHT_SHIFT -> Operator.USHR;
            case BINARY_AND -> Operator.AND;
            case BINARY_OR -> Operator.OR;
            case EQUALS -> Operator.EQ;
            case NOT_EQUALS -> Operator.NE;
            case GREATER -> Operator.GT;
            case LESS -> Operator.LT;
            case AND -> Operator.LOGICAL_AND;
            case OR -> Operator.LOGICAL_OR;
            default -> throw new OutsideSubset();
        };
    }
}
