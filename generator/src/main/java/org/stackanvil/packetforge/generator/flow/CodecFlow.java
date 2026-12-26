package org.stackanvil.packetforge.generator.flow;

import java.util.List;

/** A pair of ordered serialization programs.
 * This representation has no dependency on a source parser, game classes or a Java emitter. */
public record CodecFlow(List<Step> reader, List<Step> writer) {
    public CodecFlow {
        reader = List.copyOf(reader);
        writer = List.copyOf(writer);
    }

    /** One source operation can have several ordered effects, or none for an uninitialized local.
     * Keep the target language fragment together with the effects it implements. */
    public record Instruction<T>(List<Step> effects, List<T> output) {
        public Instruction {
            effects = List.copyOf(effects);
            output = List.copyOf(output);
        }
    }

    /** Verification and emission consume the same ordered instructions. */
    public record Program<T>(List<Instruction<T>> reader, List<Instruction<T>> writer) {
        public Program {
            reader = List.copyOf(reader);
            writer = List.copyOf(writer);
        }

        public CodecFlow effects() {
            return new CodecFlow(effects(reader), effects(writer));
        }

        private List<Step> effects(List<Instruction<T>> body) {
            return body.stream().flatMap(i -> i.effects().stream()).toList();
        }
    }

    public record Port(String shape) {}

    public sealed interface Step permits Read, Write, Assign, Dispatch, Branch, Repeat, Construct {}

    public record Read(Variable target, Port port) implements Step {}

    public record Write(Port port, Value value) implements Step {}

    public record Assign(Variable target, Value value) implements Step {}

    public record Branch(Value condition, List<Step> yes, List<Step> no) implements Step {
        public Branch {
            yes = List.copyOf(yes);
            no = List.copyOf(no);
        }
    }

    public record Dispatch(Variable selector, List<Arm> arms, List<Step> fallback) implements Step {
        public Dispatch {
            arms = List.copyOf(arms);
            fallback = List.copyOf(fallback);
        }
    }

    public record Arm(int tag, List<Step> body) {
        public Arm {
            body = List.copyOf(body);
        }
    }

    public record Construct(List<String> fields, List<Value> arguments) implements Step {
        public Construct {
            fields = List.copyOf(fields);
            arguments = List.copyOf(arguments);
            if (fields.size() != arguments.size()) throw new IllegalArgumentException("Invalid constructor arity");
        }
    }

    public record Repeat(String index, int count, List<Step> body) implements Step {
        public Repeat {
            body = List.copyOf(body);
        }
    }

    public sealed interface Value permits Variable, Constant, Binary, Not, Cast, Clamp, Product, Member {}

    /** Named components retain the independent origin of each part of an aggregate. */
    public record Product(List<String> names, List<Value> parts) implements Value {
        public Product {
            names = List.copyOf(names);
            parts = List.copyOf(parts);
            if (names.size() != parts.size()) throw new IllegalArgumentException("Invalid product arity");
        }
    }

    public record Member(Value owner, String name) implements Value {}

    public record Variable(String name, boolean field) implements Value {}

    public record Constant(Object value) implements Value {}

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

    public record Binary(Operator operator, Value left, Value right) implements Value {}

    public record Not(Value value) implements Value {}

    public record Cast(String type, Value value) implements Value {}

    public record Clamp(Value value, Number min, Number max) implements Value {}
}
