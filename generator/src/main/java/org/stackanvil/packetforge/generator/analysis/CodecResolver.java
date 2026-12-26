package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.declaredType;
import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.analysis.BufferOperations.scalar;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.minecraft.TextWire;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves codec references, aliases, mappings and Minecraft factory calls. */
final class CodecResolver {
    private final Analyzer analyzer;
    private final SourceIndex index;

    CodecResolver(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }
    /** The bounds codec uses two independent flag bits. Both operations must use the factory's element codec. */
    private static void verifyBounds(MethodDeclaration factory) {
        var body = factory.getBody().orElseThrow();
        if (body.getStatements().size() != 1
                || !(body.getStatement(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof ObjectCreationExpr anonymous))
            throw new Unsupported("Expected a bounds codec factory");
        var methods = CodecMethods.of(anonymous);
        var bindings = AstPattern.bindings()
                .withName("element", factory.getParameter(0).getNameAsString())
                .withName("input", methods.input())
                .withName("output", methods.output())
                .withName("value", methods.value());
        AstPattern.statement("""
                {
                    byte $flags = $input.readByte();
                    Optional<T> $min = ($flags & 1) != 0 ? Optional.of($element.decode($input)) : Optional.empty();
                    Optional<T> $max = ($flags & 2) != 0 ? Optional.of($element.decode($input)) : Optional.empty();
                    return new MinMaxBounds.Bounds<>($min, $max);
                }
                """).require(methods.read(), bindings, "Unknown bounds reader");
        AstPattern.statement("""
                {
                    Optional<T> $min = $value.min();
                    Optional<T> $max = $value.max();
                    $output.writeByte(($min.isPresent() ? 1 : 0) | ($max.isPresent() ? 2 : 0));
                    $min.ifPresent($a -> $element.encode($output, (T) $a));
                    $max.ifPresent($b -> $element.encode($output, (T) $b));
                }
                """).require(methods.write(), bindings, "Unknown bounds writer");
    }

    Wire codec(Expression expression, SourceIndex.Source source) {
        return codec(expression, source, Map.of());
    }

    private Wire codec(Expression expression, SourceIndex.Source source, Map<String, Wire> locals) {
        expression = AstPattern.unwrapped(expression);
        if (expression instanceof NameExpr name && locals.containsKey(name.getNameAsString()))
            return locals.get(name.getNameAsString());
        if (expression instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent()) {
            var operation = CodecMethods.of(anonymous).bufferRead();
            return analyzer.buffers.read(operation, "input", source);
        }
        if (expression instanceof FieldAccessExpr access) return codecField(access, source);
        if (expression instanceof NameExpr name)
            return codec(
                    new FieldAccessExpr(new NameExpr(source.declaration().getNameAsString()), name.getNameAsString()),
                    source);
        if (expression instanceof MethodCallExpr unscoped
                && unscoped.getScope().isEmpty()
                && source.name().equals("net.minecraft.network.codec.ByteBufCodecs"))
            return codec(unscoped.clone().setScope(new NameExpr("ByteBufCodecs")), source, locals);
        if (expression instanceof MethodCallExpr call && call.getScope().isPresent())
            return codecCall(call, source, new CodecRules.Scope(operand -> codec(operand, source, locals), e -> e));
        throw new Unsupported("Unsupported stream codec: " + shortText(expression));
    }

    private Wire codecField(FieldAccessExpr access, SourceIndex.Source source) {
        String owner = index.resolve(access.getScope().toString(), source);
        String field = access.getNameAsString();
        Wire known = CodecRules.constant(owner, field);
        if (known != null) return known;
        if (owner.equals("net.minecraft.core.component.TypedDataComponent") && field.equals("STREAM_CODEC"))
            return componentTable();
        if (owner.equals("net.minecraft.core.component.DataComponentPatch")
                && Set.of("STREAM_CODEC", "DELIMITED_STREAM_CODEC").contains(field)) {
            return componentPatch(field.equals("DELIMITED_STREAM_CODEC"));
        }
        if (owner.equals("net.minecraft.world.item.ItemStack")
                && Set.of("STREAM_CODEC", "OPTIONAL_STREAM_CODEC", "OPTIONAL_UNTRUSTED_STREAM_CODEC")
                        .contains(field)) {
            Wire patch = componentPatch(field.equals("OPTIONAL_UNTRUSTED_STREAM_CODEC"));
            return new Wire(
                    "org.stackanvil.packetforge.commons.ItemStack",
                    JavaAst.staticCall(
                            "ComponentCodecs", "itemStack", patch.codec(), JavaAst.bool(!field.equals("STREAM_CODEC"))),
                    "ITEM_STACK(" + field + ")<" + patch.shape() + ">");
        }
        var target = index.source(owner);
        if (field.equals("STREAM_CODEC") && !(target.declaration() instanceof EnumDeclaration)) {
            var streamCodec = target.findInitializer(field).orElse(null);
            if (streamCodec instanceof MethodCallExpr call
                    && call.getNameAsString().equals("of"))
                try {
                    return new SentinelOptionalAnalyzer(analyzer).lower(call, target);
                } catch (Unsupported notSentinel) {
                }
            String alias = owner + "#stream-alias";
            if (streamCodec != null && analyzer.active.add(alias)) {
                try {
                    return codec(streamCodec, target);
                } catch (Unsupported ignored) {
                } finally {
                    analyzer.active.remove(alias);
                }
            }
            Model nested = analyzer.model(owner);
            return new Wire(
                    nested.generatedName(),
                    CodecAst.model(nested.generatedName()),
                    new WireShape.Reference(WireShape.Kind.MODEL, owner));
        }
        Expression initializer = target.initializer(field);
        String key = owner + "." + field;
        if (!analyzer.active.add(key)) throw new Unsupported("Recursive codec alias: " + key);
        try {
            return codec(initializer, target);
        } finally {
            analyzer.active.remove(key);
        }
    }

    private Wire componentPatch(boolean delimited) {
        Wire table = componentTable();
        String name = table.kind().reference(WireShape.Kind.DISPATCH);
        return new Wire(
                "org.stackanvil.packetforge.commons.ComponentPatch",
                CodecAst.lazy(JavaAst.staticCall(
                        "ComponentCodecs", "patch", CodecAst.tableMethod(name, "_types"), JavaAst.bool(delimited))),
                "COMPONENT_PATCH:" + name);
    }

    /** Resolve syntax-only rules before inspecting declarations or evaluating a factory. */
    Wire codecCall(MethodCallExpr call, SourceIndex.Source source, CodecRules.Scope scope) {
        var direct = CodecRules.match(call, analyzer, source, scope);
        if (!(direct instanceof Match.Absent)) return direct.require();
        var owner = call.getScope().orElseThrow().toString();
        String method = call.getNameAsString();
        int arity = call.getArguments().size();
        if (owner.equals("ByteBufCodecs")) {
            Wire builtIn = bufferFactory(method, call, source, scope);
            if (builtIn != null) return builtIn;
        }
        if (owner.equals("StreamCodec")) {
            if (method.equals("composite")) return analyzer.composites.compositeWire(call, source, scope.codec());
            if (method.equals("recursive") && arity == 1) return recursiveCodec(call.getArgument(0), source);
        }
        if (method.equals("dispatch") && arity == 2)
            return new DispatchAnalyzer(analyzer)
                    .lower(call, source, scope.codec().apply(call.getScope().orElseThrow()));
        if (method.equals("map") && arity == 2)
            return mappedCodec(call, source, scope.codec().apply(call.getScope().orElseThrow()));
        return domainFactory(call, source, owner, method);
    }

    private Wire domainFactory(MethodCallExpr call, SourceIndex.Source source, String owner, String method) {
        if (owner.equals("MinMaxBounds.Bounds")
                && method.equals("createStreamCodec")
                && call.getArguments().size() == 1) {
            verifyBounds(index.source(index.resolve(owner, source)).method(method, 1));
            Wire inner = codec(call.getArgument(0), source);
            return new Wire(
                    "org.stackanvil.packetforge.commons.NumericBounds<"
                            + inner.javaType().boxed() + ">",
                    JavaAst.staticCall("NumericBounds", "codec", inner.codec()),
                    "bounds<" + inner.shape() + ">");
        }
        if (owner.equals("EnumStreamCodec")
                && method.equals("custom")
                && call.getArguments().size() == 2
                && call.getArgument(0) instanceof MethodReferenceExpr writer
                && call.getArgument(1) instanceof MethodReferenceExpr reader
                && writer.getScope().equals(reader.getScope())) {
            Wire result = new EnumCodecAnalyzer(analyzer)
                    .switchCodec(
                            new MethodCallExpr(reader.getScope().clone(), reader.getIdentifier()),
                            scalar("VarInt"),
                            source);
            if (!result.shape()
                    .endsWith(":" + writer.getIdentifier() + ":"
                            + scalar("VarInt").shape())) throw new Unsupported("Mismatched enum writer");
            return result;
        }
        if (owner.equals("CustomPacketPayload")
                && method.equals("codec")
                && call.getArguments().size() == 2
                && call.getArgument(0) instanceof LambdaExpr)
            return new CustomPayloadAnalyzer(analyzer).lower(call, source);
        if (owner.equals("ItemStack")
                && method.equals("validatedStreamCodec")
                && call.getArguments().size() == 1) {
            Wire inner = codec(call.getArgument(0), source);
            var item = index.source(index.resolve(owner, source));
            return validatedStack(inner, item);
        }
        return resolveFactory(call, source);
    }

    private Wire validatedStack(Wire inner, SourceIndex.Source item) {
        var mapCodec = item.initializer("MAP_CODEC");
        var bounds = mapCodec.findAll(MethodCallExpr.class).stream()
                .filter(c -> AstPattern.calls(c, "intRange", 2)
                        && c.getParentNode().orElse(null) instanceof MethodCallExpr parent
                        && AstPattern.calls(parent, "optionalAlwaysPresentFieldOf", 3)
                        && parent.getArgument(1).toString().equals("\"count\""))
                .toList();
        if (bounds.size() != 1) throw new Unsupported("Item validation has no unambiguous count range");
        return new Wire(
                inner.type(),
                JavaAst.staticCall(
                        "ComponentCodecs",
                        "validatedCount",
                        inner.codec(),
                        CodecAst.number(analyzer.integer(bounds.getFirst().getArgument(0), item)),
                        CodecAst.number(analyzer.integer(bounds.getFirst().getArgument(1), item))),
                inner.shape(),
                item.name() + "#validatedStreamCodec:CODEC");
    }

    private Wire recursiveCodec(Expression argument, SourceIndex.Source source) {
        if (!(argument instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1
                || !(lambda.getBody() instanceof ExpressionStmt statement))
            throw new Unsupported("Expected a recursive codec lambda");
        String generated = MinecraftNames.generated(source);
        Wire reference = new Wire(
                generated,
                CodecAst.lazy(CodecAst.model(generated)),
                new WireShape.Reference(WireShape.Kind.MODEL, source.name()));
        return codec(
                statement.getExpression(), source, Map.of(lambda.getParameter(0).getNameAsString(), reference));
    }

    private Wire bufferFactory(String method, MethodCallExpr call, SourceIndex.Source source, CodecRules.Scope scope) {
        int arity = call.getArguments().size();
        return switch (method) {
            case "enumCodec", "sparseEnumCodec" -> new EnumCodecAnalyzer(analyzer).factory(method, call, source);
            case "idMapper" ->
                switch (arity) {
                    case 1 -> scalar("VarInt");
                    case 2 ->
                        source.declaration() instanceof EnumDeclaration
                                ? new EnumCodecAnalyzer(analyzer).idMapper(call, source)
                                : scalar("VarInt");
                    default -> null;
                };
            case "fromCodec", "fromCodecTrusted", "fromCodecWithRegistries", "fromCodecWithRegistriesTrusted" ->
                arity == 0
                        ? null
                        : nbtFactory(scope.scalar().apply(call.getArgument(0)), source, method.contains("Trusted"));
            default -> null;
        };
    }

    private Wire nbtFactory(Expression value, SourceIndex.Source source, boolean trusted) {
        return TextWire.nbt(value, source, index, trusted)
                .orElseGet(() -> new Wire(
                        "org.stackanvil.packetforge.commons.NbtTag",
                        JavaAst.qualified(trusted ? "NbtCodecs.TRUSTED_TAG" : "NbtCodecs.TAG"),
                        "NBT:" + source.name() + "#" + value));
    }

    private Wire mappedCodec(MethodCallExpr call, SourceIndex.Source source, Wire inner) {
        String decode = call.getArgument(0).toString(),
                encode = call.getArgument(1).toString();

        if (decode.equals("Instant::ofEpochMilli")
                && encode.equals("Instant::toEpochMilli")
                && inner.shape().equals("LONG"))
            return new Wire("java.time.Instant", JavaAst.qualified("WireCodecs.INSTANT"), "INSTANT");
        if (decode.equals("Short::intValue")
                && encode.equals("Integer::shortValue")
                && inner.shape().equals("SHORT"))
            return new Wire(
                    "int",
                    CodecAst.factory(
                            "mapped",
                            JavaAst.qualified("WireCodecs.SHORT"),
                            JavaAst.methodReference("Short", "intValue"),
                            JavaAst.methodReference("Integer", "shortValue")),
                    "SHORT_AS_INT");
        if (decode.equals("ResourceKey::createRegistryKey")
                && encode.equals("ResourceKey::identifier")
                && inner.shape().equals("IDENTIFIER")) return inner;
        if (call.getArgument(0) instanceof MethodReferenceExpr factory
                && factory.getIdentifier().equals("new"))
            try {
                String targetName = index.resolve(factory.getScope().toString(), source);
                var target = index.source(targetName);
                String field = analyzer.constructors.getterField(call.getArgument(1), target);
                String targetKey = analyzer.codecVariants.getOrDefault(targetName, targetName);
                String targetGenerated = MinecraftNames.generated(index.source(targetName))
                        + (targetKey.equals(targetName) ? "" : "_" + targetKey.substring(targetName.length() + 1));
                Model projected = new Model(
                        targetKey,
                        targetGenerated,
                        List.of(new Field(field, declaredType(field, target), inner, inner)),
                        List.of(),
                        false,
                        List.of(),
                        null,
                        factory.toString());
                Model existing = analyzer.models.get(targetKey);
                if (existing != null && !existing.fields().equals(projected.fields()))
                    throw new Unsupported("Conflicting mapped wire projections for " + targetName);
                analyzer.models.putIfAbsent(targetKey, projected);
                return modelWire(analyzer.models.get(targetKey));
            } catch (Unsupported domainProjection) {
            }
        // StreamCodec.map changes the domain representation, not the bytes of its base
        // codec.
        return new Wire(
                inner.type(), inner.codec(), inner.shape(), source.name() + "#map(" + decode + ", " + encode + ")");
    }

    private Wire resolveFactory(MethodCallExpr factory, SourceIndex.Source source) {
        String identity = "factory:" + source.name() + "#" + factory;
        if (analyzer.active.add(identity))
            try {
                return new StaticCodecResolver(analyzer).factory(factory, source);
            } catch (Unsupported unsupported) {
                throw new Unsupported(
                        "Unsupported stream codec: " + shortText(factory) + "; factory: " + unsupported.getMessage());
            } finally {
                analyzer.active.remove(identity);
            }
        throw new Unsupported("Recursive codec factory: " + shortText(factory));
    }

    private Wire componentTable() {
        var source = index.source("net.minecraft.core.component.TypedDataComponent");
        return codec(
                StaticJavaParser.parseExpression(
                                "ByteBufCodecs.registry(Registries.DATA_COMPONENT_TYPE).dispatch(TypedDataComponent::type, net.minecraft.core.component.DataComponentType::streamCodec)")
                        .asMethodCallExpr(),
                source);
    }
}
