package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class LoginQueryAnalyzerTest {
    @TempDir
    Path temporary;

    private static final String QUERY = """
        package net.minecraft.network.protocol.login;
        record RenamedQuery(int transactionId, Payload payload) {
            RenamedQuery(FriendlyByteBuf buffer) {
                this(buffer.readVarInt(), payload(buffer.readIdentifier(), buffer));
            }
            void write(FriendlyByteBuf target) {
                target.writeVarInt(this.transactionId);
                target.writeIdentifier(this.payload.id());
                this.payload.write(target);
            }
            static Payload payload(Identifier channel, FriendlyByteBuf bytes) { return discard(channel, bytes); }
            static Discarded discard(Identifier channel, FriendlyByteBuf bytes) {
                int count = bytes.readableBytes();
                if (count >= 0 && count <= 7) {
                    bytes.skipBytes(count);
                    return new Discarded(channel);
                } else { throw new IllegalArgumentException("Too much query data"); }
            }
        }
        """;

    private List<Schema.Field> analyze(String source, String discarded) throws Exception {
        Path directory = temporary.resolve("net/minecraft/network/protocol/login");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("RenamedQuery.java"), source);
        Files.writeString(
                directory.resolve("Discarded.java"), "package net.minecraft.network.protocol.login; " + discarded);
        var analyzer = new Analyzer(temporary);
        return new ModelExtractor(analyzer)
                .extract(
                        StaticJavaParser.parseExpression("Packet.codec(RenamedQuery::write, RenamedQuery::new)"),
                        analyzer.index.source("net.minecraft.network.protocol.login.RenamedQuery"),
                        "RenamedQuery")
                .fields();
    }

    private static final String DISCARDED = "record Discarded(Identifier id) { void write(FriendlyByteBuf target) {} }";

    @Test
    void extractsBoundedDiscardedDataSeparatelyFromTheTransactionAndChannel() throws Exception {
        var fields = analyze(QUERY, DISCARDED);
        assertEquals(
                List.of("transactionId", "channel", "data"),
                fields.stream().map(Schema.Field::name).toList());
        assertEquals("net.kyori.adventure.key.Key", fields.get(1).read().type());
        assertEquals("net.kyori.adventure.key.Key", fields.get(1).write().type());
        assertEquals(
                "WireCodecs.remainingBytes(7)", fields.get(2).read().codec().toString());
        assertEquals(
                "WireCodecs.remainingBytes(Integer.MAX_VALUE)",
                fields.get(2).write().codec().toString());
        assertTrue(fields.get(2).read().projection().contains("discarded-query-data"));
    }

    @Test
    void identifiesTheFirstMismatchedOperationInARenamedPacket() {
        var failure = assertThrows(
                SourceIndex.Unsupported.class,
                () -> analyze(QUERY.replace("target.writeIdentifier", "target.writeUtf"), DISCARDED));
        assertTrue(failure.getMessage().contains("at line "));
        assertTrue(failure.getMessage().contains("expected $output.writeIdentifier"));
        assertTrue(failure.getMessage().contains("found target.writeUtf"));
    }

    @Test
    void rejectsPartialDiscardingChangedHeadersAndSerializedFallbackValues() {
        for (String source : List.of(
                QUERY.replace("bytes.skipBytes(count)", "bytes.skipBytes(count - 1)"),
                QUERY.replace("count <= 7", "count < 7"),
                QUERY.replace("discard(channel, bytes)", "discard(bytes, channel)"),
                QUERY.replace("new Discarded(channel)", "new Discarded(other)"),
                QUERY.replace("new IllegalArgumentException", "new IllegalStateException"),
                QUERY.replace("buffer.readVarInt()", "buffer.readInt()"),
                QUERY.replace("target.writeIdentifier(this.payload.id())", "target.writeUtf(this.payload.id())"),
                QUERY.replace("return discard(channel, bytes)", "return knownOrUnknown(channel, bytes)"))) {
            assertThrows(SourceIndex.Unsupported.class, () -> analyze(source, DISCARDED));
        }
        assertThrows(
                SourceIndex.Unsupported.class,
                () -> analyze(QUERY, DISCARDED.replace("{}", "{ target.writeByte(1); }")));
    }
}
