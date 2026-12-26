package org.stackanvil.packetforge.generator.emit;

import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.ComponentReferences;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.JavaTypeNames;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;
import org.stackanvil.packetforge.generator.source.TypeRef;

/** Lowers recovered wire schemas to the public API after source dependency validation. */
final class PayloadApi {
    record PayloadType(String javaType, Map<String, String> cases, String fallbackType) {
        PayloadType {
            cases = Collections.unmodifiableMap(new LinkedHashMap<>(cases));
        }
    }

    private static final String COMMONS = "org.stackanvil.packetforge.commons.";
    private static final String PACKAGE = "org.stackanvil.packetforge.protocol.payload.";
    private final Map<String, Dispatch> tables = new LinkedHashMap<>();
    private final Map<String, PayloadType> types = new LinkedHashMap<>();

    private final ComponentReferences components;

    PayloadApi(List<Dispatch> dispatches) {
        components = new ComponentReferences(dispatches);
        var unique = new HashSet<String>();
        for (var table : dispatches) {
            tables.put(table.name(), table);
            var names = new LinkedHashMap<String, String>();
            if (table.registry().equals("DATA_COMPONENT_TYPE")) {
                types.put(table.name(), new PayloadType(COMMONS + "DataComponent<?>", Map.of(), ""));
                continue;
            }
            String name = unionName(table);
            if (!unique.add(name)) throw new Unsupported("Payload names collide: " + name);
            var cases = new HashSet<String>();
            for (var branch : table.cases()) {
                String local = javaName((branch.key().startsWith("left:")
                                ? "left_"
                                : branch.key().startsWith("right:") ? "right_" : "")
                        + (table.key().kind().is(WireShape.Kind.ENUM) ? branch.key() : branch.name())
                                .replaceFirst("^minecraft:", ""));
                if (local.equals(table.key().javaType().boxed())) local += "Value";
                if (!cases.add(local) || table.fallback() != null && local.equals("Unknown"))
                    throw new Unsupported("Payload case names collide: " + name + "." + local);
                names.put(branch.key(), name + "." + local);
            }
            types.put(table.name(), new PayloadType(name, names, table.fallback() == null ? "" : name + ".Unknown"));
        }
    }

    Map<String, PayloadType> types() {
        return Collections.unmodifiableMap(types);
    }

    String type(String table) {
        var definition = types.get(table);
        if (definition == null) throw new Unsupported("Unresolved public payload: " + table);
        return definition.javaType();
    }

    String caseType(String table, String key) {
        return types.get(table).cases().get(key);
    }

    List<Dispatch> dispatches(JavaTypeNames names) {
        return tables.values().stream()
                .map(table -> table.mapCases(
                        w -> bind(w, false).rename(names),
                        table.key().rename(names),
                        new Wire(
                                type(table.name()),
                                table.registry().equals("DATA_COMPONENT_TYPE")
                                        ? JavaAst.staticCall(
                                                "ComponentCodecs",
                                                "component",
                                                JavaAst.staticCall("DataComponentTypes", "values"))
                                        : CodecAst.model(type(table.name())),
                                table.implementation().kind()),
                        table.fallback() == null
                                ? null
                                : payload(table.fallback()).rename(names)))
                .toList();
    }

    Wire bind(Wire wire, boolean imperative) {
        return components.bind(payload(wire), imperative);
    }

    private Wire payload(Wire wire) {
        var dispatches = wire.kind()
                .references(WireShape.Kind.DISPATCH)
                .map(WireShape.Reference::name)
                .toList();
        if (dispatches.isEmpty()) return wire;
        var javaType = wire.javaType().ast();
        var candidates = javaType.findAll(ClassOrInterfaceType.class).stream()
                .filter(t -> Set.of(COMMONS + "Variant", COMMONS + "MetadataEntry", COMMONS + "ActionEntry")
                        .contains(t.getNameWithScope()))
                .toList();
        if (candidates.size() != dispatches.size())
            throw new Unsupported("Cannot bind payload types to wire shape: " + wire);
        for (int i = 0; i < candidates.size(); i++) {
            var candidate = candidates.get(i);
            String table = dispatches.get(i), payload = type(table);
            String replacement = switch (candidate.getNameAsString()) {
                case "Variant" -> payload;
                case "MetadataEntry" -> COMMONS + "MetadataEntry<" + payload + ">";
                case "ActionEntry" ->
                    COMMONS + "ActionEntry<" + tables.get(table).key().type() + ", " + payload + ">";
                default -> throw new AssertionError(candidate);
            };
            var changed = new TypeRef(replacement).ast();
            if (candidate == javaType) javaType = changed;
            else candidate.replace(changed);
        }
        return new Wire(javaType.toString(), wire.codec(), wire.kind(), wire.projection());
    }

    private static String unionName(Dispatch table) {
        var segments = Arrays.asList(table.sourceOwner().split("\\."));
        int start = 0;
        while (start < segments.size()
                && !Character.isUpperCase(segments.get(start).charAt(0))) start++;
        String owner = String.join(
                "",
                segments.subList(start, segments.size()).stream()
                        .map(segment -> segment.replaceFirst("Packet$", ""))
                        .toList());
        String variant = table.sourceCodecField().replaceFirst("_?STREAM_CODEC$", "");
        return PACKAGE
                + owner
                + (variant.isEmpty() ? "" : javaName(variant))
                + (owner.endsWith("Payload") ? "" : "Payload");
    }

    private static String javaName(String source) {
        StringBuilder result = new StringBuilder();
        for (String word : source.split("[^a-zA-Z0-9]+")) {
            if (word.isEmpty()) continue;
            if (word.equals(word.toUpperCase(Locale.ROOT))) word = word.toLowerCase(Locale.ROOT);
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        if (result.isEmpty()) throw new Unsupported("Empty payload name: " + source);
        if (!Character.isJavaIdentifierStart(result.charAt(0))) result.insert(0, "Case");
        return result.toString();
    }
}
