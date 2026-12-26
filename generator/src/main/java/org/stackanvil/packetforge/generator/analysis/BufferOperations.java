package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.directField;
import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.schema.WireShape.container;
import static org.stackanvil.packetforge.generator.schema.Wires.VECTOR;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.schema.Wires;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Matches buffer reads and verifies the corresponding writer against the recovered wire shape. */
final class BufferOperations {
    // A codec field is optional. Buffer methods and named codecs can be introduced independently.
    // Full method names keep asymmetric pairs such as readList/writeCollection explicit.
    private static final Map<String, Wire> METHODS = new HashMap<>();
    private static final Map<String, Bounded> LIMITS = new HashMap<>();
    private static final Map<String, String> CONTAINERS = new HashMap<>();
    private static final Map<String, Wire> FIELDS = new HashMap<>();

    private static final Map<String, String> PHYSICAL = new HashMap<>();
    private static final Map<String, Wire> TYPES = new HashMap<>();

    private static final Wire NBT = new Wire(
            "org.stackanvil.packetforge.commons.NbtTag.Compound",
            JavaAst.qualified("NbtCodecs.NULLABLE_COMPOUND"),
            "NBT_COMPOUND_NULLABLE");

    // Each bounded operation owns its default, field alias and explicit-limit factory.
    record Bounded(
            String operation,
            String field,
            String factoryName,
            String limit,
            boolean writerLimit,
            java.util.function.Function<String, Wire> factory) {
        static final Bounded UTF = new Bounded("Utf", "STRING_UTF8", "stringUtf8", "32767", true, Wires::string);
        static final Bounded BYTES = new Bounded(
                "ByteArray",
                "BYTE_ARRAY",
                "byteArray",
                "Integer.MAX_VALUE",
                false,
                max -> new Wire("byte[]", CodecAst.factory("byteArray", CodecAst.number(max)), "byteArray"));
    }

    static final List<Bounded> BOUNDED = List.of(Bounded.UTF, Bounded.BYTES);

    private static void containerRule(String kind, String reader, String writer) {
        CONTAINERS.put("read" + reader, kind);
        CONTAINERS.put("write" + writer, kind);
    }

    private static void methods(String operation, Wire wire) {
        METHODS.put("read" + operation, wire);
        METHODS.put("write" + operation, wire);
    }

    private static void field(String name, String type, String codec) {
        field(name, type, codec, name);
    }

    private static void field(String name, String type, String codec, String shape) {
        FIELDS.put(name, new Wire(type, JavaAst.expression(codec), shape));
    }

    static {
        field("TAG", "org.stackanvil.packetforge.commons.NbtTag", "NbtCodecs.TAG", "NBT");
        field("TRUSTED_TAG", "org.stackanvil.packetforge.commons.NbtTag", "NbtCodecs.TRUSTED_TAG", "NBT");
        field(
                "COMPOUND_TAG",
                "org.stackanvil.packetforge.commons.NbtTag.Compound",
                "NbtCodecs.COMPOUND",
                "NBT_COMPOUND");
        field(
                "TRUSTED_COMPOUND_TAG",
                "org.stackanvil.packetforge.commons.NbtTag.Compound",
                "NbtCodecs.compound(Integer.MAX_VALUE,512,false)",
                "NBT_COMPOUND");
        field(
                "OPTIONAL_COMPOUND_TAG",
                "java.util.Optional<org.stackanvil.packetforge.commons.NbtTag.Compound>",
                "NbtCodecs.OPTIONAL_COMPOUND",
                "optional<NBT_COMPOUND>");
        field("OPTIONAL_VAR_INT", "java.util.OptionalInt", "WireCodecs.OPTIONAL_VAR_INT");
        field("X509_XDH_PUBLIC_KEY", "java.security.PublicKey", "CryptoCodecs.XDH_PUBLIC_KEY");
        field("PUBLIC_KEY", "java.security.PublicKey", "CryptoCodecs.PUBLIC_KEY");
        FIELDS.put("X509_RSA_PUBLIC_KEY", field("PUBLIC_KEY"));
        field(
                "GAME_PROFILE_PROPERTIES",
                "java.util.List<org.stackanvil.packetforge.commons.ProfileProperty>",
                "WireCodecs.list(ProfileProperty.CODEC,16)",
                "list<PROFILE_PROPERTY>");
        field("RGB_COLOR", "int", "WireCodecs.of(b -> 0xff000000 | b.readUnsignedMedium(), (b,v) -> b.writeMedium(v))");
        field("ROTATION_BYTE", "float", "VectorCodecs.ROTATION_BYTE");
        field("VECTOR3F", "org.stackanvil.packetforge.commons.FloatVector3", "VectorCodecs.FLOAT");
        field("QUATERNIONF", "org.stackanvil.packetforge.commons.Quaternion", "VectorCodecs.QUATERNION");
        field("BIT_SET", "java.util.BitSet", "WireCodecs.BIT_SET");
        TYPES.put("Tag", field("TAG"));
        containerRule("optional", "Optional", "Optional");
        containerRule("nullable", "Nullable", "Nullable");
        containerRule("list", "List", "Collection");
        containerRule("either", "Either", "Either");
        for (var op : BOUNDED) {
            LIMITS.put("read" + op.operation, op);
            if (op.writerLimit) LIMITS.put("write" + op.operation, op);
            var standard = op.factory.apply(op.limit);
            methods(op.operation, standard);
            FIELDS.put(op.field, standard);
        }
        methods("Nbt", NBT);
        TYPES.put("CompoundTag", NBT);
        TYPES.put("byte[]", scalar("ByteArray"));
        TYPES.put("String", new Wire("String", JavaAst.qualified("WireCodecs.STRING"), "UTF8"));
        TYPES.put("BlockState", new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "REGISTRY_BLOCK_STATE"));
        TYPES.put("Vec3", VECTOR);
        TYPES.put(
                "Vec3i",
                new Wire(
                        "org.stackanvil.packetforge.commons.IntVector3",
                        JavaAst.qualified("VectorCodecs.INT"),
                        "VECTOR3I"));
        define("Boolean", "boolean", "BOOL");
        define("Byte", "byte", "BYTE");
        unsigned("Byte", null);
        define("Short", "short", "SHORT");
        unsigned("Short", "UNSIGNED_SHORT");
        define("Int", "int", "INT");
        define("Long", "long", "LONG");
        define("Float", "float", "FLOAT");
        define("Double", "double", "DOUBLE");
        define("VarInt", "int", "VAR_INT");
        define("ContainerId", "int", "VAR_INT", "CONTAINER_ID");
        define("VarLong", "long", "VAR_LONG");
        define("LongArray", "long[]", "LONG_ARRAY");
        define("VarIntArray", "int[]", "VAR_INT_ARRAY", null);
        define("ChunkPos", "org.stackanvil.packetforge.commons.ChunkPosition", "CHUNK_POSITION", null);
        define("UUID", "java.util.UUID", "UUID_CODEC", null);
        define("Identifier", "net.kyori.adventure.key.Key", "IDENTIFIER", null);
        define("BlockPos", "org.stackanvil.packetforge.commons.BlockPosition", "BLOCK_POSITION", null);
        methods("ResourceKey", scalar("Identifier"));
        methods("RegistryKey", scalar("Identifier"));
    }

    private static void define(String operation, String type, String codec) {
        define(operation, type, codec, codec);
    }

    private static void define(String operation, String type, String codec, String field) {
        Wire wire = new Wire(type, JavaAst.field(JavaAst.name("WireCodecs"), codec), codec);
        methods(operation, wire);
        if (operation.equalsIgnoreCase(type)) TYPES.put(type, wire);
        else if (type.contains(".")) TYPES.put(operation, wire);
        if (field != null) FIELDS.put(field, wire);
    }

    // Unsigned reads widen the value. Their corresponding writes use the signed width.
    private static void unsigned(String base, String field) {
        String shape = "UNSIGNED_" + scalar(base).shape();
        var wire = new Wire("int", JavaAst.qualified("WireCodecs." + shape), shape);
        METHODS.put("readUnsigned" + base, wire);
        if (field != null) FIELDS.put(field, wire);
        PHYSICAL.put(shape, scalar(base).shape());
    }

    static String physical(String shape) {
        return PHYSICAL.getOrDefault(shape, shape);
    }

    static Wire forType(String name) {
        return TYPES.get(name);
    }

    static Wire field(String name) {
        return FIELDS.get(name);
    }

    static Wire scalar(String operation) {
        var wire = METHODS.get("read" + operation);
        if (wire == null) throw new Unsupported("Unknown buffer scalar " + operation);
        return wire;
    }

    private final Analyzer analyzer;
    private final SourceIndex index;

    BufferOperations(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }

    private Wire operation(MethodCallExpr call, SourceIndex.Source source) {
        String method = call.getNameAsString();
        boolean writing = method.startsWith("write");
        var args =
                call.getArguments().subList(writing ? 1 : 0, call.getArguments().size());
        if (args.isEmpty() && METHODS.containsKey(method)) return METHODS.get(method);
        var bound = LIMITS.get(method);
        if (bound != null && args.size() == 1) return bound.factory.apply(analyzer.integer(args.getFirst(), source));
        var kind = CONTAINERS.get(method);
        if (kind != null) {
            var children =
                    args.stream().map(arg -> function(arg, source, writing)).toArray(Wire[]::new);
            return container(kind, "Integer.MAX_VALUE", children);
        }
        throw new Unsupported("Unsupported buffer " + (writing ? "write: " : "read: ") + shortText(call));
    }

    Wire directWrite(MethodCallExpr call, String buffer, ImperativeContext context, ImperativeTypes types) {
        String name = call.getNameAsString();
        var value = call.getArgument(0);
        if (CONTAINERS.containsKey(name)
                && value instanceof FieldAccessExpr field
                && field.getScope() instanceof ThisExpr) {
            var read = context.fields.get(field.getNameAsString());
            if (read != null) return write(call, buffer, field.getNameAsString(), read, context.source);
        }
        if (name.equals("writeEnum") && call.getArguments().size() == 1) {
            var wire = types.fieldWire(value);
            if (wire.kind().is(WireShape.Kind.ENUM)) return wire;
        }
        return operation(call, context.source);
    }

    Wire read(Expression expression, String buffer, SourceIndex.Source source) {
        if (expression instanceof CastExpr cast) {
            if (cast.getType().isPrimitiveType())
                throw new Unsupported("Numeric cast changes wire value: " + shortText(expression));
            return read(cast.getExpression(), buffer, source);
        }
        if (expression instanceof ObjectCreationExpr creation
                && creation.getArguments().size() == 1
                && AstPattern.named(creation.getArgument(0), buffer))
            return modelWire(analyzer.model(index.resolve(creation.getTypeAsString(), source)));
        if (expression instanceof MethodCallExpr helper
                && helper.getScope().isEmpty()
                && helper.getArguments().size() == 1
                && AstPattern.named(helper.getArgument(0), buffer))
            return new EntityMetadataAnalyzer(analyzer).read(helper, source);
        if (!(expression instanceof MethodCallExpr call) || call.getScope().isEmpty())
            throw new Unsupported("Unsupported read expression: " + shortText(expression));
        if (AstPattern.calls(call, "byName", 2)
                && call.getScope().orElse(null) instanceof FieldAccessExpr field
                && field.getNameAsString().equals("CODEC")) {
            return namedEnum(call, field, buffer, source);
        }
        if (AstPattern.calls(call, "decode", 1) && AstPattern.named(call.getArgument(0), buffer))
            return analyzer.codec(call.getScope().get(), source);
        if (!AstPattern.named(call.getScope().get(), buffer)
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof MethodCallExpr nested
                && nested.getScope()
                        .filter(scope -> AstPattern.named(scope, buffer))
                        .isPresent()) {
            return new EnumCodecAnalyzer(analyzer).switchCodec(call, read(call.getArgument(0), buffer, source), source);
        }
        if (!AstPattern.named(call.getScope().get(), buffer)
                || !call.getNameAsString().startsWith("read"))
            throw new Unsupported("Read invokes a helper or transform: " + shortText(call));
        String operation = call.getNameAsString();

        if (operation.equals("readById")
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof FieldAccessExpr lookup) {
            var target = index.source(lookup.getScope().toString(), source);
            if (!(target.declaration() instanceof EnumDeclaration))
                throw new Unsupported("ID reader is not a declared enum map");
            var initializer = target.initializer(lookup.getNameAsString());
            if (!(initializer instanceof MethodCallExpr factory)
                    || factory.getArguments().isEmpty()) throw new Unsupported("Unknown enum ID factory");
            return new EnumCodecAnalyzer(analyzer)
                    .idMapper(
                            new MethodCallExpr(new NameExpr("ByteBufCodecs"), "idMapper")
                                    .addArgument(new NameExpr(lookup.getNameAsString()))
                                    .addArgument(factory.getArgument(0).clone()),
                            target);
        }
        if (operation.equals("readEnum")
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof ClassExpr type) {
            return EnumDiscriminator.resolve(analyzer, index.resolve(type.getTypeAsString(), source))
                    .wire();
        }
        return operation(call, source);
    }

    Field field(
            String name,
            String type,
            Expression reader,
            String input,
            MethodCallExpr writer,
            String output,
            SourceIndex.Source source) {
        return pair(name, type, read(reader, input, source), writer, output, source);
    }

    Field pair(
            String name, String type, Wire decoded, MethodCallExpr writer, String output, SourceIndex.Source source) {
        var encoded = write(writer, output, name, decoded, source);
        if (!decoded.type().equals(encoded.type()) || !decoded.kind().equals(encoded.kind()))
            throw new Unsupported("Reader/writer wire types differ for " + name);
        return new Field(name, type, decoded, encoded);
    }

    Wire write(MethodCallExpr call, String buffer, String field, Wire read, SourceIndex.Source source) {
        if (read.kind().is(WireShape.Kind.METADATA)
                && new EntityMetadataAnalyzer(analyzer).writes(call, buffer, field, source)) return read;
        if (call.getScope().map(Object::toString).orElse("").equals(buffer)
                && AstPattern.calls(call, "writeById", 2)
                && directField(call.getArgument(1)).equals(field)
                && read.kind().is(WireShape.Kind.ENUM)) {
            return enumWriter(call, read);
        }
        if (call.getScope().isEmpty()) throw new Unsupported("Unscoped write");
        if (AstPattern.calls(call, "write", 1)
                && AstPattern.named(call.getArgument(0), buffer)
                && directField(call.getScope().get()).equals(field)
                && read.kind().is(WireShape.Kind.MODEL)) return read;
        if (AstPattern.calls(call, "encode", 2)
                && AstPattern.named(call.getArgument(0), buffer)
                && directField(call.getArgument(1)).equals(field))
            return analyzer.codec(call.getScope().get(), source);
        if (read.kind().is(WireShape.Kind.ENUM_STRING)
                && AstPattern.named(call.getScope().get(), buffer)
                && call.getNameAsString().equals("writeUtf")
                && call.getArguments().size() >= 1
                && call.getArgument(0) instanceof MethodCallExpr name
                && AstPattern.calls(name, "getSerializedName", 0)
                && name.getScope().isPresent()
                && directField(name.getScope().get()).equals(field)) return read;
        if (read.kind().is(WireShape.Kind.ENUM_SWITCH)
                && AstPattern.named(call.getScope().get(), buffer)
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof MethodCallExpr accessor
                && accessor.getArguments().isEmpty()
                && accessor.getScope().isPresent()
                && directField(accessor.getScope().get()).equals(field)) {
            String[] parts = read.shape().split(":");
            var wire = METHODS.get(call.getNameAsString());
            if (call.getNameAsString().startsWith("write")
                    && accessor.getNameAsString().equals(parts[2])
                    && wire != null
                    && wire.shape().equals(parts[3])) return read;
            throw new Unsupported("Enum ID reader/writer mapping differs");
        }
        if (!AstPattern.named(call.getScope().get(), buffer)
                || !call.getNameAsString().startsWith("write")
                || call.getArguments().isEmpty()
                || !directField(call.getArgument(0)).equals(field))
            throw new Unsupported("Writer does not serialize the matching field directly: " + shortText(call));

        if (call.getNameAsString().equals("writeEnum")
                && call.getArguments().size() == 1
                && read.kind().is(WireShape.Kind.ENUM)) return read;
        var encoded = operation(call, source);
        return encoded.shape().equals(PHYSICAL.get(read.shape())) ? read : encoded;
    }

    private Wire enumWriter(MethodCallExpr call, Wire read) {
        var target = index.source(read.kind().reference(WireShape.Kind.ENUM));
        if (!(call.getArgument(0) instanceof MethodReferenceExpr))
            throw new Unsupported("Enum ID writer is not a direct accessor");
        var lookup = target.declaration().getFields().stream()
                .flatMap(f -> f.getVariables().stream())
                .filter(v -> v.getTypeAsString().startsWith("IntFunction<"))
                .toList();
        if (lookup.size() != 1) throw new Unsupported("Ambiguous enum ID lookup");
        return new EnumCodecAnalyzer(analyzer)
                .idMapper(
                        new MethodCallExpr(new NameExpr("ByteBufCodecs"), "idMapper")
                                .addArgument(new NameExpr(lookup.getFirst().getNameAsString()))
                                .addArgument(call.getArgument(0).clone()),
                        target);
    }

    private static final AstPattern READ_VECTOR =
            AstPattern.expression("new $Vector($in.readDouble(), $in.readDouble(), $in.readDouble())");
    private static final AstPattern WRITE_VECTOR = AstPattern.statement("""
            {
                $out.writeDouble($pos.x());
                $out.writeDouble($pos.y());
                $out.writeDouble($pos.z());
            }
            """);

    private Wire function(Expression expression, SourceIndex.Source source, boolean writing) {
        if (expression instanceof LambdaExpr) {
            if (writing && WRITE_VECTOR.matchLambda(expression, "out", "pos").isPresent()) return VECTOR;
            if (!writing
                    && READ_VECTOR
                            .matchLambda(expression, "in")
                            .filter(v -> v.resolvesTo("Vector", "net.minecraft.world.phys.Vec3", index, source))
                            .isPresent()) return VECTOR;
        }
        if (expression instanceof MethodReferenceExpr ref) {
            String owner = ref.getScope().toString(), method = ref.getIdentifier();
            if (method.equals(writing ? "write" : "new") && !CodecMethods.buffer(owner))
                return modelWire(analyzer.model(index.resolve(owner, source)));
            String prefix = writing ? "write" : "read";
            if (CodecMethods.buffer(owner) && method.startsWith(prefix)) {
                var wire = METHODS.get(method);
                if (wire != null) return wire;
                throw new Unsupported("Unknown buffer operation: " + method);
            }
        }
        return analyzer.codec(expression, source);
    }

    private Wire namedEnum(MethodCallExpr call, FieldAccessExpr field, String buffer, SourceIndex.Source source) {
        var enumeration = index.source(field.getScope().toString(), source);
        Wire underlying = read(call.getArgument(0), buffer, source);
        if (!underlying.shape().equals("UTF8") || !(enumeration.declaration() instanceof EnumDeclaration entries))
            throw new Unsupported("Named enum reader does not use a string codec");
        var declaration = enumeration.initializer("CODEC");
        if (!(declaration instanceof MethodCallExpr factory)
                || !factory.getScope().map(Object::toString).orElse("").equals("StringRepresentable")
                || !factory.getNameAsString().equals("fromEnum")
                || factory.getArguments().size() != 1
                || !(factory.getArgument(0) instanceof MethodReferenceExpr values)
                || !values.getIdentifier().equals("values")
                || !index.resolve(values.getScope().toString(), enumeration).equals(enumeration.name()))
            throw new Unsupported("Enum codec is not StringRepresentable.fromEnum of its own constants");
        String nameField = analyzer.constructors.getterField(
                new MethodReferenceExpr(
                        new com.github.javaparser.ast.expr.TypeExpr(StaticJavaParser.parseType(enumeration.name())),
                        null,
                        "getSerializedName"),
                enumeration);
        List<Expression> names = new ArrayList<>();
        for (var constant : entries.getEntries()) {
            Expression name = ObjectProjection.enumField(entries, constant, nameField);
            if (!(name instanceof StringLiteralExpr)) throw new Unsupported("Enum name is not a literal");
            names.add(name);
        }
        if (!(call.getArgument(1) instanceof FieldAccessExpr fallback)
                || !index.resolve(fallback.getScope().toString(), source).equals(enumeration.name())
                || entries.getEntries().stream()
                        .noneMatch(e -> e.getNameAsString().equals(fallback.getNameAsString())))
            throw new Unsupported("Named enum fallback is not a constant of its type");
        Model model = analyzer.model(enumeration.name());
        return new Wire(
                model.generatedName(),
                CodecAst.factory(
                        "enumNames",
                        CodecAst.values(model.generatedName()),
                        CodecAst.array("String", names),
                        underlying.codec(),
                        JavaAst.field(JavaAst.qualified(model.generatedName()), fallback.getNameAsString())),
                new WireShape.Reference(WireShape.Kind.ENUM_STRING, enumeration.name()));
    }
}
