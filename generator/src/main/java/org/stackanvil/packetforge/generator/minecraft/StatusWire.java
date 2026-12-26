package org.stackanvil.packetforge.generator.minecraft;

import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Validates the source status schemas before using the shared typed JSON implementation. */
public final class StatusWire {
    private static final String STATUS = "net.minecraft.network.protocol.status.ServerStatus";

    private record Property(String name, String codec, String optional, String fallback) {}

    private static final AstPattern FAVICON = AstPattern.expression("""
        Codec.STRING.comapFlatMap($string -> {
            if (!$string.startsWith("data:image/png;base64,")) {
                return DataResult.error(() -> "Unknown format");
            }
            try {
                String $base64 = $string.substring("data:image/png;base64,".length()).replaceAll("\\n", "");
                byte[] $bytes = Base64.getDecoder().decode($base64.getBytes(StandardCharsets.UTF_8));
                return DataResult.success(new $Icon($bytes));
            } catch (IllegalArgumentException $exception) {
                return DataResult.error(() -> "Malformed base64 server icon");
            }
        }, $icon -> "data:image/png;base64," + new String(Base64.getEncoder().encode($icon.iconBytes), StandardCharsets.UTF_8))
        """);

    private StatusWire() {}

    public static Optional<Wire> json(
            Expression expression, Expression operations, SourceIndex.Source source, SourceIndex index, Wire json) {
        expression = AstPattern.unwrapped(expression);
        String owner;
        if (expression instanceof NameExpr name && name.getNameAsString().equals("CODEC")) owner = source.name();
        else if (expression instanceof FieldAccessExpr field
                && field.getNameAsString().equals("CODEC"))
            owner = index.resolve(field.getScope().toString(), source);
        else return Optional.empty();
        if (!owner.equals(STATUS)) return Optional.empty();
        if (!jsonOperations(operations, source, index, new HashSet<>()))
            throw new Unsupported("Unknown status JSON operations: " + operations);
        validate(index);
        return Optional.of(new Wire(
                "org.stackanvil.packetforge.commons.status.ServerStatus",
                JavaAst.staticCall("org.stackanvil.packetforge.commons.status.StatusCodecs", "status", json.codec()),
                json.shape() + ":" + expression));
    }

    private static boolean jsonOperations(
            Expression expression, SourceIndex.Source source, SourceIndex index, Set<String> active) {
        expression = AstPattern.unwrapped(expression);
        if (expression instanceof MethodCallExpr call
                && call.getNameAsString().equals("createSerializationContext")
                && call.getArguments().size() == 1
                && identity(call.getScope().orElseThrow(), source, index)
                        .equals("net.minecraft.core.RegistryAccess.EMPTY"))
            return jsonOperations(call.getArgument(0), source, index, active);
        String field;
        if (expression instanceof FieldAccessExpr access) {
            String owner = index.resolve(access.getScope().toString(), source);
            if (owner.equals("com.mojang.serialization.JsonOps"))
                return access.getNameAsString().equals("INSTANCE");
            source = index.source(owner);
            field = access.getNameAsString();
        } else if (expression instanceof NameExpr name) field = name.getNameAsString();
        else return false;
        String identity = source.name() + "#" + field;
        if (!active.add(identity)) throw new Unsupported("Recursive status JSON operations: " + identity);
        var initializer = source.findInitializer(field);
        return initializer.isPresent() && jsonOperations(initializer.get(), source, index, active);
    }

    private static final String INT = "com.mojang.serialization.Codec.INT",
            STRING = "com.mojang.serialization.Codec.STRING";

    private static Property required(String name, String codec) {
        return new Property(name, codec, "fieldOf", "");
    }

    private static Property optional(String name, String codec, String fallback) {
        return new Property(name, codec, "lenientOptionalFieldOf", fallback);
    }

    private static void validate(SourceIndex index) {
        record(
                index,
                STATUS,
                List.of(
                        optional(
                                "description",
                                "net.minecraft.network.chat.ComponentSerialization.CODEC",
                                "net.minecraft.network.chat.CommonComponents.EMPTY"),
                        optional("players", STATUS + ".Players.CODEC", ""),
                        optional("version", STATUS + ".Version.CODEC", ""),
                        optional("favicon", STATUS + ".Favicon.CODEC", ""),
                        optional("enforcesSecureChat", "com.mojang.serialization.Codec.BOOL", "false"),
                        optional("contact", STRING, "")));
        record(
                index,
                STATUS + ".Players",
                List.of(
                        required("max", INT),
                        required("online", INT),
                        optional(
                                "sample",
                                "net.minecraft.server.players.NameAndId.CODEC.listOf()",
                                "java.util.List.of()")));
        record(index, STATUS + ".Version", List.of(required("name", STRING), required("protocol", INT)));
        record(
                index,
                "net.minecraft.server.players.NameAndId",
                List.of(required("id", "net.minecraft.core.UUIDUtil.STRING_CODEC"), required("name", STRING)));
        var favicon = index.source(STATUS + ".Favicon");
        var record = plainRecord(favicon);
        if (record.getParameters().size() != 1
                || !record.getParameter(0).getTypeAsString().equals("byte[]")
                || !record.getParameter(0).getNameAsString().equals("iconBytes"))
            throw new Unsupported("Unknown status favicon record");
        FAVICON.match(favicon.initializer("CODEC")).orElseThrow(() -> new Unsupported("Unknown status favicon codec"));
        var common = index.source("net.minecraft.network.chat.CommonComponents");
        var empty = common.initializer("EMPTY");
        if (!identity(empty, common, index).equals("net.minecraft.network.chat.Component.empty()"))
            throw new Unsupported("Unknown default status description");
    }

    private static final AstPattern BUILDER =
            AstPattern.expression("$$owner.create($builder -> $$group.apply($builder,$Record::new))");
    private static final AstPattern GETTER = AstPattern.expression("$$field.forGetter($Record::$getter)");

    private static void record(SourceIndex index, String name, List<Property> properties) {
        var source = index.source(name);
        var record = plainRecord(source);
        String error = "Unknown status record codec: " + name;
        var match = BUILDER.require(source.initializer("CODEC"), AstPattern.bindings(), error);
        if (record.getParameters().size() != properties.size()
                || !match.resolvesTo("Record", name, index, source)
                || !index.resolve(match.expression("owner").toString(), source)
                        .equals("com.mojang.serialization.codecs.RecordCodecBuilder")
                || !(match.expression("group") instanceof MethodCallExpr group)
                || !AstPattern.calls(group, "group", properties.size())
                || !AstPattern.named(group.getScope().orElse(null), match.name("builder")))
            throw new Unsupported(error);
        for (int i = 0; i < properties.size(); i++) {
            var expected = properties.get(i);
            var getter = GETTER.require(
                    group.getArgument(i),
                    AstPattern.bindings()
                            .withName("getter", record.getParameter(i).getNameAsString()),
                    error);
            if (!getter.resolvesTo("Record", name, index, source)
                    || !(getter.expression("field") instanceof MethodCallExpr field)
                    || !AstPattern.calls(
                            field, expected.optional(), expected.fallback().isEmpty() ? 1 : 2)
                    || !(field.getArgument(0) instanceof StringLiteralExpr key)
                    || !key.asString().equals(expected.name())
                    || field.getScope().isEmpty()
                    || !identity(field.getScope().get(), source, index).equals(expected.codec())
                    || !expected.fallback().isEmpty()
                            && !identity(field.getArgument(1), source, index).equals(expected.fallback()))
                throw new Unsupported("Unknown status field codec: " + name + "." + expected.name());
        }
    }

    private static RecordDeclaration plainRecord(SourceIndex.Source source) {
        var record = source.wireRecord("Unknown status record construction");
        for (var parameter : record.getParameters())
            if (record.getMethodsByName(parameter.getNameAsString()).stream()
                    .anyMatch(method ->
                            !method.isStatic() && method.getParameters().isEmpty()))
                throw new Unsupported("Unknown status record accessor: " + parameter.getNameAsString());
        return record;
    }

    private static String identity(Expression expression, SourceIndex.Source source, SourceIndex index) {
        if (expression instanceof FieldAccessExpr field)
            return index.resolve(field.getScope().toString(), source) + "." + field.getNameAsString();
        if (expression instanceof MethodCallExpr call && call.getArguments().isEmpty())
            return identity(call.getScope().orElseThrow(), source, index) + "." + call.getNameAsString() + "()";
        if (expression instanceof NameExpr name) return index.resolve(name.getNameAsString(), source);
        if (expression instanceof BooleanLiteralExpr literal) return Boolean.toString(literal.getValue());
        throw new Unsupported("Unknown status codec expression: " + expression);
    }
}
