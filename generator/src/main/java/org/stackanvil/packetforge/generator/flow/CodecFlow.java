package org.stackanvil.packetforge.generator.flow;

import java.util.*;

/** One ordered wire layout per feasible combination of flags and discriminators.
 * A site identifies a source operation. Multiple paths can share the same site. */
public record CodecFlow(List<Path> paths) {
    public CodecFlow {
        paths = List.copyOf(paths);
    }

    public record Port(String shape, List<Integer> sites) {
        public Port {
            sites = List.copyOf(sites);
        }

        public Port(String shape, int site) {
            this(shape, List.of(site));
        }

        public Port(String shape) {
            this(shape, List.of());
        }
    }

    public record Input(int position, Port port) {
        String shape() {
            return port.shape();
        }
    }

    public sealed interface Decision permits Bit, Tag {
        Input input();
    }

    public record Bit(Input input, int mask) implements Decision {}

    public record Tag(Input input, Object value) implements Decision {}

    public record Field(Port reader, Port writer) {}

    public record Path(Map<Decision, Boolean> when, List<Field> sequence) {
        public Path {
            when = Map.copyOf(when);
            sequence = List.copyOf(sequence);
        }
    }

    public enum Operator {
        MUL,
        XOR,
        SHR,
        ADD,
        SUB,
        SHL,
        USHR,
        AND,
        OR,
        EQ,
        NE,
        GT,
        LT,
        LOGICAL_AND,
        LOGICAL_OR;

        /** Both constant folding and symbolic execution use Java signed int semantics. */
        public Object evaluate(int left, int right) {
            return switch (this) {
                case ADD -> left + right;
                case SUB -> left - right;
                case MUL -> left * right;
                case SHL -> left << right;
                case SHR -> left >> right;
                case USHR -> left >>> right;
                case AND -> left & right;
                case OR -> left | right;
                case XOR -> left ^ right;
                case EQ -> left == right;
                case NE -> left != right;
                case GT -> left > right;
                case LT -> left < right;
                case LOGICAL_AND, LOGICAL_OR -> throw new IllegalArgumentException("Expected boolean operands");
            };
        }
    }
}
