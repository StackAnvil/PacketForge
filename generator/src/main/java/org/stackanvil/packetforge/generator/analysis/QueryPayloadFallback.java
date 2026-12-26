package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/**
 * Recognizes the bounded remaining-byte payload used as the fallback of a login query codec.
 * The forwarding chain must discard exactly the remaining bytes and preserve their size check.
 */
final class QueryPayloadFallback {
    private static final AstPattern QUERY = AstPattern.statement("return $fallback($channel, $buffer);");
    private static final AstPattern ANSWER = AstPattern.statement("return $fallback($buffer);");
    private static final AstPattern BOUNDED = AstPattern.statement("""
        {
            int $length = $buffer.readableBytes();
            if ($length >= 0 && $length <= $$limit) {
                $buffer.skipBytes($length);
                return $$discarded;
            } else throw $$failure;
        }
        """);
    private static final AstPattern CHANNEL = AstPattern.expression("new $Discarded($channel)");
    private static final AstPattern SINGLETON = AstPattern.expression("$$owner.INSTANCE");

    private QueryPayloadFallback() {}

    static RemainingBytes parse(
            Analyzer analyzer, MethodCallExpr payloadRead, boolean answer, SourceIndex.Source source) {
        if (payloadRead.getScope().isPresent()) throw new Unsupported("Query payload reader is not a local helper");
        var forwarding = source.method(payloadRead.getNameAsString(), 2);
        if (!forwarding.isStatic()) throw new Unsupported("Query payload reader is not static");
        var forwarded = (answer ? ANSWER : QUERY)
                .requireMethod(forwarding, "Query payload reader has an additional layout", "channel", "buffer");
        var fallback = source.method(forwarded.name("fallback"), answer ? 1 : 2);
        if (!fallback.isStatic()) throw new Unsupported("Query fallback is not static");
        var names = answer
                ? AstPattern.parameters(fallback, "buffer")
                : AstPattern.parameters(fallback, "channel", "buffer");
        var match = BOUNDED.require(
                fallback.getBody().orElseThrow(() -> new Unsupported("Missing query fallback")),
                names,
                "Query fallback is not a bounded remaining-byte reader");
        if (!(match.expression("failure") instanceof ObjectCreationExpr failure)
                || !failure.getTypeAsString().equals("IllegalArgumentException"))
            throw new Unsupported("Query fallback does not reject oversized data");
        int limit = Integer.parseInt(analyzer.integer(match.expression("limit"), source));
        if (limit < 0) throw new Unsupported("Negative query payload limit");
        var result = match.refine("discarded", answer ? SINGLETON : CHANNEL)
                .orElseThrow(() -> new Unsupported("Unknown discarded query value"));
        String discarded = answer
                ? analyzer.index.resolve(result.expression("owner").toString(), source)
                : result.resolvedType("Discarded", analyzer.index, source);
        verifyDiscarded(analyzer, discarded, answer);
        String projection =
                source.name() + "#discarded-query-data" + (answer ? ":includes-nullable-presence-byte" : "");
        return new RemainingBytes(Integer.toString(limit), projection);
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
            var singleton = source.findInitializer("INSTANCE").orElse(null);
            if (!(singleton instanceof ObjectCreationExpr value)
                    || !value.getArguments().isEmpty()
                    || !analyzer.index.resolve(value.getTypeAsString(), source).equals(discardedName))
                throw new Unsupported("Query answer singleton transforms its value");
        }
    }
}
