package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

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

    private static final AstPattern COUNTED = AstPattern.statement("for(int $i=0;$i<$$limit;$i++) $$body: {}");
    private static final AstPattern PREFIX = AstPattern.statement("for(int $i=0;$i<$$limit;++$i) $$body: {}");

    /** The induction variable and bound must stay unchanged throughout a counted transfer. */
    static Optional<AstPattern.Bindings> counted(ForStmt loop) {
        return AstPattern.first(loop, AstPattern.bindings(), COUNTED, PREFIX).filter(match -> {
            var controls = List.of(new NameExpr(match.name("i")), match.expression("limit"));
            var body = loop.getBody();
            return body.findAll(AssignExpr.class).stream().noneMatch(a -> controls.contains(a.getTarget()))
                    && body.findAll(UnaryExpr.class).stream()
                            .noneMatch(
                                    u -> MUTATIONS.contains(u.getOperator()) && controls.contains(u.getExpression()));
        });
    }

    private static final Set<UnaryExpr.Operator> MUTATIONS = EnumSet.of(
            UnaryExpr.Operator.PREFIX_INCREMENT,
            UnaryExpr.Operator.POSTFIX_INCREMENT,
            UnaryExpr.Operator.PREFIX_DECREMENT,
            UnaryExpr.Operator.POSTFIX_DECREMENT);

    record Summary(int readerPrefix, int writerPrefix, String shape) {
        Port port(BlockStmt body, int prefix) {
            List<Integer> sites = new ArrayList<>();
            for (var statement :
                    body.getStatements().subList(prefix, body.getStatements().size()))
                statement.walk(
                        MethodCallExpr.class,
                        call -> JavaFlowEmitter.Transfer.of(call)
                                .ifPresent(op -> sites.addAll(op.port().sites())));
            return new Port(shape, sites);
        }
    }

    static Optional<Summary> match(BlockStmt reader, BlockStmt writer, List<String> fields) {
        if (reader.isEmpty()) return Optional.empty();
        var last = reader.getStatements().getLast().orElseThrow();
        boolean packed = last instanceof ForStmt;
        if (!packed
                && !(last instanceof DoStmt)
                && reader.findFirst(ArrayCreationExpr.class).isEmpty()) return Optional.empty();
        reader = JavaFlowEmitter.preview(reader);
        writer = JavaFlowEmitter.preview(writer);
        var fixed = FIXED_READ.match(reader);
        if (fixed.isPresent()) {
            var pair = FIXED_WRITE.require(writer, fixed.get(), "Fixed bytes writer changed");
            var size = pair.expression("size", IntegerLiteralExpr.class)
                    .orElseThrow(() -> new Unsupported("Expected fixed byte length"));
            if (!fields.equals(List.of(pair.name("field"))))
                throw new Unsupported("Fixed byte length or projection changed");
            return Optional.of(new Summary(0, 0, "bytes[" + size.asNumber() + "]"));
        }
        if (!packed && !(last instanceof DoStmt)) return Optional.empty();
        var read = (packed ? PACKED_READ : CONTINUED_READ).suffix(reader, AstPattern.bindings());
        if (read.isEmpty()) return Optional.empty();
        var write = (packed ? PACKED_WRITE : CONTINUED_WRITE)
                .suffix(writer, read.get().bindings())
                .orElseThrow(() -> new Unsupported("Sequence writer changed"));
        var pair = write.bindings();
        List<String> columns = packed
                ? List.of(field(pair, "positions", "low"), field(pair, "states", "high"))
                : List.of(field(pair, "items", "list"));
        if (!fields.containsAll(columns) || new HashSet<>(columns).size() != columns.size())
            throw new Unsupported("Invalid sequence columns");
        String shape = packed ? "counted<VAR_LONG:12>" : "continued<BYTE:7," + pair.expression("codec") + ">";
        return Optional.of(new Summary(read.get().start(), write.start(), shape));
    }

    private static String field(AstPattern.Bindings pair, String local, String accessor) {
        var field = pair.name(accessor);
        if (!pair.name(local).equals(ImperativeContext.local(field)))
            throw new Unsupported("Mismatched sequence field: " + field);
        return field;
    }
}
