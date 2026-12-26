package org.stackanvil.packetforge.generator.schema;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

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

    @Test
    void derivesTypesAndCodecsInOperandOrder() {
        var key = new Schema.Wire("int", StaticJavaParser.parseExpression("WireCodecs.VAR_INT"), "VAR_INT");
        var text = Wires.string("9");
        var map = WireShape.container("map", "24", key, text);
        assertEquals("java.util.Map<Integer, String>", map.type());
        assertEquals("map<VAR_INT,UTF8>", map.shape());
        assertEquals(
                StaticJavaParser.parseExpression("WireCodecs.map(WireCodecs.VAR_INT,WireCodecs.string(9),24)"),
                map.codec());
        assertThrows(Unsupported.class, () -> WireShape.container("map", "24", key));
        var pair = WireShape.container("program-pair", null, key, text);
        var list = WireShape.container("list", "12", pair);
        assertNull(list.codec());
        assertEquals("list<program-pair<VAR_INT,UTF8>>", list.shape());
        assertEquals(WireShape.parse(list.shape()), list.kind());
    }
}
