package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import java.util.List;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/**
 * Recognizes the bounded remaining-byte payload used as the fallback of a login query codec.
 * The forwarding chain must discard exactly the remaining bytes and preserve their size check.
 */
final class QueryPayloadFallback {
    private static final AstPattern LENGTH = AstPattern.expression("$buffer.readableBytes()");
    private static final AstPattern BOUNDS = AstPattern.expression("$length >= 0 && $$upper");
    private static final AstPattern LIMIT = AstPattern.expression("$length <= $$limit");
    private static final AstPattern SKIP = AstPattern.statement("$buffer.skipBytes($length);");

    private QueryPayloadFallback() {}

    static RemainingBytes parse(
            Analyzer analyzer, MethodCallExpr payloadRead, boolean answer, SourceIndex.Source source) {
        if (payloadRead.getScope().isPresent()) throw new Unsupported("Query payload reader is not a local helper");
        var forwarding = source.method(payloadRead.getNameAsString(), 2);
        var forwarded = returned(forwarding);
        if (!forwarding.isStatic()
                || !(forwarded instanceof MethodCallExpr unknown)
                || unknown.getScope().isPresent()
                || !unknown.getArguments().stream()
                        .map(Object::toString)
                        .toList()
                        .equals(
                                answer
                                        ? List.of(forwarding.getParameter(1).getNameAsString())
                                        : forwarding.getParameters().stream()
                                                .map(p -> p.getNameAsString())
                                                .toList()))
            throw new Unsupported("Query payload reader has an additional layout");
        var fallback = source.method(unknown.getNameAsString(), answer ? 1 : 2);
        String buffer = fallback.getParameter(answer ? 0 : 1).getNameAsString();
        var statements = fallback.getBody().orElseThrow().getStatements();
        if (!fallback.isStatic()
                || statements.size() != 2
                || !(expression(statements.get(0)) instanceof VariableDeclarationExpr variables)
                || variables.getVariables().size() != 1
                || LENGTH.match(
                                variables.getVariable(0).getInitializer().orElse(null),
                                AstPattern.bindings().withName("buffer", buffer))
                        .isEmpty()
                || !(statements.get(1) instanceof IfStmt guard))
            throw new Unsupported("Query fallback is not a bounded remaining-byte reader");
        String length = variables.getVariable(0).getNameAsString();
        var names = AstPattern.bindings().withName("length", length).withName("buffer", buffer);
        var bounds = BOUNDS.match(guard.getCondition(), names)
                .flatMap(match -> match.refine("upper", LIMIT))
                .orElseThrow(() -> new Unsupported("Unknown query payload size bound"));
        int limit = Integer.parseInt(analyzer.integer(bounds.expression("limit"), source));
        if (limit < 0) throw new Unsupported("Negative query payload limit");
        if (!(guard.getThenStmt() instanceof BlockStmt accepted)
                || accepted.getStatements().size() != 2
                || SKIP.match(accepted.getStatement(0), names).isEmpty()
                || !(accepted.getStatement(1) instanceof ReturnStmt discarded))
            throw new Unsupported("Query fallback does not discard exactly its remaining bytes");
        verifyRejection(guard);
        String discardedName = discardedType(analyzer, discarded, fallback, answer, source);
        verifyDiscarded(analyzer, discardedName, answer);
        String projection =
                source.name() + "#discarded-query-data" + (answer ? ":includes-nullable-presence-byte" : "");
        return new RemainingBytes(Integer.toString(limit), projection);
    }

    private static void verifyRejection(IfStmt guard) {
        Statement rejected =
                guard.getElseStmt().orElseThrow(() -> new Unsupported("Query fallback has no size rejection"));
        if (rejected instanceof BlockStmt block && block.getStatements().size() == 1) rejected = block.getStatement(0);
        if (!(rejected instanceof ThrowStmt thrown)
                || !(thrown.getExpression() instanceof ObjectCreationExpr failure)
                || !failure.getTypeAsString().equals("IllegalArgumentException"))
            throw new Unsupported("Query fallback does not reject oversized data");
    }

    private static String discardedType(
            Analyzer analyzer,
            ReturnStmt discarded,
            MethodDeclaration fallback,
            boolean answer,
            SourceIndex.Source source) {
        if (answer
                && discarded.getExpression().orElse(null) instanceof FieldAccessExpr singleton
                && singleton.getNameAsString().equals("INSTANCE"))
            return analyzer.index.resolve(singleton.getScope().toString(), source);
        if (!answer
                && discarded.getExpression().orElse(null) instanceof ObjectCreationExpr value
                && value.getArguments().size() == 1
                && value.getArgument(0)
                        .toString()
                        .equals(fallback.getParameter(0).getNameAsString()))
            return analyzer.index.resolve(value.getTypeAsString(), source);
        throw new Unsupported("Unknown discarded query value");
    }

    private static void verifyDiscarded(Analyzer analyzer, String discardedName, boolean answer) {
        var source = analyzer.index.source(discardedName);
        var writer = source.method("write", 1);
        if (!(source.declaration() instanceof RecordDeclaration record)
                || record.getParameters().size() != (answer ? 0 : 1)
                || writer.getBody().isEmpty()
                || !writer.getBody().get().isEmpty()
                || !record.getConstructors().isEmpty()
                || record.getMembers().stream().anyMatch(m -> m instanceof CompactConstructorDeclaration)
                || !answer
                        && (!record.getParameter(0).getNameAsString().equals("id")
                                || !record.getMethodsByName("id").isEmpty()))
            throw new Unsupported("Discarded query value has additional serialized behavior");
        if (answer) {
            var singleton = source.declaration()
                    .getFieldByName("INSTANCE")
                    .flatMap(f -> f.getVariable(0).getInitializer())
                    .orElse(null);
            if (!(singleton instanceof ObjectCreationExpr value)
                    || !value.getArguments().isEmpty()
                    || !analyzer.index.resolve(value.getTypeAsString(), source).equals(discardedName))
                throw new Unsupported("Query answer singleton transforms its value");
        }
    }

    private static Expression returned(MethodDeclaration method) {
        var body = method.getBody().orElseThrow().getStatements();
        if (body.size() != 1 || !(body.get(0) instanceof ReturnStmt returned))
            throw new Unsupported("Query forwarding helper has extra operations");
        return returned.getExpression().orElseThrow(() -> new Unsupported("Empty query helper result"));
    }

    private static Expression expression(Statement statement) {
        if (!(statement instanceof ExpressionStmt expression)) throw new Unsupported("Unknown query statement");
        return expression.getExpression();
    }
}
