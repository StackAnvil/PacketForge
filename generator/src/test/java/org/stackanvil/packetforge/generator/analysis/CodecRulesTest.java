package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class CodecRulesTest {
    @TempDir
    Path temporary;

    private record Fixture(Analyzer analyzer, SourceIndex.Source source) {}

    private Fixture fixture() throws Exception {
        Path file = temporary.resolve("fixture/Constants.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package fixture;
                class Constants {
                    static final int LIMIT = 12;
                }
                """);
        var analyzer = new Analyzer(temporary);
        return new Fixture(analyzer, analyzer.index.source("fixture.Constants"));
    }

    private Optional<Schema.Wire> match(Fixture fixture, String expression) {
        var result = CodecRules.match(
                StaticJavaParser.parseExpression(expression).asMethodCallExpr(),
                fixture.analyzer(),
                fixture.source(),
                new CodecRules.Scope(
                        e -> fixture.analyzer().codec(e, fixture.source()),
                        e -> e,
                        e -> fixture.analyzer().integer(e, fixture.source())));
        return result instanceof Match.Absent ? Optional.empty() : Optional.of(result.require());
    }

    @Test
    void evaluatesLimitsInTheirDeclaringScopeAndRejectsCycles() throws Exception {
        var fixture = fixture();
        Files.writeString(temporary.resolve("fixture/Factory.java"), """
                package fixture;
                class Factory {
                    static final int LIMIT = 7;
                    static final int LOOP = LOOP + 1;
                    static Object text(int n) { return ByteBufCodecs.stringUtf8(n + LIMIT); }
                }
                """);
        var wire = fixture.analyzer().codec(StaticJavaParser.parseExpression("Factory.text(LIMIT)"), fixture.source());
        assertEquals(StaticJavaParser.parseExpression("WireCodecs.string(19)"), wire.codec());
        assertThrows(
                Unsupported.class,
                () -> fixture.analyzer().integer(StaticJavaParser.parseExpression("Factory.LOOP"), fixture.source()));
    }

    @Test
    void ignoresTypeWitnessesAndResolvesOperandsInSourceScope() throws Exception {
        var fixture = fixture();
        var plain = match(fixture, "ByteBufCodecs.stringUtf8(LIMIT)").orElseThrow();
        var witnessed =
                match(fixture, "ByteBufCodecs.<String>stringUtf8(LIMIT)").orElseThrow();
        assertEquals(plain, witnessed);
        assertEquals("UTF8", witnessed.shape());
        assertEquals(StaticJavaParser.parseExpression("WireCodecs.string(12)"), witnessed.codec());
    }

    @Test
    void boundedMethodsAndFactoriesAgreeWithoutInventingAByteArrayWriterLimit() throws Exception {
        var fixture = fixture();
        var buffers = fixture.analyzer().buffers;
        var source = fixture.source();
        var bytes = match(fixture, "ByteBufCodecs.byteArray(LIMIT)").orElseThrow();
        assertEquals(bytes, buffers.read(StaticJavaParser.parseExpression("buf.readByteArray(LIMIT)"), "buf", source));
        assertThrows(
                Unsupported.class,
                () -> buffers.write(
                        StaticJavaParser.parseExpression("buf.writeByteArray(this.data, LIMIT)")
                                .asMethodCallExpr(),
                        "buf",
                        "data",
                        bytes,
                        source));
        var text = match(fixture, "ByteBufCodecs.stringUtf8(LIMIT)").orElseThrow();
        assertEquals(
                text,
                buffers.write(
                        StaticJavaParser.parseExpression("buf.writeUtf(this.data, LIMIT)")
                                .asMethodCallExpr(),
                        "buf",
                        "data",
                        text,
                        source));
    }

    @Test
    void matchesDirectionalCollectionMethodsAndRejectsUnknownWriters() throws Exception {
        var fixture = fixture();
        var buffers = fixture.analyzer().buffers;
        var source = fixture.source();
        var list = buffers.read(
                StaticJavaParser.parseExpression("buf.readList(FriendlyByteBuf::readVarInt)"), "buf", source);
        assertEquals("list<VAR_INT>", list.shape());
        assertEquals(
                list,
                buffers.write(
                        StaticJavaParser.parseExpression("buf.writeCollection(this.data,FriendlyByteBuf::writeVarInt)")
                                .asMethodCallExpr(),
                        "buf",
                        "data",
                        list,
                        source));
        for (String invalid : java.util.List.of(
                "buf.writeList(this.data,FriendlyByteBuf::writeVarInt)",
                "buf.writeCollection(this.data,FriendlyByteBuf::writeUnsignedByte)",
                "buf.writeCollection(this.data)"))
            assertThrows(
                    Unsupported.class,
                    () -> buffers.write(
                            StaticJavaParser.parseExpression(invalid).asMethodCallExpr(), "buf", "data", list, source));
    }

    @Test
    void matchesNestedFactoriesAndCollectionsByWholeCall() throws Exception {
        var fixture = fixture();
        var optional = match(fixture, "ByteBufCodecs.optional(ByteBufCodecs.stringUtf8(LIMIT))")
                .orElseThrow();
        assertEquals("optional<UTF8>", optional.shape());
        var list = match(fixture, "ByteBufCodecs.stringUtf8(LIMIT).apply(ByteBufCodecs.list())")
                .orElseThrow();
        assertEquals("list<UTF8>", list.shape());
        var bounded = match(fixture, "ByteBufCodecs.stringUtf8(LIMIT).apply(ByteBufCodecs.list(4))")
                .orElseThrow();
        assertEquals("list<UTF8>", bounded.shape());
        assertEquals(StaticJavaParser.parseExpression("WireCodecs.list(WireCodecs.string(12), 4)"), bounded.codec());
    }

    @Test
    void rejectsWholeCallMismatchesWithoutEvaluatingOperands() throws Exception {
        var fixture = fixture();
        assertTrue(match(fixture, "ByteBufCodecs.stringUtf8()").isEmpty());
        assertTrue(match(fixture, "ByteBufCodecs.stringUtf8(UNKNOWN, 1)").isEmpty());
        assertTrue(match(fixture, "ByteBufCodecs.other(UNKNOWN)").isEmpty());
    }

    @Test
    void propagatesFailedOperandsInsteadOfFallingThrough() throws Exception {
        var fixture = fixture();
        var failure = assertThrows(Unsupported.class, () -> match(fixture, "ByteBufCodecs.stringUtf8(UNKNOWN)"));
        assertTrue(failure.getMessage().contains("ByteBufCodecs.stringUtf8($$max)"));
        assertTrue(failure.getMessage().contains("ByteBufCodecs.stringUtf8(UNKNOWN)"));
        assertTrue(failure.getMessage().contains("fixture.Constants"));
        assertThrows(
                Unsupported.class,
                () -> match(
                        fixture,
                        "ByteBufCodecs.map(ByteBufCodecs.stringUtf8(LIMIT), ByteBufCodecs.stringUtf8(LIMIT), UNKNOWN, 4)"));
    }

    @Test
    void countsOnlySuccessfulRulesWithinTheCurrentAnalysis() throws Exception {
        var first = fixture();
        String pattern = "ByteBufCodecs.stringUtf8($$max)";
        assertEquals(0, first.analyzer().ruleCounts.get(pattern));
        match(first, "ByteBufCodecs.stringUtf8(8)").orElseThrow();
        assertThrows(Unsupported.class, () -> match(first, "ByteBufCodecs.stringUtf8(UNKNOWN)"));
        assertEquals(1, first.analyzer().ruleCounts.get(pattern));
        assertEquals(0, fixture().analyzer().ruleCounts.get(pattern));
    }

    @Test
    void resolvesScalarAndCodecOperandsInTheSameFactoryScope() throws Exception {
        var f = fixture();
        var resolver = f.analyzer().evaluator;
        var bindings = java.util.Map.of(
                "domain",
                        new ExpressionEvaluator.Value(
                                StaticJavaParser.parseExpression("DamagePredicate.CODEC"), f.source()),
                "limit", new ExpressionEvaluator.Value(StaticJavaParser.parseExpression("12"), f.source()));
        var factory = new ExpressionEvaluator.Value(
                StaticJavaParser.parseExpression("ByteBufCodecs.fromCodec(domain).apply(ByteBufCodecs.list(limit))"),
                f.source(),
                bindings,
                java.util.List.of());
        var wire = resolver.codec(factory);
        assertEquals("list<NBT:fixture.Constants#DamagePredicate.CODEC>", wire.shape());
        assertEquals(StaticJavaParser.parseExpression("WireCodecs.list(NbtCodecs.TAG,12)"), wire.codec());
    }
}
