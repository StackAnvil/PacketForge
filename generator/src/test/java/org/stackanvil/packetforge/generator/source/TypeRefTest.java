package org.stackanvil.packetforge.generator.source;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TypeRefTest {
    @Test
    void erasesArgumentsFromEveryOwnerAndPreservesArrayDimensions() {
        var type = new TypeRef("a.Outer<String>.Inner<java.util.List<Integer>>[][]");
        assertEquals("a.Outer.Inner[][]", type.erasure());
        assertEquals("Integer", new TypeRef("int").boxed());
        assertEquals("int[]", new TypeRef("int[]").boxed());
    }

    @Test
    void capturesDoNotShareMutableTypes() {
        var type = new TypeRef("List<Foo>");
        type.arguments().getFirst().asClassOrInterfaceType().setName("Other");
        assertEquals("Foo", type.arguments().getFirst().asString());
    }
}
