package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.directField;
import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.schema.Wires.VECTOR;
import static org.stackanvil.packetforge.generator.schema.Wires.container;
import static org.stackanvil.packetforge.generator.schema.Wires.either;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.schema.Wires.string;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Matches buffer reads and verifies the corresponding writer against the recovered wire shape. */
final class BufferOperations {
    private static final Map<String, Wire> SCALARS = Map.ofEntries(
            Map.entry("Boolean", scalar("boolean", "BOOL")),
            Map.entry("Byte", scalar("byte", "BYTE")),
            Map.entry("UnsignedByte", scalar("int", "UNSIGNED_BYTE")),
            Map.entry("Short", scalar("short", "SHORT")),
            Map.entry("UnsignedShort", scalar("int", "UNSIGNED_SHORT")),
            Map.entry("Int", scalar("int", "INT")),
            Map.entry("Long", scalar("long", "LONG")),
            Map.entry("Float", scalar("float", "FLOAT")),
            Map.entry("Double", scalar("double", "DOUBLE")),
            Map.entry("VarInt", scalar("int", "VAR_INT")),
            Map.entry("ContainerId", scalar("int", "VAR_INT")),
            Map.entry("VarLong", scalar("long", "VAR_LONG")),
            Map.entry("LongArray", scalar("long[]", "LONG_ARRAY")),
            Map.entry("VarIntArray", scalar("int[]", "VAR_INT_ARRAY")),
            Map.entry("ChunkPos", scalar("org.stackanvil.packetforge.commons.ChunkPosition", "CHUNK_POSITION")),
            Map.entry("UUID", scalar("java.util.UUID", "UUID_CODEC")),
            Map.entry("Identifier", scalar("net.kyori.adventure.key.Key", "IDENTIFIER")),
            Map.entry("BlockPos", scalar("org.stackanvil.packetforge.commons.BlockPosition", "BLOCK_POSITION")));

    private static Wire scalar(String type, String constant) {
        return new Wire(type, JavaAst.field(JavaAst.name("WireCodecs"), constant), constant);
    }

    static Wire scalar(String operation) {
        var wire = SCALARS.get(operation);
        if (wire == null) throw new Unsupported("Unknown buffer scalar " + operation);
        return wire;
    }

    private final Analyzer analyzer;
    private final SourceIndex index;

    BufferOperations(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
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
            return new EntityMetadataAnalyzer(analyzer).read(helper, buffer, source);
        if (!(expression instanceof MethodCallExpr call) || call.getScope().isEmpty())
            throw new Unsupported("Unsupported read expression: " + shortText(expression));
        if (call.getNameAsString().equals("byName")
                && call.getArguments().size() == 2
                && call.getScope().orElse(null) instanceof FieldAccessExpr field
                && field.getNameAsString().equals("CODEC")) {
            return namedEnum(call, field, buffer, source);
        }
        if (call.getNameAsString().equals("decode")
                && call.getArguments().size() == 1
                && AstPattern.named(call.getArgument(0), buffer))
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
        String operation = call.getNameAsString().substring(4);
        if (SCALARS.containsKey(operation) && call.getArguments().isEmpty()) return scalar(operation);
        if (Set.of("RegistryKey", "ResourceKey").contains(operation)
                && call.getArguments().isEmpty()) return scalar("Identifier");
        if (operation.equals("Nbt") && call.getArguments().isEmpty())
            return new Wire(
                    "org.stackanvil.packetforge.commons.NbtTag.Compound",
                    JavaAst.qualified("NbtCodecs.NULLABLE_COMPOUND"),
                    "NBT_COMPOUND_NULLABLE");
        if (operation.equals("Utf") && call.getArguments().size() <= 1)
            return string(call.getArguments().isEmpty() ? "32767" : analyzer.integer(call.getArgument(0), source));
        if (operation.equals("ByteArray") && call.getArguments().size() <= 1)
            return new Wire(
                    "byte[]",
                    CodecAst.factory(
                            "byteArray",
                            call.getArguments().isEmpty()
                                    ? CodecAst.unbounded()
                                    : CodecAst.number(analyzer.integer(call.getArgument(0), source))),
                    "byteArray");
        if (operation.equals("ById")
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof FieldAccessExpr lookup) {
            var target = index.source(index.resolve(lookup.getScope().toString(), source));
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
        if (operation.equals("Enum")
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof ClassExpr type) {
            Model enumeration = analyzer.model(index.resolve(type.getTypeAsString(), source));
            if (enumeration.constants().isEmpty()) throw new Unsupported("readEnum target is not an enum");
            return new Wire(
                    enumeration.generatedName(),
                    JavaAst.staticCall("WireCodecs", "enumOrdinal", CodecAst.values(enumeration.generatedName())),
                    new WireShape.Reference(WireShape.Kind.ENUM, enumeration.originalName()));
        }
        if (operation.equals("Either") && call.getArguments().size() == 2)
            return either(readerFunction(call.getArgument(0), source), readerFunction(call.getArgument(1), source));
        if (Set.of("Nullable", "Optional", "List").contains(operation)
                && call.getArguments().size() == 1) {
            Wire inner = readerFunction(call.getArgument(0), source);
            return container(operation.toLowerCase(Locale.ROOT), inner, "Integer.MAX_VALUE");
        }
        throw new Unsupported("Unsupported buffer read: " + shortText(call));
    }

    Wire write(MethodCallExpr call, String buffer, String field, Wire read, SourceIndex.Source source) {
        if (read.kind().is(WireShape.Kind.METADATA)
                && new EntityMetadataAnalyzer(analyzer).writes(call, buffer, field, source)) return read;
        if (call.getScope().map(Object::toString).orElse("").equals(buffer)
                && call.getNameAsString().equals("writeById")
                && call.getArguments().size() == 2
                && directField(call.getArgument(1)).equals(field)
                && read.kind().is(WireShape.Kind.ENUM)) {
            return enumWriter(call, read);
        }
        if (call.getScope().isEmpty()) throw new Unsupported("Unscoped write");
        if (call.getNameAsString().equals("write")
                && call.getArguments().size() == 1
                && AstPattern.named(call.getArgument(0), buffer)
                && directField(call.getScope().get()).equals(field)
                && read.kind().is(WireShape.Kind.MODEL)) return read;
        if (call.getNameAsString().equals("encode")
                && call.getArguments().size() == 2
                && AstPattern.named(call.getArgument(0), buffer)
                && directField(call.getArgument(1)).equals(field))
            return analyzer.codec(call.getScope().get(), source);
        if (read.kind().is(WireShape.Kind.ENUM_STRING)
                && AstPattern.named(call.getScope().get(), buffer)
                && call.getNameAsString().equals("writeUtf")
                && call.getArguments().size() >= 1
                && call.getArgument(0) instanceof MethodCallExpr name
                && name.getNameAsString().equals("getSerializedName")
                && name.getArguments().isEmpty()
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
            String operation = call.getNameAsString().replaceFirst("^write", "");
            if (accessor.getNameAsString().equals(parts[2])
                    && SCALARS.containsKey(operation)
                    && scalar(operation).shape().equals(parts[3])) return read;
            throw new Unsupported("Enum ID reader/writer mapping differs");
        }
        if (!AstPattern.named(call.getScope().get(), buffer)
                || !call.getNameAsString().startsWith("write")
                || call.getArguments().isEmpty()
                || !directField(call.getArgument(0)).equals(field))
            throw new Unsupported("Writer does not serialize the matching field directly: " + shortText(call));
        String operation = call.getNameAsString().substring(5);
        if (SCALARS.containsKey(operation) && call.getArguments().size() == 1) {
            Wire scalar = scalar(operation);
            // Netty writes signed and unsigned values with the same width.
            if (operation.equals("Byte") && read.shape().equals("UNSIGNED_BYTE")) return scalar("UnsignedByte");
            if (operation.equals("Short") && read.shape().equals("UNSIGNED_SHORT")) return scalar("UnsignedShort");
            return scalar;
        }
        if (operation.equals("Utf") && call.getArguments().size() <= 2)
            return string(call.getArguments().size() == 1 ? "32767" : analyzer.integer(call.getArgument(1), source));
        if (operation.equals("ResourceKey") && call.getArguments().size() == 1) return scalar("Identifier");
        if (operation.equals("Nbt") && call.getArguments().size() == 1)
            return new Wire(
                    "org.stackanvil.packetforge.commons.NbtTag.Compound",
                    JavaAst.qualified("NbtCodecs.NULLABLE_COMPOUND"),
                    "NBT_COMPOUND_NULLABLE");
        if (operation.equals("Enum")
                && call.getArguments().size() == 1
                && read.kind().is(WireShape.Kind.ENUM)) return read;
        if (operation.equals("ByteArray") && call.getArguments().size() == 1)
            return new Wire("byte[]", CodecAst.factory("byteArray", CodecAst.unbounded()), "byteArray");
        if (operation.equals("Either") && call.getArguments().size() == 3)
            return either(writerFunction(call.getArgument(1), source), writerFunction(call.getArgument(2), source));
        if (Set.of("Nullable", "Optional", "Collection").contains(operation)
                && call.getArguments().size() == 2) {
            Wire inner = writerFunction(call.getArgument(1), source);
            return container(
                    operation.equals("Collection") ? "list" : operation.toLowerCase(Locale.ROOT),
                    inner,
                    "Integer.MAX_VALUE");
        }
        throw new Unsupported("Unsupported buffer write: " + shortText(call));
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

    private Wire readerFunction(Expression expression, SourceIndex.Source source) {
        var vector = READ_VECTOR.matchLambda(expression, "in");
        if (vector.isPresent() && vector.get().resolvesTo("Vector", "net.minecraft.world.phys.Vec3", index, source))
            return VECTOR;
        if (expression instanceof MethodReferenceExpr reference) {
            String owner = reference.getScope().toString(), method = reference.getIdentifier();
            if (method.equals("new")) return modelWire(analyzer.model(index.resolve(owner, source)));
            if (CodecMethods.buffer(owner) && method.startsWith("read"))
                return read(new MethodCallExpr(new NameExpr("input"), method), "input", source);
        }
        return analyzer.codec(expression, source);
    }

    private Wire writerFunction(Expression expression, SourceIndex.Source source) {
        if (WRITE_VECTOR.matchLambda(expression, "out", "pos").isPresent()) return VECTOR;
        if (expression instanceof MethodReferenceExpr reference) {
            String owner = reference.getScope().toString(), method = reference.getIdentifier();
            if (method.equals("write") && !CodecMethods.buffer(owner))
                return modelWire(analyzer.model(index.resolve(owner, source)));
            if (CodecMethods.buffer(owner) && method.startsWith("write")) {
                String operation = method.substring(5);
                if (SCALARS.containsKey(operation)) return scalar(operation);
                if (operation.equals("Utf")) return string("32767");
            }
        }
        return analyzer.codec(expression, source);
    }

    private Wire namedEnum(MethodCallExpr call, FieldAccessExpr field, String buffer, SourceIndex.Source source) {
        var enumeration = index.source(index.resolve(field.getScope().toString(), source));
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
        String nameField = analyzer.getterField(
                new MethodReferenceExpr(
                        new com.github.javaparser.ast.expr.TypeExpr(StaticJavaParser.parseType(enumeration.name())),
                        null,
                        "getSerializedName"),
                enumeration);
        var constructors = entries.getMembers().stream()
                .filter(m -> m instanceof ConstructorDeclaration)
                .map(m -> (ConstructorDeclaration) m)
                .toList();
        List<Expression> names = new ArrayList<>();
        for (var constant : entries.getEntries()) {
            Expression name = new EnumCodecAnalyzer(analyzer)
                    .constructorField(constructors, constant.getArguments(), nameField, new HashSet<>());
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
