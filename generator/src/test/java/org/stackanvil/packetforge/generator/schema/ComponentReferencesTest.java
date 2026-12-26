package org.stackanvil.packetforge.generator.schema;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

class ComponentReferencesTest {
    private static final Wire INT = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "VAR_INT");
    private static final String REFERENCE = "REGISTRY:Registries.DATA_COMPONENT_TYPE";
    private static final Dispatch TYPES = new Dispatch(
            "dispatch_1", INT, List.of(), "fixture.Types", "fixture", INT, "DATA_COMPONENT_TYPE", "STREAM_CODEC", null);

    @Test
    void bindsNestedReferencesWithoutChangingOtherIntegersOrLimits() {
        var wire = new Wire(
                "java.util.Map<Integer, java.util.Set<Integer>>",
                StaticJavaParser.parseExpression(
                        "WireCodecs.map(WireCodecs.VAR_INT, WireCodecs.set(WireCodecs.VAR_INT, 256), 128)"),
                "map<VAR_INT,set<" + REFERENCE + ">>",
                "projection");
        var field = new ComponentReferences(List.of(TYPES)).bind(wire, false);
        assertEquals(
                "java.util.Map<Integer, java.util.Set<org.stackanvil.packetforge.commons.DataComponentType<?>>>",
                field.type());
        assertEquals("map<VAR_INT,set<" + REFERENCE + ">>", field.shape());
        assertEquals("projection", field.projection());
        assertEquals(
                "WireCodecs.map(WireCodecs.VAR_INT, WireCodecs.set(ComponentCodecs.type(org.stackanvil.packetforge.protocol.GeneratedWireCodecs.dispatch_1_types()), 256), 128)",
                field.codec().toString());
    }

    @Test
    void rejectsMissingRegistriesAndLayoutsThatCannotBeLoweredSafely() {
        var wire = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), REFERENCE);
        assertThrows(Unsupported.class, () -> new ComponentReferences(List.of()).bind(wire, false));
        var refs = new ComponentReferences(List.of(TYPES));
        var wrong = new Wire(
                "java.util.Set<Integer>",
                StaticJavaParser.parseExpression("WireCodecs.list(WireCodecs.VAR_INT, 256)"),
                "set<" + REFERENCE + ">");
        assertThrows(Unsupported.class, () -> refs.bind(wrong, false));
        assertThrows(Unsupported.class, () -> refs.bind(wire, true));
    }
}
