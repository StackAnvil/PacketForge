package org.stackanvil.packetforge.generator.schema;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class WireShapeTest {
    @Test
    void tracksNestedReferencesWithoutChangingTheReport() {
        String text = "map<enum:example.Key,either<REGISTRY:Registries.DATA_COMPONENT_TYPE,list<model:example.Item>>>";
        var shape = WireShape.parse(text);
        assertEquals(text, shape.text());
        assertTrue(ComponentReferences.uses(shape));
        assertEquals("example.Key", shape.children().getFirst().reference(WireShape.Kind.ENUM));
        assertFalse(ComponentReferences.uses(WireShape.parse("list<model:DATA_COMPONENT_TYPE>")));
        assertFalse(ComponentReferences.uses(WireShape.parse("REGISTRY:Registries.DATA_COMPONENT_TYPE_EXTRA")));
    }
}
