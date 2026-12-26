package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.stmt.Statement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class CodecHeaderTest {
    @TempDir
    Path temporary;

    private record Fixture(Analyzer analyzer, SourceIndex.Source source) {}

    private Fixture fixture() throws Exception {
        Path file = temporary.resolve("fixture/Packet.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package fixture;
                record Packet(int first, int second) {
                    Packet(FriendlyByteBuf input) {
                        int first = input.readVarInt();
                        this.second = input.readVarInt();
                    }
                    void write(FriendlyByteBuf output) {
                        output.writeVarInt(this.first);
                        output.writeVarInt(this.second);
                    }
                }
                """);
        var analyzer = new Analyzer(temporary);
        return new Fixture(analyzer, analyzer.index.source("fixture.Packet"));
    }

    private List<Schema.Field> verify(
            Fixture fixture, String firstRead, String secondRead, String firstWrite, String secondWrite) {
        List<Statement> reads = List.of(statement(firstRead), statement(secondRead));
        List<Statement> writes = List.of(statement(firstWrite), statement(secondWrite));
        return CodecHeader.verify(fixture.analyzer(), reads, writes, "input", "output", fixture.source());
    }

    private static Statement statement(String source) {
        return StaticJavaParser.parseStatement(source);
    }

    @Test
    void preservesSourceTypeSpellingForParameterizedReads() throws Exception {
        var read = CodecHeader.read(
                        statement("Either<UUID, String> item = input.readEither();"),
                        fixture().source())
                .orElseThrow();
        assertEquals("Either<UUID,String>", read.type());
    }

    @Test
    void verifiesMixedLocalAndDirectFieldHeadersInOrder() throws Exception {
        var fields = verify(
                fixture(),
                "int first = input.readVarInt();",
                "this.second = input.readVarInt();",
                "output.writeVarInt(this.first);",
                "output.writeVarInt(this.second);");
        assertEquals(
                List.of("first", "second"),
                fields.stream().map(Schema.Field::name).toList());
        assertTrue(fields.stream().allMatch(field -> field.read().shape().equals("VAR_INT")));
        assertTrue(fields.stream().allMatch(field -> field.read().equals(field.write())));
    }

    @Test
    void rejectsCountMismatchWireWidthMismatchAndTransformedFields() throws Exception {
        var fixture = fixture();
        assertThrows(
                Unsupported.class,
                () -> CodecHeader.verify(
                        fixture.analyzer(),
                        List.of(statement("int first = input.readVarInt();")),
                        List.of(
                                statement("output.writeVarInt(this.first);"),
                                statement("output.writeVarInt(this.second);")),
                        "input",
                        "output",
                        fixture.source()));
        assertThrows(
                Unsupported.class,
                () -> verify(
                        fixture,
                        "int first = input.readVarInt();",
                        "this.second = input.readVarInt();",
                        "output.writeVarInt(this.first);",
                        "output.writeInt(this.second);"));
        assertThrows(
                Unsupported.class,
                () -> verify(
                        fixture,
                        "int first = input.readVarInt() + 1;",
                        "this.second = input.readVarInt();",
                        "output.writeVarInt(this.first);",
                        "output.writeVarInt(this.second);"));
        assertThrows(
                Unsupported.class,
                () -> verify(
                        fixture,
                        "int first = input.readVarInt();",
                        "this.second = input.readVarInt();",
                        "output.writeVarInt(this.second);",
                        "output.writeVarInt(this.second);"));
        assertThrows(
                Unsupported.class,
                () -> verify(
                        fixture,
                        "int first = input.readVarInt();",
                        "this.second = input.readVarInt();",
                        "output.writeVarInt(this.first);",
                        "output.writeVarInt(transform(this.second));"));
    }
}
