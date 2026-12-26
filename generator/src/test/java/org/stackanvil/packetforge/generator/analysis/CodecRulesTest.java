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
                new CodecRules.Scope(e -> fixture.analyzer().codec(e, fixture.source()), e -> e));
        return result instanceof Match.Absent ? Optional.empty() : Optional.of(result.require());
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
        var resolver = new StaticCodecResolver(f.analyzer());
        var bindings = java.util.Map.of(
                "domain",
                        new StaticCodecResolver.Value(
                                StaticJavaParser.parseExpression("DamagePredicate.CODEC"), f.source()),
                "limit", new StaticCodecResolver.Value(StaticJavaParser.parseExpression("12"), f.source()));
        var factory = new StaticCodecResolver.Value(
                StaticJavaParser.parseExpression("ByteBufCodecs.fromCodec(domain).apply(ByteBufCodecs.list(limit))"),
                f.source(),
                bindings,
                java.util.List.of());
        var wire = resolver.codec(factory);
        assertEquals("list<NBT:fixture.Constants#DamagePredicate.CODEC>", wire.shape());
        assertEquals(StaticJavaParser.parseExpression("WireCodecs.list(NbtCodecs.TAG,12)"), wire.codec());
    }
}
