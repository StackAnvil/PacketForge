package org.stackanvil.packetforge.commons;

/** Flags, graph references, and the optional payload of a command-tree node. */
public record CommandNode<A extends TypedPayload<Integer>, S>(
        int flags, int[] children, int redirect, Stub<A, S> stub) {
    public sealed interface Stub<A extends TypedPayload<Integer>, S> permits Literal, Argument {}

    public record Literal<A extends TypedPayload<Integer>, S>(String name) implements Stub<A, S> {}

    public record Argument<A extends TypedPayload<Integer>, S>(String name, A argument, S suggestion)
            implements Stub<A, S> {}
}
