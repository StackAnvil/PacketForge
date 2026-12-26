package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class ModelExtractorTest {
    @TempDir
    Path temporary;

    private ModelLayout extract(String name, String body, String codec) throws Exception {
        Path file = temporary.resolve(name.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package " + name.substring(0, name.lastIndexOf('.')) + ";\n" + body);
        var analyzer = new Analyzer(temporary);
        return new ModelExtractor(analyzer)
                .extract(
                        StaticJavaParser.parseExpression(codec),
                        analyzer.index.source(name),
                        MinecraftNames.generated(analyzer.index.source(name)));
    }

    @Test
    void matchesSwitchCasesToIndependentWriterConditions() throws Exception {
        String body = """
            class Tagged {
                int tag,number;
                Tagged(FriendlyByteBuf in) {
                    this.tag=in.readVarInt();
                    switch(this.tag) {
                        case 1 -> { this.number=in.readInt(); }
                        case 2 -> { this.number=in.readVarInt(); }
                        default -> { this.number=0; }
                    }
                }
                void write(FriendlyByteBuf out) {
                    out.writeVarInt(this.tag);
                    if(this.tag==2) out.writeVarInt(this.number);
                    if(this.tag==1) out.writeInt(this.number);
                }
            }
            """;
        String codec = "Packet.codec(Tagged::write, Tagged::new)";
        var program = extract("example.Tagged", body, codec).program();
        assertEquals(List.of("INT", "VAR_INT"), program.operations());
        var failure = assertThrows(
                SourceIndex.Unsupported.class,
                () -> extract("example.Tagged", body.replace("tag==2", "tag==3"), codec));
        assertTrue(failure.getMessage().contains("Symbolic wire mismatch"), failure::getMessage);
    }

    @Test
    void mapsRecordArgumentsByPositionWhenPackingBits() throws Exception {
        String body = """
            record Options(boolean left, boolean right) {
                static Options read(FriendlyByteBuf in) {
                    int flags=in.readByte();
                    boolean a=(flags & 1)!=0;
                    boolean b=(flags & 2)!=0;
                    return new Options(a,b);
                }
                void write(FriendlyByteBuf out) {
                    int mask=0;
                    if(this.left) mask |= 1;
                    if(this.right) mask |= 2;
                    out.writeByte(mask);
                }
            }
            """;
        String codec = "Packet.codec(Options::write, Options::read)";
        assertEquals(
                List.of("BYTE"),
                extract("example.Options", body, codec).program().operations());
        var failure = assertThrows(
                SourceIndex.Unsupported.class,
                () -> extract("example.Options", body.replace("Options(a,b)", "Options(b,a)"), codec));
        assertTrue(failure.getMessage().contains("incorrect flag"), failure::getMessage);
    }

    @Test
    void followsPackedFlagsThroughBothBranchesAndChecksValueIdentity() throws Exception {
        String body = """
            class Packed {
                boolean present;
                int first, second;
                Packed(FriendlyByteBuf in) {
                    int bits=in.readByte();
                    this.present=(bits & 2)!=0;
                    if(this.present) {
                        this.first=in.readVarInt();
                        this.second=in.readVarInt();
                    }
                }
                void write(FriendlyByteBuf out) {
                    out.writeByte(this.present ? 2 : 0);
                    if(this.present) {
                        out.writeVarInt(this.first);
                        out.writeVarInt(this.second);
                    }
                }
            }
            """;
        String codec = "Packet.codec(Packed::write, Packed::new)";
        var layout = extract("example.Packed", body, codec);
        assertEquals(List.of("BYTE", "VAR_INT"), layout.program().operations());
        for (String invalid : List.of(
                body.replace("? 2", "? 1"),
                body.replace("if(this.present) {\n            out", "if(!this.present) {\n            out"),
                body.replace("out.writeVarInt(this.second);", ""),
                body.replace("out.writeVarInt(this.first);", "out.writeVarInt(this.second);"),
                body.replace("out.writeVarInt(this.first);", "out.writeInt(this.first);"))) {
            assertNotEquals(body, invalid);
            var failure = assertThrows(SourceIndex.Unsupported.class, () -> extract("example.Packed", invalid, codec));
            assertTrue(failure.getMessage().contains("Symbolic wire mismatch"), failure::getMessage);
        }
    }

    @Test
    void vectorLambdasAllowRenamedParametersButRequireTheSameBufferAndCoordinateOrder() throws Exception {
        String body = """
                import net.minecraft.world.phys.Vec3;
                record Position(Optional<Vec3> pos) {
                    Position(FriendlyByteBuf in) {
                        this(in.readOptional(buf -> { return new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble()); }));
                    }
                    void write(FriendlyByteBuf out) {
                        out.writeOptional(this.pos, (target, point) -> {
                            target.writeDouble(point.x());
                            target.writeDouble(point.y());
                            target.writeDouble(point.z());
                        });
                    }
                }
                """;
        String codec = "Packet.codec(Position::write, Position::new)";
        var layout = extract("example.Position", body, codec);
        assertEquals("optional<VECTOR3>", layout.fields().getFirst().read().shape());
        for (String invalid : List.of(
                body.replace("point.x()", "point.z()"),
                body.replace("new Vec3(buf.", "new Vec3(other."),
                body.replace("import net.minecraft.world.phys", "import other")))
            assertThrows(SourceIndex.Unsupported.class, () -> extract("example.Position", invalid, codec));
    }

    @Test
    void directFieldLayoutDoesNotNeedAnImperativeProgram() throws Exception {
        var layout = extract("net.minecraft.fixture.Value", """
                record Value(int count) {
                    Value(FriendlyByteBuf input) { this(input.readVarInt()); }
                    void write(FriendlyByteBuf output) { output.writeVarInt(this.count); }
                }
                """, "Packet.codec(Value::write, Value::new)");
        assertEquals(
                List.of("count"),
                layout.fields().stream().map(Schema.Field::name).toList());
        assertEquals("VAR_INT", layout.fields().getFirst().read().shape());
        assertNull(layout.program());
    }

    @Test
    void imperativeFallbackRetainsBranchesThatTheDirectRuleCannotLower() throws Exception {
        var layout = extract("net.minecraft.fixture.Flags", """
                class Flags {
                    boolean enabled;
                    Flags(FriendlyByteBuf input) {
                        int flags = input.readByte();
                        this.enabled = (flags & 2) != 0;
                    }
                    void write(FriendlyByteBuf output) { output.writeByte(this.enabled ? 2 : 0); }
                }
                """, "Packet.codec(Flags::write, Flags::new)");
        assertEquals(
                List.of("enabled"),
                layout.fields().stream().map(Schema.Field::name).toList());
        assertNotNull(layout.program());
        assertEquals(List.of("BYTE"), layout.program().operations());
    }

    @Test
    void ordinaryRecordWithTransactionFieldsKeepsItsOwnLayout() throws Exception {
        var layout = extract("net.minecraft.fixture.Transfer", """
            record Transfer(int transactionId, int payload) {
                Transfer(FriendlyByteBuf in){this(in.readVarInt(),in.readInt());}
                void write(FriendlyByteBuf out){out.writeVarInt(this.transactionId);out.writeInt(this.payload);}
            }
            """, "Packet.codec(Transfer::write, Transfer::new)");
        assertEquals(
                List.of("VAR_INT", "INT"),
                layout.fields().stream().map(f -> f.read().shape()).toList());
    }

    @Test
    void specializedFailureIsTerminalEvenWhenAGeneralRuleWouldAcceptTheCodec() {
        var failure = assertThrows(
                SourceIndex.Unsupported.class,
                () -> extract(
                        "net.minecraft.network.protocol.game.ClientboundCommandsPacket",
                        "class ClientboundCommandsPacket {}",
                        "StreamCodec.unit(new ClientboundCommandsPacket())"));
        assertTrue(failure.getMessage().contains("Unknown command packet composite layout"));
        assertTrue(failure.getMessage().contains("StreamCodec.composite"));
        assertTrue(failure.getMessage().contains("StreamCodec.unit"));
    }

    @Test
    void unmatchedImperativeShapeKeepsTheOriginalDiagnostic() {
        var failure = assertThrows(
                SourceIndex.Unsupported.class, () -> extract("net.minecraft.fixture.Value", "class Value {}", "42"));
        assertEquals("Unsupported codec declaration: 42", failure.getMessage());
        assertFalse(CodecMethods.accepts(StaticJavaParser.parseExpression("42")));
    }

    @Test
    void rejectedReadWriteLayoutsKeepTheUsefulFallbackDiagnostics() {
        var failure = assertThrows(
                SourceIndex.Unsupported.class,
                () -> extract("net.minecraft.fixture.Value", """
                        record Value(int count) {
                            Value(FriendlyByteBuf input) { this(input.readVarInt()); }
                            void write(FriendlyByteBuf output) { output.writeInt(this.count); }
                        }
                        """, "Packet.codec(Value::write, Value::new)"));
        assertTrue(failure.getMessage().contains("Reader/writer wire types differ for count"));
        assertTrue(failure.getMessage().contains("; imperative:"));
        assertTrue(failure.getMessage().contains("; projection:"));
    }
}
