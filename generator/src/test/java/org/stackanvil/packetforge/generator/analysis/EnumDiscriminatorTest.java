package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class EnumDiscriminatorTest {
    @TempDir
    Path temporary;

    private record Fixture(Analyzer analyzer, SourceIndex.Source source) {}

    private Fixture fixture() throws Exception {
        Path directory = temporary.resolve("fixture");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("Kind.java"), "package fixture; enum Kind { FIRST, SECOND }");
        Files.writeString(directory.resolve("Packet.java"), "package fixture; class Packet { Kind kind; }");
        var analyzer = new Analyzer(temporary);
        return new Fixture(analyzer, analyzer.index.source("fixture.Packet"));
    }

    private EnumDiscriminator read(Fixture fixture, String expression) {
        return EnumDiscriminator.tag(
                        fixture.analyzer(),
                        StaticJavaParser.parseStatement("Kind tag = " + expression + ";"),
                        "input",
                        fixture.source())
                .discriminator();
    }

    @Test
    void resolvesEnumTypeAndOrdinalWire() throws Exception {
        var discriminator = read(fixture(), "input.readEnum(Kind.class)");
        assertEquals("fixture.Kind", discriminator.name());
        assertEquals("enum:fixture.Kind", discriminator.wire().shape());
        assertTrue(discriminator.wire().codec().toString().startsWith("WireCodecs.enumOrdinal("));
    }

    @Test
    void rejectsOtherScopesOperationsAndNonEnumTargets() throws Exception {
        var fixture = fixture();
        assertThrows(Unsupported.class, () -> read(fixture, "other.readEnum(Kind.class)"));
        assertThrows(Unsupported.class, () -> read(fixture, "input.readVarInt()"));
        assertThrows(Unsupported.class, () -> read(fixture, "input.readEnum(Packet.class)"));
        assertThrows(Unsupported.class, () -> read(fixture, "input.readEnum()"));
    }
}
