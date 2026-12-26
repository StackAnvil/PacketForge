package org.stackanvil.packetforge.generator.schema;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Replaces physical component registry IDs with the canonical typed keys in public value fields. */
public final class ComponentReferences {
    private final JavaParser parser =
            new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
    private final String table;

    public ComponentReferences(List<Dispatch> tables) {
        table = tables.stream()
                .filter(d -> d.registry().equals("DATA_COMPONENT_TYPE"))
                .map(Dispatch::name)
                .findFirst()
                .orElse("");
    }

    private static boolean component(WireShape shape) {
        return shape.is(WireShape.Kind.REGISTRY) && shape.registryName().equals("DATA_COMPONENT_TYPE");
    }

    static boolean uses(WireShape shape) {
        return component(shape) || shape.children().stream().anyMatch(ComponentReferences::uses);
    }

    public List<Model> models(List<Model> models) {
        return models.stream().map(this::model).toList();
    }

    private Model model(Model model) {
        var result = model.mapWires(this::wire);
        if (model.program() != null && !result.fields().equals(model.fields()))
            throw new Unsupported("Unknown imperative component reference layout: " + model.originalName());
        return result;
    }

    public List<Dispatch> dispatches(List<Dispatch> tables) {
        return tables.stream()
                .map(d -> d.mapCases(this::wire, d.key(), d.implementation(), d.fallback()))
                .toList();
    }

    private Wire wire(Wire wire) {
        if (!uses(wire.kind())) return wire;
        if (table.isEmpty())
            throw new Unsupported("Unresolved component registry for public reference: " + wire.shape());
        var value = lower(parser.parseType(wire.type()).getResult().orElseThrow(), wire.codec(), wire.kind());
        return new Wire(value.type().toString(), value.codec(), wire.kind(), wire.projection());
    }

    private record Value(Type type, Expression codec) {}

    private Value lower(Type type, Expression codec, WireShape shape) {
        if (!uses(shape)) return new Value(type, codec);
        if (component(shape)) {
            if (!Set.of("int", "Integer").contains(type.toString())
                    || !JavaAst.qualified("WireCodecs.VAR_INT").equals(codec))
                throw new Unsupported("Unknown component registry reference: " + shape);
            return new Value(
                    parser.parseType("org.stackanvil.packetforge.commons.DataComponentType<?>")
                            .getResult()
                            .orElseThrow(),
                    JavaAst.staticCall("ComponentCodecs", "type", CodecAst.tableMethod(table, "_types")));
        }

        if (!(shape instanceof WireShape.Container container)
                || !type.isClassOrInterfaceType()
                || !codec.isMethodCallExpr())
            throw new Unsupported("Unknown component reference container: " + shape.text());
        String kind = container.wrapper();
        if (!Set.of("map", "set", "list", "optional").contains(kind))
            throw new Unsupported("Unknown component reference wrapper: " + kind);
        var call = codec.asMethodCallExpr();
        if (!call.getNameAsString().equals(kind)
                || !call.getScope().map(Object::toString).orElse("").equals("WireCodecs"))
            throw new Unsupported("Component reference codec does not match its shape: " + shape);
        var shapes = container.children();
        var arguments = type.asClassOrInterfaceType().getTypeArguments().orElseThrow();
        if (arguments.size() != shapes.size() || call.getArguments().size() < shapes.size())
            throw new Unsupported("Component reference arity differs: " + shape);
        for (int i = 0; i < shapes.size(); i++) {
            var child = lower(arguments.get(i), call.getArgument(i), shapes.get(i));
            arguments.set(i, child.type());
            call.setArgument(i, child.codec());
        }
        return new Value(type, codec);
    }
}
