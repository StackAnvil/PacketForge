package org.stackanvil.packetforge.generator;

import java.util.List;

/** A pair of ordered serialization programs. Port IDs refer to the adapter's codec table.
 * This representation has no dependency on a source parser, game classes or a Java emitter. */
record CodecFlow(List<Step> reader, List<Step> writer) {
    CodecFlow {
        reader = List.copyOf(reader);
        writer = List.copyOf(writer);
    }

    record Port(int id, String shape) {}

    sealed interface Step permits Region, Read, Write, Assign, SetBits, Dispatch, Branch, Repeat, Construct {}
    /** Effects of a source fragment whose exact Java syntax is retained by the backend. */
    record Region(int binding, List<Step> effects) implements Step {
        Region {
            effects = List.copyOf(effects);
        }
    }

    // A nonempty declaration type introduces a local. Other targets already exist.
    record Target(Variable variable, String declaration) {}

    record Read(Target target, Port port) implements Step {}

    record Write(Port port, Value value) implements Step {}

    record Assign(Target target, Value value) implements Step {}

    record Branch(Value condition, List<Step> yes, List<Step> no) implements Step {
        Branch {
            yes = List.copyOf(yes);
            no = List.copyOf(no);
        }
    }

    record SetBits(Variable variable, int mask) implements Step {}

    record Dispatch(Variable selector, List<Arm> arms, List<Step> fallback) implements Step {
        Dispatch {
            arms = List.copyOf(arms);
            fallback = List.copyOf(fallback);
        }
    }

    record Arm(int tag, List<Step> body) {
        Arm {
            body = List.copyOf(body);
        }
    }

    record Construct(List<String> fields, List<Value> arguments) implements Step {
        Construct {
            fields = List.copyOf(fields);
            arguments = List.copyOf(arguments);
            if (fields.size() != arguments.size()) throw new IllegalArgumentException("Invalid constructor arity");
        }
    }

    record Repeat(String index, int count, List<Step> body) implements Step {
        Repeat {
            body = List.copyOf(body);
        }
    }

    sealed interface Value permits Variable, Constant, Binary, Not, Choice, Cast, Group, Product, Member {}

    /** Named components retain the independent origin of each part of an aggregate. */
    record Product(List<String> names, List<Value> parts) implements Value {
        Product {
            names = List.copyOf(names);
            parts = List.copyOf(parts);
            if (names.size() != parts.size()) throw new IllegalArgumentException("Invalid product arity");
        }
    }

    record Member(Value owner, String name) implements Value {}

    record Variable(String name, boolean field) implements Value {}

    record Constant(Object value) implements Value {}

    enum Operator {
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
        LOGICAL_OR
    }

    record Binary(Operator operator, Value left, Value right) implements Value {}

    record Not(Value value) implements Value {}

    record Choice(Value condition, Value yes, Value no) implements Value {}

    record Cast(String type, Value value) implements Value {}

    record Group(Value value) implements Value {}
}
