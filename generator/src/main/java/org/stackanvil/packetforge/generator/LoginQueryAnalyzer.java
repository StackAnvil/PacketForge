package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import java.util.*;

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

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        boolean answer =
                source.name().equals("net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket");
        if (!answer && !source.name().equals("net.minecraft.network.protocol.login.ClientboundCustomQueryPacket"))
            throw new Unsupported("Not a login query packet");
        var methods = CodecMethods.member(codec, source, analyzer.index);
        AstPattern.Bindings written = (answer ? ANSWER_WRITE : QUERY_WRITE)
                .require(
                        methods.write(),
                        AstPattern.bindings().withName("output", methods.output()),
                        answer ? "Unknown nullable query answer writer" : "Unknown query channel/payload writer");
        MethodCallExpr payloadRead;
        if (answer) {
            var read = ANSWER_READ.require(
                    methods.read(),
                    AstPattern.bindings().withName("input", methods.input()),
                    "Unknown query answer reader header");
            if (!analyzer.index.resolve(read.type("Packet").asString(), source).equals(source.name()))
                throw new Unsupported("Query answer reader constructs another packet");
            if (!(read.expression("payload") instanceof MethodCallExpr call))
                throw new Unsupported("Query answer payload reader is not a call");
            payloadRead = call;
        } else {
            var read = QUERY_READ.require(
                    methods.read(),
                    AstPattern.bindings().withName("input", methods.input()),
                    "Unknown query packet reader header");
            if (!(read.expression("payload") instanceof MethodCallExpr call))
                throw new Unsupported("Query payload reader is not a call");
            payloadRead = call;
        }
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
