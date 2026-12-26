package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

/**
 * Summarizes an unbounded sequence as one wire value only after matching both complete
 * loops. Repeated captures prove that the count, index, component order and bit layout agree.
 */
final class SequenceFlow {
    private static final AstPattern PACKED_READ = AstPattern.statement("""
        {
            int $count = (int) WireCodecs.VAR_INT.decode(input);
            $positions = new short[WireCodecs.boundedCount($count, input.readableBytes())];
            $states = new int[WireCodecs.boundedCount($count, input.readableBytes())];
            for(int $i=0; $i<$count; $i++){
                long $word = (long) WireCodecs.VAR_LONG.decode(input);
                $positions[$i] = (short) ($word & 4095L);
                $states[$i] = (int) ($word >>> 12);
            }
        }
        """);
    private static final AstPattern PACKED_WRITE = AstPattern.statement("""
        {
            WireCodecs.VAR_INT.encode(output, (int) value.$low().length);
            for(int $j=0; $j<value.$low().length; $j++){
                WireCodecs.VAR_LONG.encode(output, (long) ((long) value.$high()[$j] << 12 | value.$low()[$j]));
            }
        }
        """);
    private static final AstPattern CONTINUED_READ = AstPattern.statement("""
        {
            $items = new java.util.ArrayList<>();
            int $id;
            do {
                $id = (byte) WireCodecs.BYTE.decode(input);
                $Slot $slot = $$enum.values()[$id & 127];
                $Item $item = $$codec.decode(input);
                $items.add(new org.stackanvil.packetforge.commons.Pair<>($slot,$item));
            } while (($id & -128) != 0);
        }
        """);
    private static final AstPattern CONTINUED_WRITE = AstPattern.statement("""
        {
            int $size = value.$list().size();
            for(int $j=0; $j<$size; $j++){
                $Pair $pair = value.$list().get($j);
                $Slot $entry = ($Slot) $pair.first();
                boolean $more = $j != $size-1;
                int $ordinal = $entry.ordinal();
                WireCodecs.BYTE.encode(output,(byte) ($more ? $ordinal | -128 : $ordinal));
                $$codec.encode(output, ($Item) $pair.second());
            }
        }
        """);
    private static final AstPattern FIXED_READ = AstPattern.statement("""
        {
            byte[] $bytes = new byte[$$size];
            WireCodecs.readFixedInto(input,$bytes);
            return new $Model($bytes);
        }
        """);
    private static final AstPattern FIXED_WRITE = AstPattern.statement("""
        WireCodecs.fixedBytes(value.$field().length).encode(output,value.$field());
        """);

    record Summary(int readerPrefix, int writerPrefix, Port port, List<String> fields) {}

    static Optional<Summary> match(BlockStmt reader, BlockStmt writer, List<String> fields) {
        var fixed = FIXED_READ.match(reader);
        if (fixed.isPresent()) {
            var pair = FIXED_WRITE.require(writer, fixed.get(), "Fixed bytes writer changed");
            if (!(pair.expression("size") instanceof IntegerLiteralExpr size)
                    || !fields.equals(List.of(pair.name("field"))))
                throw new Unsupported("Fixed byte length or projection changed");
            return Optional.of(new Summary(0, 0, new Port(0, "bytes[" + size.asNumber() + "]"), fields));
        }
        if (reader.getStatements().isEmpty()) return Optional.empty();
        var last = reader.getStatement(reader.getStatements().size() - 1);
        boolean packed = last instanceof ForStmt;
        if (!packed && !(last instanceof DoStmt)) return Optional.empty();
        int reads = reader.getStatements().size() - (packed ? 4 : 3);
        int writes = writer.getStatements().size() - 2;
        if (reads < 0 || writes < 0) return Optional.empty();
        var read = (packed ? PACKED_READ : CONTINUED_READ).match(suffix(reader, reads));
        if (read.isEmpty()) return Optional.empty();
        var pair = (packed ? PACKED_WRITE : CONTINUED_WRITE)
                .require(suffix(writer, writes), read.get(), "Sequence writer changed");
        List<String> columns = packed
                ? List.of(field(pair, "positions", "low"), field(pair, "states", "high"))
                : List.of(field(pair, "items", "list"));
        if (!fields.containsAll(columns) || new HashSet<>(columns).size() != columns.size())
            throw new Unsupported("Invalid sequence columns");
        String shape = packed ? "counted<VAR_LONG:12>" : "continued<BYTE:7," + pair.expression("codec") + ">";
        return Optional.of(new Summary(reads, writes, new Port(0, shape), columns));
    }

    private static String field(AstPattern.Bindings pair, String local, String accessor) {
        var field = pair.name(accessor);
        if (!pair.name(local).equals(ImperativeContext.local(field)))
            throw new Unsupported("Mismatched sequence field: " + field);
        return field;
    }

    private static BlockStmt suffix(BlockStmt block, int start) {
        return JavaAst.block(
                block.getStatements().subList(start, block.getStatements().size()));
    }
}
