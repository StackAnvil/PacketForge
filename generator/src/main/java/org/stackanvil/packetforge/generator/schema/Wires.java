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
                "org.stackanvil.packetforge.commons.Either<" + boxed(left.type()) + ", " + boxed(right.type()) + ">",
                CodecAst.factory("either", left.codec(), right.codec()),
                new WireShape.Container("either", List.of(left.kind(), right.kind())));
    }

    public static final Wire VECTOR =
            new Wire("org.stackanvil.packetforge.commons.Vector3", JavaAst.qualified("VectorCodecs.DOUBLE"), "VECTOR3");

    public static Wire string(String max) {
        return new Wire("String", CodecAst.factory("string", CodecAst.number(max)), "UTF8");
    }

    public static Wire container(String kind, Wire inner, String max) {
        String type = switch (kind) {
            case "optional" -> "java.util.Optional<" + boxed(inner.type()) + ">";
            case "list" -> "java.util.List<" + boxed(inner.type()) + ">";
            case "set" -> "java.util.Set<" + boxed(inner.type()) + ">";
            case "nullable" -> boxed(inner.type());
            default -> throw new Unsupported("Unknown container: " + kind);
        };
        var codec = CodecAst.container(kind, inner.codec(), max);
        return new Wire(type, codec, new WireShape.Container(kind, List.of(inner.kind())));
    }

    public static String boxed(String type) {
        return switch (type) {
            case "boolean" -> "Boolean";
            case "byte" -> "Byte";
            case "short" -> "Short";
            case "int" -> "Integer";
            case "long" -> "Long";
            case "float" -> "Float";
            case "double" -> "Double";
            default -> type;
        };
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
