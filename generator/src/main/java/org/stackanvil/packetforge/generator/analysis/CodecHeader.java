package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Schema.Field;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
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

    record Read(String name, String type, Expression value) {
        static Read field(String name, Expression value, SourceIndex.Source source) {
            return new Read(name, Analyzer.declaredType(name, source), value);
        }
    }

    static List<Field> verify(
            Analyzer analyzer,
            List<Statement> reads,
            List<Statement> writes,
            String input,
            String output,
            SourceIndex.Source source) {
        return pair(analyzer, reads.stream().map(s -> read(s, source)).toList(), writes, input, output, source);
    }

    static List<Field> pair(
            Analyzer analyzer,
            List<Read> reads,
            List<Statement> writes,
            String input,
            String output,
            SourceIndex.Source source) {
        if (reads.size() != writes.size())
            throw new Unsupported("Codec header reader and writer operation counts differ");
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < reads.size(); i++) {
            var read = reads.get(i);
            fields.add(analyzer.buffers.field(
                    read.name(), read.type(), read.value(), input, write(writes.get(i)), output, source));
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
        return assignment(statement, source);
    }

    static Read assignment(Statement statement, SourceIndex.Source source) {
        if (statement instanceof ExpressionStmt stmt
                && stmt.getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN)
            return Read.field(Analyzer.directField(assignment.getTarget()), assignment.getValue(), source);
        throw new Unsupported("Reader has control flow or intermediate operations: " + Analyzer.shortText(statement));
    }

    private static MethodCallExpr write(Statement statement) {
        if (statement instanceof ExpressionStmt expression && expression.getExpression() instanceof MethodCallExpr call)
            return call;
        throw new Unsupported("Writer has control flow or intermediate operations: " + Analyzer.shortText(statement));
    }
}
