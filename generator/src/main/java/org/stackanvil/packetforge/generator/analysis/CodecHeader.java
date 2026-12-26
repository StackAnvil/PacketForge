package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Schema.Field;
import static org.stackanvil.packetforge.generator.schema.Schema.Wire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.List;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/**
 * Verifies a codec's shared ordered header and returns each field's wire operations. A header
 * field may be a local initialized by the reader or a direct {@code this.field} assignment.
 * Every writer operation must describe the same wire type as the corresponding reader.
 */
final class CodecHeader {
    private CodecHeader() {}

    private record Read(String name, String type, Expression value) {}

    static List<Field> verify(
            Analyzer analyzer,
            List<Statement> reads,
            List<Statement> writes,
            String input,
            String output,
            SourceIndex.Source source) {
        if (reads.size() != writes.size())
            throw new Unsupported("Codec header reader and writer operation counts differ");
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < reads.size(); i++) {
            Read read = read(reads.get(i), source);
            Wire readWire = analyzer.buffers.read(read.value(), input, source);
            Wire writeWire = analyzer.buffers.write(write(writes.get(i)), output, read.name(), readWire, source);
            if (!readWire.type().equals(writeWire.type()) || !readWire.shape().equals(writeWire.shape()))
                throw new Unsupported("Codec header wire mismatch for " + read.name());
            fields.add(new Field(read.name(), read.type(), readWire, writeWire));
        }
        return List.copyOf(fields);
    }

    static VariableDeclarator declarator(Statement statement, String reason) {
        if (statement instanceof ExpressionStmt expression
                && expression.getExpression() instanceof VariableDeclarationExpr declaration
                && declaration.getVariables().size() == 1) return declaration.getVariable(0);
        throw new Unsupported(reason);
    }

    private static Read read(Statement statement, SourceIndex.Source source) {
        if (!(statement instanceof ExpressionStmt expression))
            throw new Unsupported("Expected a header read declaration");
        var value = expression.getExpression();
        if (value instanceof VariableDeclarationExpr declaration
                && declaration.getVariables().size() == 1) {
            var variable = declaration.getVariable(0);
            return new Read(
                    variable.getNameAsString(),
                    variable.getTypeAsString(),
                    variable.getInitializer().orElseThrow(() -> new Unsupported("Uninitialized codec header field")));
        }
        if (value instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getTarget() instanceof FieldAccessExpr field
                && field.getScope() instanceof ThisExpr) {
            return new Read(
                    field.getNameAsString(),
                    Analyzer.declaredType(field.getNameAsString(), source),
                    assignment.getValue());
        }
        throw new Unsupported("Codec header read is not a direct field declaration");
    }

    private static MethodCallExpr write(Statement statement) {
        if (statement instanceof ExpressionStmt expression && expression.getExpression() instanceof MethodCallExpr call)
            return call;
        throw new Unsupported("Codec header writer is not a direct call");
    }
}
