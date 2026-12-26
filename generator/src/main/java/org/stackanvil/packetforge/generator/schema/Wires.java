package org.stackanvil.packetforge.generator.schema;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.JavaAst;

/** Builds the shared scalar, container and model wire representations. */
public final class Wires {
    private Wires() {}

    public static Wire either(Wire left, Wire right) {
        return new Wire(
                "org.stackanvil.packetforge.commons.Either<" + left.javaType().boxed() + ", "
                        + right.javaType().boxed() + ">",
                CodecAst.factory("either", left.codec(), right.codec()),
                new WireShape.Container("either", List.of(left.kind(), right.kind())));
    }

    public static final Wire UNIT =
            new Wire("org.stackanvil.packetforge.commons.Unit", JavaAst.qualified("WireCodecs.UNIT"), "UNIT");
    public static final Wire VECTOR =
            new Wire("org.stackanvil.packetforge.commons.Vector3", JavaAst.qualified("VectorCodecs.DOUBLE"), "VECTOR3");

    public static Wire string(String max) {
        return new Wire("String", CodecAst.factory("string", CodecAst.number(max)), "UTF8");
    }

    public static Wire container(String kind, Wire inner, String max) {
        String type = switch (kind) {
            case "optional" -> "java.util.Optional<" + inner.javaType().boxed() + ">";
            case "list" -> "java.util.List<" + inner.javaType().boxed() + ">";
            case "set" -> "java.util.Set<" + inner.javaType().boxed() + ">";
            case "nullable" -> inner.javaType().boxed();
            default -> throw new Unsupported("Unknown container: " + kind);
        };
        var codec = inner.codec() == null ? null : CodecAst.container(kind, inner.codec(), max);
        return new Wire(type, codec, new WireShape.Container(kind, List.of(inner.kind())));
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
