package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Retains the bounded custom data that vanilla's login query readers discard. */
final class LoginQueryAnalyzer {
    private static final AstPattern ANSWER_WRITE = AstPattern.statement("""
            {
                $output.writeVarInt(this.transactionId);
                $output.writeNullable(this.payload, ($out, $value) -> $value.write($out));
            }
            """);
    private static final AstPattern QUERY_WRITE = AstPattern.statement("""
            {
                $output.writeVarInt(this.transactionId);
                $output.writeIdentifier(this.payload.id());
                this.payload.write($output);
            }
            """);
    private static final AstPattern ANSWER_READ = AstPattern.statement("""
            {
                int $transactionId = $input.readVarInt();
                return new $Packet($transactionId, $$payload);
            }
            """);
    private static final AstPattern QUERY_READ = AstPattern.statement("""
            { this($input.readVarInt(), $$payload); }
            """);

    private final Analyzer analyzer;

    LoginQueryAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    static boolean accepts(SourceIndex.Source source) {
        return source.declaration() instanceof RecordDeclaration record
                && record.getParameters().size() == 2
                && record.getParameter(0).getTypeAsString().equals("int")
                && record.getParameter(0).getNameAsString().equals("transactionId")
                && record.getParameter(1).getNameAsString().equals("payload")
                && record.getMethods().stream()
                        .anyMatch(method -> method.isStatic()
                                && method.findFirst(
                                                MethodCallExpr.class,
                                                call -> call.getNameAsString().equals("readableBytes"))
                                        .isPresent());
    }

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        var methods = CodecMethods.member(codec, source, analyzer.index);
        boolean answer = !methods.constructor();
        (answer ? ANSWER_WRITE : QUERY_WRITE)
                .require(
                        methods.write(),
                        AstPattern.bindings().withName("output", methods.output()),
                        answer ? "Unknown nullable query answer writer" : "Unknown query channel/payload writer");
        var read = (answer ? ANSWER_READ : QUERY_READ)
                .require(
                        methods.read(),
                        AstPattern.bindings().withName("input", methods.input()),
                        answer ? "Unknown query answer reader header" : "Unknown query packet reader header");
        if (answer
                && !analyzer.index
                        .resolve(read.type("Packet").asString(), source)
                        .equals(source.name())) throw new Unsupported("Query answer reader constructs another packet");
        if (!(read.expression("payload") instanceof MethodCallExpr payloadRead))
            throw new Unsupported("Query payload reader is not a call");
        var fallback = QueryPayloadFallback.parse(analyzer, payloadRead, answer, source);
        Wire transaction = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "VAR_INT");
        List<Field> fields = new ArrayList<>();
        fields.add(new Field("transactionId", "int", transaction, transaction));
        if (!answer) {
            Wire channel = new Wire(
                    "net.kyori.adventure.key.Key",
                    JavaAst.qualified("WireCodecs.IDENTIFIER"),
                    "IDENTIFIER",
                    source.name() + "#payload.id");
            fields.add(new Field("channel", "Identifier", channel, channel));
        }
        fields.add(fallback.field("data"));
        return List.copyOf(fields);
    }
}
