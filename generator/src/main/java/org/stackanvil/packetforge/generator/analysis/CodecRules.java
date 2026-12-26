package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.analysis.BufferOperations.scalar;
import static org.stackanvil.packetforge.generator.schema.Wires.VECTOR;
import static org.stackanvil.packetforge.generator.schema.Wires.container;
import static org.stackanvil.packetforge.generator.schema.Wires.either;
import static org.stackanvil.packetforge.generator.schema.Wires.string;

import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.function.Function;
import org.stackanvil.packetforge.generator.minecraft.StatusWire;
import org.stackanvil.packetforge.generator.minecraft.TextWire;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/**
 * Wire-preserving codec factories. Match the entire call, then resolve captured operands in
 * their original source scope. A missing match leaves the call to source analysis. A failed
 * operand is an error and must never fall through to a more permissive rule.
 */
final class CodecRules {
    private CodecRules() {}

    private static Map.Entry<String, Wire> constant(String field, String type, String codec, String shape) {
        return Map.entry(field, new Wire(type, JavaAst.qualified(codec), shape));
    }

    private static final Map<String, Wire> BUFFER_FIELDS = Map.ofEntries(
            constant("TAG", "org.stackanvil.packetforge.commons.NbtTag", "NbtCodecs.TAG", "NBT"),
            constant("TRUSTED_TAG", "org.stackanvil.packetforge.commons.NbtTag", "NbtCodecs.TRUSTED_TAG", "NBT"),
            constant(
                    "COMPOUND_TAG",
                    "org.stackanvil.packetforge.commons.NbtTag.Compound",
                    "NbtCodecs.COMPOUND",
                    "NBT_COMPOUND"),
            Map.entry(
                    "TRUSTED_COMPOUND_TAG",
                    new Wire(
                            "org.stackanvil.packetforge.commons.NbtTag.Compound",
                            JavaAst.staticCall(
                                    "NbtCodecs",
                                    "compound",
                                    CodecAst.unbounded(),
                                    JavaAst.integer(512),
                                    JavaAst.bool(false)),
                            "NBT_COMPOUND")),
            constant(
                    "OPTIONAL_COMPOUND_TAG",
                    "java.util.Optional<org.stackanvil.packetforge.commons.NbtTag.Compound>",
                    "NbtCodecs.OPTIONAL_COMPOUND",
                    "optional<NBT_COMPOUND>"),
            constant("OPTIONAL_VAR_INT", "java.util.OptionalInt", "WireCodecs.OPTIONAL_VAR_INT", "OPTIONAL_VAR_INT"),
            constant(
                    "X509_XDH_PUBLIC_KEY",
                    "java.security.PublicKey",
                    "CryptoCodecs.XDH_PUBLIC_KEY",
                    "X509_XDH_PUBLIC_KEY"),
            constant("PUBLIC_KEY", "java.security.PublicKey", "CryptoCodecs.PUBLIC_KEY", "PUBLIC_KEY"),
            constant("X509_RSA_PUBLIC_KEY", "java.security.PublicKey", "CryptoCodecs.PUBLIC_KEY", "PUBLIC_KEY"),
            Map.entry(
                    "GAME_PROFILE_PROPERTIES",
                    new Wire(
                            "java.util.List<org.stackanvil.packetforge.commons.ProfileProperty>",
                            CodecAst.factory("list", CodecAst.model("ProfileProperty"), JavaAst.integer(16)),
                            "list<PROFILE_PROPERTY>")),
            Map.entry(
                    "RGB_COLOR",
                    new Wire(
                            "int",
                            CodecAst.factory(
                                    "of",
                                    JavaAst.lambda(
                                            "b",
                                            JavaAst.binary(
                                                    BinaryExpr.Operator.BINARY_OR,
                                                    new IntegerLiteralExpr("0xff000000"),
                                                    JavaAst.call(JavaAst.name("b"), "readUnsignedMedium"))),
                                    JavaAst.lambda(
                                            List.of("b", "v"),
                                            JavaAst.call(JavaAst.name("b"), "writeMedium", JavaAst.name("v")))),
                            "RGB_COLOR")),
            constant("ROTATION_BYTE", "float", "VectorCodecs.ROTATION_BYTE", "ROTATION_BYTE"),
            constant("VECTOR3F", "org.stackanvil.packetforge.commons.FloatVector3", "VectorCodecs.FLOAT", "VECTOR3F"),
            constant(
                    "QUATERNIONF",
                    "org.stackanvil.packetforge.commons.Quaternion",
                    "VectorCodecs.QUATERNION",
                    "QUATERNIONF"),
            constant("BIT_SET", "java.util.BitSet", "WireCodecs.BIT_SET", "BIT_SET"),
            Map.entry("STRING_UTF8", string("32767")),
            Map.entry(
                    "BYTE_ARRAY",
                    new Wire("byte[]", CodecAst.factory("byteArray", CodecAst.unbounded()), "byteArray")));
    private static final Map<String, Wire> DOMAIN_FIELDS = Map.ofEntries(
            Map.entry("net.minecraft.resources.Identifier.STREAM_CODEC", scalar("Identifier")),
            Map.entry("net.minecraft.core.UUIDUtil.STREAM_CODEC", scalar("UUID")),
            Map.entry("net.minecraft.core.BlockPos.STREAM_CODEC", scalar("BlockPos")),
            Map.entry("net.minecraft.world.phys.Vec3.STREAM_CODEC", VECTOR),
            Map.entry(
                    "net.minecraft.world.phys.Vec3.LP_STREAM_CODEC",
                    new Wire(VECTOR.type(), JavaAst.qualified("VectorCodecs.LOW_PRECISION"), "LP_VECTOR3")),
            Map.entry("net.minecraft.world.level.ChunkPos.STREAM_CODEC", scalar("ChunkPos")),
            Map.entry("net.minecraft.resources.ResourceKey.REGISTRY_STREAM_CODEC", scalar("Identifier")),
            constant(
                    "net.minecraft.core.component.DataComponentType.STREAM_CODEC",
                    "int",
                    "WireCodecs.VAR_INT",
                    "REGISTRY:Registries.DATA_COMPONENT_TYPE"),
            constant(
                    "net.minecraft.network.syncher.EntityDataSerializers.OPTIONAL_BLOCK_STATE_CODEC",
                    "int",
                    "WireCodecs.VAR_INT",
                    "OPTIONAL_BLOCK_STATE_ID"),
            Map.entry(
                    "net.minecraft.network.syncher.EntityDataSerializers.OPTIONAL_UNSIGNED_INT_CODEC",
                    BUFFER_FIELDS.get("OPTIONAL_VAR_INT")));

    static Wire constant(String owner, String field) {
        if (!owner.equals("net.minecraft.network.codec.ByteBufCodecs")) return DOMAIN_FIELDS.get(owner + "." + field);
        return bufferField(field);
    }

    static Wire bufferField(String field) {
        return BUFFER_FIELDS.getOrDefault(field, BufferOperations.field(field));
    }

    private record Rule(AstPattern pattern, Function<Operands, Wire> lower) {}

    private static Rule rule(String pattern, Function<Operands, Wire> lower) {
        return new Rule(AstPattern.expression(pattern), lower);
    }

    private static final String UNBOUNDED = "Integer.MAX_VALUE";
    private static final List<Rule> RULES = List.of(
            rule("ByteBufCodecs.stringUtf8($$max)", m -> string(m.limit())),
            rule(
                    "ByteBufCodecs.byteArray($$max)",
                    m -> new Wire("byte[]", CodecAst.factory("byteArray", CodecAst.number(m.limit())), "byteArray")),
            rule("ByteBufCodecs.fixedSizeByteArray($$max)", m -> fixedBytes(m.limit())),
            rule("ByteBufCodecs.fixedBitSet($$max)", m -> fixedBits(m.limit())),
            rule(
                    "ByteBufCodecs.lenientJson($$max)",
                    m -> new Wire(
                            "com.google.gson.JsonElement",
                            JavaAst.staticCall("JsonCodecs", "json", CodecAst.number(m.limit())),
                            "JSON")),
            rule("ByteBufCodecs.registry($$key)", Operands::registry),
            rule("ByteBufCodecs.holderRegistry($$key)", Operands::registry),
            rule(
                    "ByteBufCodecs.holderSet($$key)",
                    m -> new Wire(
                            "org.stackanvil.packetforge.commons.HolderSet",
                            JavaAst.qualified("WireCodecs.HOLDER_SET"),
                            "HOLDER_SET:" + m.expr("key"))),
            rule("ByteBufCodecs.holder($$key,$$inner)", Operands::holder),
            rule("ByteBufCodecs.optionalTagCodec($$quota)", Operands::optionalTag),
            rule("ByteBufCodecs.optional($$inner)", Operands::optional),
            rule("ByteBufCodecs.either($$left,$$right)", m -> either(m.wire("left"), m.wire("right"))),
            rule("ByteBufCodecs.map($$factory,$$key,$$value)", m -> m.map(UNBOUNDED)),
            rule("ByteBufCodecs.map($$factory,$$key,$$value,$$max)", m -> m.map(m.limit())),
            rule("ByteBufCodecs.collection($$factory,$$inner)", m -> m.collection(UNBOUNDED)),
            rule("ByteBufCodecs.collection($$factory,$$inner,$$max)", m -> m.collection(m.limit())),
            rule(
                    "StreamCodec.unit($$value)",
                    m -> new Wire(
                            "org.stackanvil.packetforge.commons.Unit", JavaAst.qualified("WireCodecs.UNIT"), "UNIT")),
            rule("ResourceKey.streamCodec($$registry)", m -> scalar("Identifier")),
            rule("$$inner.cast()", Operands::inner),
            rule("$$inner.apply(ByteBufCodecs::optional)", Operands::optional),
            rule("$$inner.apply(ByteBufCodecs.list())", m -> container("list", m.inner(), UNBOUNDED)),
            rule("$$inner.apply(ByteBufCodecs.list($$max))", m -> container("list", m.inner(), m.limit())),
            rule("$$inner.apply(ByteBufCodecs.fixedSizeList($$max))", m -> fixedList(m.inner(), m.limit())),
            rule("$$inner.apply(ByteBufCodecs.collection($$factory))", m -> m.collection(UNBOUNDED)),
            rule("$$inner.apply(ByteBufCodecs.collection($$factory,$$max))", m -> m.collection(m.limit())),
            rule("$$inner.apply(ByteBufCodecs.lengthPrefixed($$max))", m -> length(m.inner(), m.limit())),
            rule(
                    "$$inner.apply(ByteBufCodecs.registryFriendlyLengthPrefixed($$max))",
                    m -> length(m.inner(), m.limit())),
            rule("$$inner.apply(ByteBufCodecs.fromCodec($$ops,$$domain))", Operands::converted));

    static void initializeCounts(Map<String, Integer> counts) {
        for (var rule : RULES) counts.put(rule.pattern.describe(), 0);
    }

    /** Resolve captured operands in the caller's environment without rewriting the source tree. */
    record Scope(Function<Expression, Wire> codec, java.util.function.UnaryOperator<Expression> scalar) {}

    static Match<Wire> match(MethodCallExpr call, Analyzer analyzer, SourceIndex.Source source, Scope scope) {
        // Explicit Java type witnesses do not change a codec factory’s wire operands.
        if (call.getTypeArguments().isPresent()) call = call.clone().removeTypeArguments();
        for (var rule : RULES) {
            var match = rule.pattern.match(call);
            if (match.isEmpty()) continue;
            try {
                return new Match.Success<>(analyzer.counted(
                        rule.pattern.describe(), rule.lower.apply(new Operands(analyzer, source, match.get(), scope))));
            } catch (Unsupported failure) {
                return new Match.Invalid<>("Cannot apply " + rule.pattern.describe() + " to " + shortText(call) + " in "
                        + source.name() + ". " + failure.getMessage());
            }
        }
        return new Match.Absent<>("");
    }

    private record Operands(Analyzer analyzer, SourceIndex.Source source, AstPattern.Bindings captures, Scope scope) {
        Expression expr(String name) {
            return captures.capture(name, scope.scalar());
        }

        Wire wire(String name) {
            return captures.capture(name, scope.codec());
        }

        Wire inner() {
            return wire("inner");
        }

        String limit() {
            return captures.capture("max", scope.scalar().andThen(e -> analyzer.integer(e, source)));
        }

        Wire optional() {
            return container("optional", inner(), UNBOUNDED);
        }

        Wire registry() {
            return new Wire(
                    "int",
                    JavaAst.qualified("WireCodecs.VAR_INT"),
                    new WireShape.Reference(WireShape.Kind.REGISTRY, expr("key").toString()));
        }

        Wire holder() {
            Wire direct = inner();
            return new Wire(
                    "org.stackanvil.packetforge.commons.RegistryValue<"
                            + direct.javaType().boxed() + ">",
                    CodecAst.factory("registryValue", direct.codec()),
                    "holder(" + expr("key") + ")<" + direct.shape() + ">");
        }

        Wire map(String max) {
            Wire key = wire("key"), value = wire("value");
            return new Wire(
                    "java.util.Map<" + key.javaType().boxed() + ", "
                            + value.javaType().boxed() + ">",
                    CodecAst.factory("map", key.codec(), value.codec(), CodecAst.number(max)),
                    new WireShape.Container("map", List.of(key.kind(), value.kind())));
        }

        Wire collection(String max) {
            if (!(expr("factory") instanceof MethodReferenceExpr factory))
                throw new Unsupported("Unknown collection factory");
            return container(factory.getScope().toString().contains("Set") ? "set" : "list", inner(), max);
        }

        Wire optionalTag() {
            var quota = expr("quota");
            var bound = NBT_BUDGET.matchLambda(quota);
            String bytes = bound.map(b -> analyzer.integer(b.expression("bytes"), source))
                    .orElse("2097152");
            String depth = bound.map(b -> analyzer.integer(b.expression("depth"), source))
                    .orElse("512");
            return new Wire(
                    "java.util.Optional<org.stackanvil.packetforge.commons.NbtTag>",
                    JavaAst.staticCall("NbtCodecs", "optionalTag", CodecAst.number(bytes), CodecAst.number(depth)),
                    "optional<NBT>");
        }

        Wire converted() {
            var inner = inner();
            var domain = expr("domain");
            var index = analyzer.index;
            if (inner.type().equals("com.google.gson.JsonElement")) {
                var status = StatusWire.json(domain, expr("ops"), source, index, inner);
                if (status.isPresent()) return status.get();
            }
            var text = TextWire.nbt(domain, source, index, false);
            if (text.isPresent() && inner.type().equals("com.google.gson.JsonElement"))
                return new Wire(
                        text.get().type(),
                        JavaAst.staticCall(
                                TextWire.codecs(),
                                text.get().type().endsWith(".Style") ? "jsonStyle" : "json",
                                inner.codec()),
                        inner.shape() + ":" + domain);
            return new Wire(inner.type(), inner.codec(), inner.shape() + ":" + domain);
        }
    }

    private static final AstPattern NBT_BUDGET = AstPattern.expression("new NbtAccounter($$bytes,$$depth)");

    private static Wire fixedBytes(String size) {
        return new Wire("byte[]", CodecAst.factory("fixedBytes", CodecAst.number(size)), "fixedBytes:" + size);
    }

    private static Wire fixedBits(String bits) {
        return new Wire(
                "java.util.BitSet", CodecAst.factory("fixedBitSet", CodecAst.number(bits)), "FIXED_BITS(" + bits + ")");
    }

    private static Wire length(Wire inner, String max) {
        return new Wire(
                inner.type(),
                CodecAst.factory("lengthPrefixed", inner.codec(), CodecAst.number(max)),
                "length(" + max + ")<" + inner.shape() + ">");
    }

    private static Wire fixedList(Wire inner, String size) {
        return new Wire(
                "java.util.List<" + inner.javaType().boxed() + ">",
                CodecAst.factory("fixedList", inner.codec(), CodecAst.number(size)),
                "fixedList(" + size + ")<" + inner.shape() + ">");
    }
}
