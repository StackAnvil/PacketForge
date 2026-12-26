package org.stackanvil.packetforge.generator.schema;

import com.github.javaparser.ast.expr.Expression;
import java.util.*;
import java.util.stream.Collectors;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Structural wire identity. The text form stays compatible with protocol reports. */
public sealed interface WireShape {
    enum Kind {
        SCALAR,
        MODEL,
        ENUM,
        ENUM_STRING,
        ENUM_SWITCH,
        DISPATCH,
        REGISTRY,
        LIST,
        SET,
        MAP,
        OPTIONAL,
        NULLABLE,
        EITHER,
        METADATA,
        PAIR,
        HOLDER,
        OTHER
    }

    Kind kind();

    String text();

    default List<WireShape> children() {
        return List.of();
    }

    default boolean is(Kind expected) {
        return kind() == expected;
    }

    default String reference(Kind expected) {
        if (this instanceof Reference ref && ref.kind() == expected) return ref.name();
        throw new IllegalStateException("Expected " + expected + " reference, got " + text());
    }

    default String registryName() {
        String name = reference(Kind.REGISTRY);
        return name.substring(name.lastIndexOf('.') + 1);
    }

    default java.util.stream.Stream<Reference> references(Kind target) {
        if (this instanceof Reference ref && ref.kind() == target) return java.util.stream.Stream.of(ref);
        return children().stream().flatMap(c -> c.references(target));
    }

    default boolean registryUnion() {
        return kind() == Kind.EITHER
                && children().size() == 2
                && children().stream().allMatch(c -> c.is(Kind.REGISTRY));
    }

    record Scalar(String text) implements WireShape {
        public Kind kind() {
            return Kind.SCALAR;
        }
    }

    record Reference(Kind kind, String name) implements WireShape {
        public String text() {
            return switch (kind) {
                        case MODEL -> "model:";
                        case ENUM -> "enum:";
                        case ENUM_STRING -> "enumString:";
                        case ENUM_SWITCH -> "enumSwitch:";
                        case REGISTRY -> "REGISTRY:";
                        case DISPATCH -> "dispatch:";
                        default -> throw new IllegalArgumentException("Invalid reference " + kind);
                    }
                    + name;
        }
    }

    record Container(String wrapper, List<WireShape> children) implements WireShape {
        public Container {
            children = List.copyOf(children);
        }

        public Kind kind() {
            return switch (wrapper) {
                case "list" -> Kind.LIST;
                case "set" -> Kind.SET;
                case "optional" -> Kind.OPTIONAL;
                case "map" -> Kind.MAP;
                case "nullable" -> Kind.NULLABLE;
                case "either" -> Kind.EITHER;
                case "metadata" -> Kind.METADATA;
                case "program-pair" -> Kind.PAIR;
                default -> wrapper.startsWith("holder(") && wrapper.endsWith(")") ? Kind.HOLDER : Kind.OTHER;
            };
        }

        public String text() {
            return children.stream().map(WireShape::text).collect(Collectors.joining(",", wrapper + "<", ">"));
        }
    }

    /** Build the public type and codec from the same ordered operands. A limit affects
     * the codec only, so report identities stay stable across different bounds. */
    static Wire container(String wrapper, String max, Wire... operands) {
        var shape =
                new Container(wrapper, Arrays.stream(operands).map(Wire::kind).toList());
        var kind = shape.kind();
        int arity = kind == Kind.EITHER || kind == Kind.MAP || kind == Kind.PAIR ? 2 : 1;
        if (operands.length != arity) throw new Unsupported("Wrong operand count for " + wrapper);
        var types = Arrays.stream(operands).map(w -> w.javaType().boxed()).collect(Collectors.joining(", "));
        String type = switch (kind) {
            case OPTIONAL -> "java.util.Optional";
            case LIST -> "java.util.List";
            case MAP -> "java.util.Map";
            case SET -> "java.util.Set";
            case NULLABLE -> null;
            case EITHER -> "org.stackanvil.packetforge.commons.Either";
            case HOLDER -> "org.stackanvil.packetforge.commons.RegistryValue";
            case PAIR -> "org.stackanvil.packetforge.commons.Pair";
            default -> throw new Unsupported("Unknown container: " + wrapper);
        };
        type = type == null ? types : type + "<" + types + ">";
        if (kind == Kind.PAIR) return new Wire(type, null, shape);
        var args = new ArrayList<Expression>();
        for (var operand : operands) {
            if (operand.codec() == null) return new Wire(type, null, shape);
            args.add(operand.codec());
        }
        if (kind == Kind.LIST || kind == Kind.SET || kind == Kind.MAP) args.add(CodecAst.number(max));
        return new Wire(
                type,
                CodecAst.factory(kind == Kind.HOLDER ? "registryValue" : wrapper, args.toArray(Expression[]::new)),
                shape);
    }

    static WireShape parse(String text) {
        int open = text.indexOf('<');
        if (open > 0 && text.endsWith(">")) {
            var children = new ArrayList<WireShape>();
            int depth = 0, start = open + 1;
            for (int i = start; i < text.length() - 1; i++) {
                switch (text.charAt(i)) {
                    case '<' -> depth++;
                    case '>' -> depth--;
                    case ',' -> {
                        if (depth == 0) {
                            children.add(parse(text.substring(start, i)));
                            start = i + 1;
                        }
                    }
                }
            }
            children.add(parse(text.substring(start, text.length() - 1)));
            return new Container(text.substring(0, open), children);
        }
        int colon = text.indexOf(':');
        if (colon < 0) return new Scalar(text);
        var kind = switch (text.substring(0, colon)) {
            case "model" -> Kind.MODEL;
            case "enum" -> Kind.ENUM;
            case "enumString" -> Kind.ENUM_STRING;
            case "enumSwitch" -> Kind.ENUM_SWITCH;
            case "REGISTRY" -> Kind.REGISTRY;
            case "dispatch" -> Kind.DISPATCH;
            default -> Kind.SCALAR;
        };
        return kind == Kind.SCALAR ? new Scalar(text) : new Reference(kind, text.substring(colon + 1));
    }
}
