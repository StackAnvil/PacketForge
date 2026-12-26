package org.stackanvil.packetforge.generator.emit;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.ParseProblemException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.source.JavaAst;

class ModelJavaEmitterTest {
    @Test
    void invalidModelFragmentsIdentifyTheClassBeforeWritingSource() {
        var broken = new Schema.Wire("invalid(", JavaAst.qualified("WireCodecs.INT"), "fixture");
        var model = new Schema.Model(
                "fixture.Broken",
                "org.stackanvil.packetforge.protocol.type.fixture.Broken",
                List.of(new Schema.Field("value", "String", broken, broken)),
                List.of(),
                false);

        var failure = assertThrows(IOException.class, () -> new ModelJavaEmitter().emit(model));
        assertEquals("Cannot emit generated Java " + model.generatedName(), failure.getMessage());
        assertInstanceOf(ParseProblemException.class, failure.getCause());
    }
}
