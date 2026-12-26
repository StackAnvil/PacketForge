package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.List;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;

/** Checks the dependent movement-delta layout before using its shared wire primitive. */
record MovementDeltaAnalyzer(Analyzer analyzer) {

    private static final AstPattern READ = AstPattern.statement("""
        {
            if ($count <= 0) {
                short $x = $in.readShort();
                short $y = $in.readShort();
                short $z = $in.readShort();
                return new VecDelta.Linear($x, $y, $z);
            }
            boolean $start = $in.readBoolean();
            int $max = $in.readableBytes() / 7;
            if ($count > $max) throw new DecoderException($$message);
            $List $steps = new ArrayList<>($count);
            for (int $i = 0; $i < $count; $i++) {
                int $ticks = $in.readVarInt();
                short $dx = $in.readShort();
                short $dy = $in.readShort();
                short $dz = $in.readShort();
                $steps.add(new VecDelta.Stepped.DeltaStep($dx, $dy, $dz, $ticks));
            }
            return new VecDelta.Stepped($steps, $start);
        }
        """);
    private static final AstPattern WRITE = AstPattern.statement("""
        {
            VecDelta $value = $delta;
            while (true) {
                switch ($value) {
                    case VecDelta.Linear(short $x, short $y, short $z):
                        $out.writeShort($x);
                        $out.writeShort($y);
                        $out.writeShort($z);
                        break;
                    case VecDelta.Stepped(List<VecDelta.Stepped.DeltaStep> $steps, boolean $start):
                        $out.writeBoolean($start);
                        for (VecDelta.Stepped.DeltaStep $step : $steps) {
                            $out.writeVarInt($step.ticks);
                            $out.writeShort($step.xa);
                            $out.writeShort($step.ya);
                            $out.writeShort($step.za);
                        }
                        break;
                    default: throw new MatchException(null, null);
                }
                return;
            }
        }
        """);

    Wire value() {
        var source = analyzer.index.source("net.minecraft.network.protocol.game.VecDelta");
        var read = source.method("read", 2);
        var write = source.method("write", 2);
        READ.require(
                read.getBody().orElseThrow(),
                AstPattern.parameters(read, "in", "count"),
                "Movement-delta reader changed");
        WRITE.require(
                write.getBody().orElseThrow(),
                AstPattern.parameters(write, "out", "delta"),
                "Movement-delta writer changed");
        var linear = analyzer.index.source(source.name() + ".Linear").declaration();
        var step = analyzer.index.source(source.name() + ".Stepped.DeltaStep").declaration();
        if (!(linear instanceof RecordDeclaration a)
                || !(step instanceof RecordDeclaration b)
                || !a.getParameters().stream()
                        .map(p -> p.getTypeAsString())
                        .toList()
                        .equals(List.of("short", "short", "short"))
                || !b.getParameters().stream()
                        .map(p -> p.getTypeAsString())
                        .toList()
                        .equals(List.of("short", "short", "short", "int")))
            throw new Unsupported("Movement-delta value records changed");
        return new Wire(
                "org.stackanvil.packetforge.commons.MovementDelta",
                null,
                "program-dependent:MOVEMENT_DELTA",
                source.name() + "#read/write");
    }
}
