package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Projects independent wire reads and writes across game-object construction and normalization. */
final class LinearWireProjection {
    private final Analyzer analyzer;

    LinearWireProjection(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        var methods = CodecMethods.resolve(codec, source);
        return lowerBodies(methods.read(), methods.write(), methods.input(), methods.output(), source);
    }

    List<Field> lowerBodies(BlockStmt read, BlockStmt write, String input, String output, SourceIndex.Source source) {
        List<Field> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        boolean finished = false;
        for (var statement : read.getStatements()) {
            String name = null, originalType = null;
            Expression value = null;
            if (!finished && statement instanceof ExpressionStmt expression) {
                if (expression.getExpression() instanceof VariableDeclarationExpr variables
                        && variables.getVariables().size() == 1
                        && variables.getVariable(0).getInitializer().isPresent()) {
                    var variable = variables.getVariable(0);
                    name = variable.getNameAsString();
                    originalType = variable.getTypeAsString();
                    value = variable.getInitializer().get();
                } else if (expression.getExpression() instanceof AssignExpr assignment
                        && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                        && assignment.getTarget() instanceof FieldAccessExpr target
                        && target.getScope() instanceof ThisExpr) {
                    name = target.getNameAsString();
                    originalType = Analyzer.declaredType(name, source);
                    value = assignment.getValue();
                }
            }
            if (value != null && mentions(value, input)) {
                Wire wire = read(value, input, source);
                if (!names.add(name)) throw new Unsupported("Wire projection assigns a field more than once");
                fields.add(new Field(
                        name,
                        originalType,
                        new Wire(wire.type(), wire.codec(), wire.shape(), source.name() + "#decode:" + value),
                        wire));
            } else {
                finished = true;
                if (mentions(statement, input))
                    throw new Unsupported("Wire projection reader has dependent or conditional buffer operations");
            }
        }
        if (fields.isEmpty()) throw new Unsupported("Wire projection has no independent reads");
        int position = 0;
        for (var statement : write.getStatements()) {
            if (statement instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof MethodCallExpr call
                    && writes(call, output)) {
                if (position >= fields.size()) throw new Unsupported("Wire projection has more writes than reads");
                var field = fields.get(position);
                MethodCallExpr projected = call.clone();
                int argument = call.getNameAsString().equals("encode") ? 1 : 0;
                projected.setArgument(argument, new FieldAccessExpr(new ThisExpr(), field.name()));
                Wire encoded = analyzer.write(projected, output, field.name(), field.read(), source);
                if (!field.read().type().equals(encoded.type())
                        || !field.read().shape().equals(encoded.shape()))
                    throw new Unsupported("Wire projection reader and writer operations differ at " + field.name());
                fields.set(
                        position++,
                        new Field(
                                field.name(),
                                field.originalType(),
                                field.read(),
                                new Wire(
                                        encoded.type(),
                                        encoded.codec(),
                                        encoded.shape(),
                                        source.name() + "#encode:" + call.getArgument(argument))));
            } else if (mentions(statement, output))
                throw new Unsupported("Wire projection writer has dependent or conditional buffer operations");
        }
        if (position != fields.size())
            throw new Unsupported("Wire projection reader and writer operation counts differ");
        return List.copyOf(fields);
    }

    private Wire read(Expression expression, String input, SourceIndex.Source source) {
        try {
            return analyzer.read(expression, input, source);
        } catch (Unsupported transformation) {
        }
        if (!expression.findAll(ConditionalExpr.class).isEmpty()
                || !expression.findAll(SwitchExpr.class).isEmpty()
                || !expression.findAll(LambdaExpr.class).isEmpty()
                || expression.findAll(BinaryExpr.class).stream()
                        .anyMatch(b -> Set.of(BinaryExpr.Operator.AND, BinaryExpr.Operator.OR)
                                .contains(b.getOperator())))
            throw new Unsupported("Projected read contains conditional evaluation");
        var values = expression.findAll(MethodCallExpr.class).stream()
                .filter(c -> c.getScope().map(Object::toString).orElse("").equals(input)
                                && c.getNameAsString().startsWith("read")
                        || c.getNameAsString().equals("decode")
                                && c.getArguments().size() == 1
                                && c.getArgument(0).toString().equals(input))
                .toList();
        if (values.size() != 1
                || expression.findAll(NameExpr.class).stream()
                                .filter(n -> n.getNameAsString().equals(input))
                                .count()
                        != 1) throw new Unsupported("Projected read does not have one independent wire operation");
        return analyzer.read(values.getFirst(), input, source);
    }

    private boolean writes(MethodCallExpr call, String output) {
        return call.getScope().map(Object::toString).orElse("").equals(output)
                        && call.getNameAsString().startsWith("write")
                        && !call.getArguments().isEmpty()
                || call.getNameAsString().equals("encode")
                        && call.getArguments().size() == 2
                        && AstPattern.named(call.getArgument(0), output);
    }

    private boolean mentions(com.github.javaparser.ast.Node node, String name) {
        return node.findAll(NameExpr.class).stream()
                .anyMatch(n -> n.getNameAsString().equals(name));
    }
}
