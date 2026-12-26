package org.stackanvil.packetforge.generator.schema;

import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.JavaAst;

/** Builds the shared scalar, container and model wire representations. */
public final class Wires {
    private Wires() {}

    public static final Wire UNIT =
            new Wire("org.stackanvil.packetforge.commons.Unit", JavaAst.qualified("WireCodecs.UNIT"), "UNIT");
    public static final Wire VECTOR =
            new Wire("org.stackanvil.packetforge.commons.Vector3", JavaAst.qualified("VectorCodecs.DOUBLE"), "VECTOR3");

    public static Wire string(String max) {
        return new Wire("String", CodecAst.factory("string", CodecAst.number(max)), "UTF8");
    }

    public static Wire ordinal(Model model) {
        return new Wire(
                model.generatedName(),
                JavaAst.staticCall("WireCodecs", "enumOrdinal", CodecAst.values(model.generatedName())),
                new WireShape.Reference(WireShape.Kind.ENUM, model.originalName()));
    }

    public static Wire modelWire(Model model) {
        return new Wire(
                model.generatedName(),
                CodecAst.model(model.generatedName()),
                new WireShape.Reference(WireShape.Kind.MODEL, model.originalName()));
    }
}
