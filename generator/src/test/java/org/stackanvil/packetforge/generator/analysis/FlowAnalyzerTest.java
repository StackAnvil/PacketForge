package org.stackanvil.packetforge.generator.analysis;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.flow.SymbolicExecution;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class FlowAnalyzerTest {
    @TempDir
    Path root;

    private Schema.Program lower(String body) throws Exception {
        return lower(body, "new");
    }

    private Schema.Program lower(String body, String reader) throws Exception {
        var path = root.resolve("example/Sample.java");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "package example;\n" + body);
        var analyzer = new Analyzer(root);
        return new ProgramLowerer(analyzer, analyzer.index.source("example.Sample"))
                .lower(StaticJavaParser.parseExpression("Packet.codec(Sample::write, Sample::" + reader + ")"))
                .program();
    }

    private void mismatch(String body) {
        var error = assertThrows(SourceIndex.Unsupported.class, () -> lower(body));
        assertInstanceOf(SymbolicExecution.Mismatch.class, error.getCause(), error::getMessage);
    }

    @Test
    void portFollowsClonesButCannotBeForgedBySpelling() {
        var emitter = new JavaFlowEmitter();
        var wire =
                new Schema.Wire("short", StaticJavaParser.parseExpression("WireCodecs.UNSIGNED_BYTE"), "UNSIGNED_BYTE");
        var read = emitter.read(wire, "input");
        assertEquals(
                "BYTE",
                JavaFlowEmitter.Transfer.of(read.clone()).orElseThrow().port().shape());
        var unrelated = StaticJavaParser.parseExpression(read.toString()).asMethodCallExpr();
        assertTrue(JavaFlowEmitter.Transfer.of(unrelated).isEmpty());
        var body = JavaAst.block(JavaAst.expressionStatement(read));
        assertThrows(SourceIndex.Unsupported.class, () -> emitter.emit(new CodecFlow(List.of()), body, body, null));
        assertEquals(
                StaticJavaParser.parseBlock("{WireCodecs.UNSIGNED_BYTE.decode(input);}"),
                JavaFlowEmitter.preview(body));
    }

    @Test
    void refusesToEmitAnUnvisitedTransferEvenWhenItsShapeMatches() {
        var emitter = new JavaFlowEmitter();
        var wire = BufferOperations.scalar("Int");
        var skipped = StaticJavaParser.parseStatement("if(false) {}").asIfStmt();
        skipped.setThenStmt(JavaAst.block(JavaAst.localStatement("int", "ignored", emitter.read(wire, "input"))));
        var reader = JavaAst.block(
                JavaAst.localStatement("int", "n", emitter.read(wire, "input")),
                skipped,
                JavaAst.returnValue(JavaAst.object("Sample", JavaAst.name("n"))));
        var writer = JavaAst.block(JavaAst.expressionStatement(
                emitter.write(wire, "output", StaticJavaParser.parseExpression("value.n()"))));
        var plan = new FlowAnalyzer(List.of("n"), emitter).layout(reader, writer);
        assertEquals(1, plan.paths().getFirst().sequence().size());
        var error = assertThrows(SourceIndex.Unsupported.class, () -> emitter.emit(plan, reader, writer, null));
        assertTrue(error.getMessage().contains("Unverified transfer"));
    }

    @Test
    void followsFlagsThroughRepeatedHelperCalls() throws Exception {
        String body = """
            class Sample {
                boolean first, second;
                Sample(FriendlyByteBuf in) {
                    int flags = in.readUnsignedByte();
                    this.first = unpack(flags, 1);
                    this.second = unpack(flags, 2);
                }
                static boolean unpack(int bits, int mask) { return (bits & mask) != 0; }
                static int pack(boolean a, boolean b) {
                    int bits = 0;
                    if (a) bits |= 1;
                    if (b) bits |= 2;
                    return bits;
                }
                void write(FriendlyByteBuf out) { out.writeByte(pack(this.first, this.second)); }
            }
            """;
        assertEquals(List.of("BYTE"), lower(body).operations());
        mismatch(body.replace("pack(this.first, this.second)", "pack(this.second, this.first)"));
        mismatch(body.replace("bits |= 1", "bits |= 4"));
    }

    @Test
    void checksComponentOrderAcrossClampedConstructorReads() throws Exception {
        String body = """
            import net.minecraft.core.BlockPos;
            class Sample {
                BlockPos pos;
                Sample(FriendlyByteBuf in) {
                    this.pos = new BlockPos(Math.clamp(in.readByte(), 0, 10), in.readByte(), in.readByte());
                }
                void write(FriendlyByteBuf out) {
                    out.writeByte(this.pos.getX());
                    out.writeByte(this.pos.getY());
                    out.writeByte(this.pos.getZ());
                }
            }
            """;
        assertEquals(List.of("BYTE"), lower(body).operations());
        mismatch(body.replace("getX()", "getZ()"));
    }

    @Test
    void checksOffsetsAndConditionalNestedReads() throws Exception {
        String body = """
            record Sample(int id, String value) {
                static Sample read(FriendlyByteBuf in) {
                    int id = in.readVarInt() - 1;
                    return id == -1 ? new Sample(-1, in.readUtf()) : new Sample(id, null);
                }
                void write(FriendlyByteBuf out) {
                    out.writeVarInt(this.id + 1);
                    if (this.value != null) out.writeUtf(this.value);
                }
            }
            """;
        assertEquals(List.of("UTF8", "VAR_INT"), lower(body, "read").operations());
        for (String invalid :
                List.of(body.replace("id + 1", "id + 2"), body.replace("value != null", "value == null"))) {
            var error = assertThrows(SourceIndex.Unsupported.class, () -> lower(invalid, "read"));
            assertInstanceOf(SymbolicExecution.Mismatch.class, error.getCause());
        }
    }

    @Test
    void tracksShortCircuitReadsOnlyOnTheTakenPath() throws Exception {
        String body = """
            class Sample {
                boolean enabled, active;
                Sample(FriendlyByteBuf in) {
                    this.enabled = in.readBoolean();
                    this.active = this.enabled && in.readBoolean();
                }
                void write(FriendlyByteBuf out) {
                    out.writeBoolean(this.enabled);
                    if (this.enabled) out.writeBoolean(this.active);
                }
            }
            """;
        assertEquals(List.of("BOOL"), lower(body).operations());
        mismatch(body.replace("if (this.enabled)", "if (!this.enabled)"));
    }

    @Test
    void rejectsDroppedUpperBitsWhenRepackingAWord() throws Exception {
        String body = """
            class Sample {
                boolean flag;
                int count;
                Sample(FriendlyByteBuf in) {
                    int word = in.readVarInt();
                    this.flag = (word & 1) != 0;
                    this.count = word >>> 1;
                }
                void write(FriendlyByteBuf out) {
                    out.writeVarInt((this.flag ? 1 : 0) | this.count << 1);
                }
            }
            """;
        assertEquals(List.of("VAR_INT"), lower(body).operations());
        mismatch(body.replace(" | this.count << 1", ""));
    }

    @Test
    void checksPackedLoopColumnsAndShifts() {
        String reader = """
            {
                int n = (int) WireCodecs.VAR_INT.decode(input);
                $packetforge_offsets = new short[WireCodecs.boundedCount(n, input.readableBytes())];
                $packetforge_data = new int[WireCodecs.boundedCount(n, input.readableBytes())];
                for(int k=0;k<n;k++){
                    long bits=(long) WireCodecs.VAR_LONG.decode(input);
                    $packetforge_offsets[k]=(short)(bits & 4095L);
                    $packetforge_data[k]=(int)(bits >>> 12);
                }
            }
            """;
        String writer = """
            {
                WireCodecs.VAR_INT.encode(output,(int)value.offsets().length);
                for(int i=0;i<value.offsets().length;i++){
                    WireCodecs.VAR_LONG.encode(output,(long)((long)value.data()[i] << 12 | value.offsets()[i]));
                }
            }
            """;
        var fields = List.of("offsets", "data");
        check(fields, reader, writer);
        for (String changed : List.of(
                writer.replace("<< 12", "<< 11"), writer.replace("data()", "offsets()"), writer.replace("i++", "++i")))
            assertThrows(SourceIndex.Unsupported.class, () -> check(fields, reader, changed));
        assertThrows(SourceIndex.Unsupported.class, () -> check(fields, reader.replace("4095L", "2047L"), writer));
    }

    @Test
    void rejectsChangedContinuationAndElementCodec() {
        String reader = """
            {
                $packetforge_entries = new java.util.ArrayList<>();
                int marker;
                do {
                    marker=(byte)WireCodecs.BYTE.decode(input);
                    Kind kind=Kind.values()[marker & 127];
                    Item item=Items.CODEC.decode(input);
                    $packetforge_entries.add(new org.stackanvil.packetforge.commons.Pair<>(kind,item));
                } while ((marker & -128) != 0);
            }
            """;
        String writer = """
            {
                int n=value.entries().size();
                for(int k=0;k<n;k++){
                    Pair pair=value.entries().get(k);
                    Kind kind=(Kind)pair.first();
                    boolean more=k!=n-1;
                    int tag=kind.ordinal();
                    WireCodecs.BYTE.encode(output,(byte)(more ? tag | -128 : tag));
                    Items.CODEC.encode(output,(Item)pair.second());
                }
            }
            """;
        var fields = List.of("entries");
        check(fields, reader, writer);
        for (String changed : List.of(
                writer.replace("-128", "-64"),
                writer.replace("Items.CODEC", "Other.CODEC"),
                writer.replace("n-1", "n-2")))
            assertThrows(SourceIndex.Unsupported.class, () -> check(fields, reader, changed));
    }

    private static void check(List<String> fields, String reader, String writer) {
        new FlowAnalyzer(fields, new JavaFlowEmitter())
                .layout(StaticJavaParser.parseBlock(reader), StaticJavaParser.parseBlock(writer));
    }

    @Test
    void enforcesLoopBudgetEvenWithoutTransfers() {
        var reader = "{for(int i=0;i<2147483647;i++) {}}";
        var failure = assertThrows(SourceIndex.InvalidLayout.class, () -> check(List.of(), reader, "{}"));
        assertTrue(failure.getMessage().contains("step limit"));
    }

    @Test
    void countedLoopsRequireStableIndexAndLimit() {
        for (String body : List.of("i++;", "--count;", "i = 4;", "count += 1;")) {
            var loop = StaticJavaParser.parseStatement("for(int i=0;i<count;i++){" + body + "}")
                    .asForStmt();
            assertTrue(SequenceFlow.counted(loop).isEmpty(), body);
        }
        var valid = StaticJavaParser.parseStatement("for(int i=0;i<count;++i) data[i]=in.readInt();")
                .asForStmt();
        assertTrue(SequenceFlow.counted(valid).isPresent());
    }
}
