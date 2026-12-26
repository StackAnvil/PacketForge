package org.stackanvil.packetforge.commons;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CommandTreeCodecsTest {
    record ArgumentValue(int value) implements TypedPayload<Integer> {
        public Integer type() {
            return 123;
        }
    }

    private PacketCodec<CommandNode<ArgumentValue, Integer>> codec(int id) {
        var arguments = WireCodecs.dispatch(
                WireCodecs.VAR_INT,
                Map.of(id, WireCodecs.mapped(WireCodecs.INT, ArgumentValue::new, ArgumentValue::value)));
        return CommandTreeCodecs.node(arguments, WireCodecs.VAR_INT);
    }

    @Test
    void nodesRetainFlagsReferencesAndTypedPayloads() {
        var codec = codec(123);
        for (var node : List.of(
                new CommandNode<ArgumentValue, Integer>(0, new int[] {1, 2}, 0, null),
                new CommandNode<ArgumentValue, Integer>(
                        13, new int[0], 123, new CommandNode.Literal<ArgumentValue, Integer>("café")),
                new CommandNode<ArgumentValue, Integer>(
                        50,
                        new int[] {0},
                        0,
                        new CommandNode.Argument<ArgumentValue, Integer>(
                                "argument", new ArgumentValue(Integer.MIN_VALUE), 4)))) {
            var buffer = Unpooled.buffer();
            try {
                codec.encode(buffer, node);
                var decoded = codec.decode(buffer);
                assertEquals(node.flags(), decoded.flags());
                assertArrayEquals(node.children(), decoded.children());
                assertEquals(node.redirect(), decoded.redirect());
                assertEquals(node.stub(), decoded.stub());
                assertFalse(buffer.isReadable());
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void rejectsAnArgumentDecodedByTheWrongSchema() {
        var codec = codec(1);
        var input = Unpooled.wrappedBuffer(new byte[] {2, 0, 1, 'x', 1, 0, 0, 0, 0});
        try {
            assertThrows(IllegalArgumentException.class, () -> codec.decode(input));
        } finally {
            input.release();
        }
    }

    @Test
    void unknownArgumentIdsFailBeforeReadingSuggestions() {
        var input = Unpooled.wrappedBuffer(new byte[] {18, 0, 1, 'x', 9, 99});
        try {
            var codec = codec(123);
            assertThrows(IllegalArgumentException.class, () -> codec.decode(input));
            assertEquals(99, input.readUnsignedByte());
        } finally {
            input.release();
        }
    }

    @Test
    void validatesChildAndRedirectGraphsSeparatelyAndIgnoresReferencesOutsideTheNodeSet() {
        CommandTreeCodecs.validate(List.of(
                new CommandNode<ArgumentValue, Integer>(0, new int[] {1, 1}, 0, null),
                new CommandNode<ArgumentValue, Integer>(8, new int[] {-1, 9}, 0, null)));
        assertThrows(
                IllegalStateException.class,
                () -> CommandTreeCodecs.validate(
                        List.of(new CommandNode<ArgumentValue, Integer>(0, new int[] {0}, 0, null))));
        assertThrows(
                IllegalStateException.class,
                () -> CommandTreeCodecs.validate(
                        List.of(new CommandNode<ArgumentValue, Integer>(8, new int[0], 0, null))));
        assertThrows(
                IllegalStateException.class,
                () -> CommandTreeCodecs.validate(List.of(
                        new CommandNode<ArgumentValue, Integer>(0, new int[] {1}, 0, null),
                        new CommandNode<ArgumentValue, Integer>(0, new int[] {0}, 0, null))));
        CommandTreeCodecs.validate(List.of());
    }
}
