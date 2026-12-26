package org.stackanvil.packetforge.generator.emit;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class ComponentTypesEmitterTest {
    @Test
    void rejectsNamesThatWouldProduceAmbiguousJavaConstants() {
        var wire = new Schema.Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "VAR_INT");
        var table = new Schema.Dispatch(
                "components",
                wire,
                List.of(
                        new Schema.DispatchCase("0", wire, "example:some-name"),
                        new Schema.DispatchCase("1", wire, "example:some_name")),
                "fixture",
                "fixture",
                wire,
                "DATA_COMPONENT_TYPE",
                "STREAM_CODEC",
                null);
        var failure = assertThrows(SourceIndex.Unsupported.class, () -> new ComponentTypesEmitter().emit(table));
        assertEquals("Component names collide in Java: example:some_name", failure.getMessage());
    }
}
