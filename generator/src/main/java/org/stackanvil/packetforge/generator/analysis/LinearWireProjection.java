package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Projects independent wire reads and writes across game-object construction and normalization. */
record LinearWireProjection(Analyzer analyzer) {

    List<Field> lower(CodecMethods methods, SourceIndex.Source source) {
        return lowerBodies(methods.read(), methods.write(), methods.input(), methods.output(), source);
    }

    List<Field> lowerBodies(BlockStmt read, BlockStmt write, String input, String output, SourceIndex.Source source) {
        List<CodecHeader.Read> reads = new ArrayList<>();
        Set<String> names = new HashSet<>();
        boolean finished = false;
        for (var statement : read.getStatements()) {
            if (!mentions(statement, input)) {
                finished = true;
                continue;
            }
            if (finished)
                throw new Unsupported("Wire projection reader has dependent or conditional buffer operations");
            var decoded = CodecHeader.read(statement, source)
                    .orElseThrow(() -> new Unsupported("Expected an independent wire read"));
            if (!names.add(decoded.name())) throw new Unsupported("Wire projection assigns a field more than once");
            reads.add(decoded);
        }
        if (reads.isEmpty()) throw new Unsupported("Wire projection has no independent reads");
        var fields = new ArrayList<Field>();
        for (var statement : write.getStatements()) {
            if (statement instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof MethodCallExpr call
                    && writes(call, output)) {
                if (fields.size() >= reads.size()) throw new Unsupported("Wire projection has more writes than reads");
                var field = reads.get(fields.size());
                var decoded = read(field.value(), input, source).project(source.name() + "#decode:" + field.value());
                int argument = call.getNameAsString().equals("encode") ? 1 : 0;
                var projected = call.clone().setArgument(argument, new FieldAccessExpr(new ThisExpr(), field.name()));
                var pair = analyzer.buffers.pair(field.name(), field.type(), decoded, projected, output, source);
                var encoded = pair.write().project(source.name() + "#encode:" + call.getArgument(argument));
                fields.add(new Field(field.name(), field.type(), decoded, encoded));
            } else if (mentions(statement, output))
                throw new Unsupported("Wire projection writer has dependent or conditional buffer operations");
        }
        if (reads.size() != fields.size())
            throw new Unsupported("Wire projection reader and writer operation counts differ");
        return List.copyOf(fields);
    }

    private Wire read(Expression expression, String input, SourceIndex.Source source) {
        try {
            return analyzer.buffers.read(expression, input, source);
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
                        || AstPattern.calls(c, "decode", 1)
                                && c.getArgument(0).toString().equals(input))
                .toList();
        if (values.size() != 1
                || expression.findAll(NameExpr.class).stream()
                                .filter(n -> n.getNameAsString().equals(input))
                                .count()
                        != 1) throw new Unsupported("Projected read does not have one independent wire operation");
        return analyzer.buffers.read(values.getFirst(), input, source);
    }

    private boolean writes(MethodCallExpr call, String output) {
        return call.getScope().map(Object::toString).orElse("").equals(output)
                        && call.getNameAsString().startsWith("write")
                        && !call.getArguments().isEmpty()
                || AstPattern.calls(call, "encode", 2) && AstPattern.named(call.getArgument(0), output);
    }

    private boolean mentions(com.github.javaparser.ast.Node node, String name) {
        return node.findAll(NameExpr.class).stream()
                .anyMatch(n -> n.getNameAsString().equals(name));
    }
}
