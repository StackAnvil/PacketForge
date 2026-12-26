package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.boxed;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.stackanvil.packetforge.generator.minecraft.TextWire;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves Java value types and constructor getters to their wire codecs. */
final class ImperativeTypes {
    private final ImperativeContext context;
    private final Analyzer analyzer;
    private final SourceIndex.Source source;

    ImperativeTypes(ImperativeContext context) {
        this.context = context;
        this.analyzer = context.analyzer;
        this.source = context.source;
    }

    void collectTypes() {
        collectTypes(source, new HashSet<>());
    }

    private void collectTypes(SourceIndex.Source target, Set<String> visited) {
        if (!visited.add(target.name())) return;
        if (target.declaration() instanceof ClassOrInterfaceDeclaration clazz)
            for (var parent : clazz.getExtendedTypes())
                collectTypes(analyzer.index.source(analyzer.index.resolve(parent.getNameWithScope(), target)), visited);
        if (target.declaration() instanceof RecordDeclaration record)
            for (var parameter : record.getParameters())
                context.originalTypes.put(parameter.getNameAsString(), parameter.getTypeAsString());
        for (var declaration : target.declaration().getFields())
            if (!declaration.isStatic())
                for (var variable : declaration.getVariables())
                    context.originalTypes.put(variable.getNameAsString(), variable.getTypeAsString());
    }

    void registerLocals(BlockStmt decode, BlockStmt encode) {
        for (var variable : decode.findAll(VariableDeclarator.class))
            context.localTypes.put(variable.getNameAsString(), variable.getTypeAsString());
        for (var variable : encode.findAll(VariableDeclarator.class))
            context.localTypes.put(variable.getNameAsString(), variable.getTypeAsString());
    }

    String expressionType(Expression expression) {
        if (expression instanceof NameExpr name) return context.localTypes.get(name.getNameAsString());
        if (expression instanceof FieldAccessExpr field && field.getScope() instanceof ThisExpr)
            return context.originalTypes.get(field.getNameAsString());
        if (expression instanceof ObjectCreationExpr created) return created.getTypeAsString();
        if (expression instanceof CastExpr cast) return cast.getTypeAsString();
        if (expression instanceof IntegerLiteralExpr
                || expression instanceof BinaryExpr binary
                        && !Set.of(BinaryExpr.Operator.EQUALS, BinaryExpr.Operator.NOT_EQUALS)
                                .contains(binary.getOperator())) return "int";
        if (expression instanceof BooleanLiteralExpr) return "boolean";
        if (expression instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("get")
                    && call.getArguments().isEmpty()
                    && call.getScope().isPresent()) {
                String receiver = expressionType(call.getScope().get());
                if (receiver != null && receiver.startsWith("Optional<"))
                    return receiver.substring(9, receiver.length() - 1);
            }
            try {
                var target = helperOwner(call.getScope().map(Object::toString).orElse(""), call.getNameAsString());
                var methods = target.declaration().getMethodsByName(call.getNameAsString()).stream()
                        .filter(m ->
                                m.getParameters().size() == call.getArguments().size())
                        .toList();
                if (methods.size() == 1) return methods.getFirst().getTypeAsString();
            } catch (Unsupported ignored) {
            }
        }
        return null;
    }

    Field optionalMapping(MethodCallExpr call) {
        if (!call.getNameAsString().equals("map")
                || call.getArguments().size() != 1
                || !(call.getArgument(0) instanceof MethodReferenceExpr reference)
                || call.getScope().isEmpty())
            throw new Unsupported("Optional projection is not a direct getter reference");
        String type = expressionType(call.getScope().get());
        if (type == null || !type.startsWith("Optional<"))
            throw new Unsupported("Optional projection receiver has no known value type");
        Wire value = valueType(type.substring(9, type.length() - 1));
        if (!value.kind().is(WireShape.Kind.MODEL))
            throw new Unsupported("Optional projection does not reference a wire record");
        var model = analyzer.models.get(value.kind().reference(WireShape.Kind.MODEL));
        var target = analyzer.index.source(
                analyzer.index.resolve(reference.getScope().toString(), source));
        var concrete = analyzer.index.source(model.originalName().split("#", 2)[0]);
        if (!inherits(concrete, target.name(), new HashSet<>()))
            throw new Unsupported("Optional getter belongs to another value type");
        var concreteGetter = reference.clone().setScope(new TypeExpr(StaticJavaParser.parseType(concrete.name())));
        String field = analyzer.getterField(concreteGetter, concrete);
        var fields = model.fields().stream().filter(f -> f.name().equals(field)).toList();
        if (fields.size() != 1) throw new Unsupported("Optional projection does not select a wire field");
        return fields.getFirst();
    }

    private boolean inherits(SourceIndex.Source value, String parent, Set<String> visited) {
        if (value.name().equals(parent)) return true;
        if (!visited.add(value.name())) return false;
        List<ClassOrInterfaceType> parents = new ArrayList<>();
        if (value.declaration() instanceof RecordDeclaration record) parents.addAll(record.getImplementedTypes());
        if (value.declaration() instanceof ClassOrInterfaceDeclaration clazz) {
            parents.addAll(clazz.getImplementedTypes());
            parents.addAll(clazz.getExtendedTypes());
        }
        for (var type : parents)
            if (inherits(
                    analyzer.index.source(analyzer.index.resolve(type.getNameWithScope(), value)), parent, visited))
                return true;
        return false;
    }

    Wire valueType(String name) {
        name = name.replaceAll("@[A-Za-z0-9_.]+(?:\\([^)]*\\))?\\s*", "").strip();
        Wire simple = simpleValueType(name);
        if (simple != null) return simple;
        if (name.endsWith("[]")) {
            Wire component = valueType(name.substring(0, name.length() - 2));
            return new Wire(component.type() + "[]", null, "program-array<" + component.shape() + ">");
        }
        Wire vector = vectorValueType(name);
        if (vector != null) return vector;
        Wire generic = genericValueType(name);
        if (generic != null) return generic;
        return namedValueType(name);
    }

    private Wire simpleValueType(String name) {
        return switch (name) {
            case "boolean" -> new Wire("boolean", JavaAst.qualified("WireCodecs.BOOL"), "BOOL");
            case "byte" -> new Wire("byte", JavaAst.qualified("WireCodecs.BYTE"), "BYTE");
            case "short" -> new Wire("short", JavaAst.qualified("WireCodecs.SHORT"), "SHORT");
            case "int" -> new Wire("int", JavaAst.qualified("WireCodecs.INT"), "INT");
            case "long" -> new Wire("long", JavaAst.qualified("WireCodecs.LONG"), "LONG");
            case "float" -> new Wire("float", JavaAst.qualified("WireCodecs.FLOAT"), "FLOAT");
            case "double" -> new Wire("double", JavaAst.qualified("WireCodecs.DOUBLE"), "DOUBLE");
            case "String" -> new Wire("String", JavaAst.qualified("WireCodecs.STRING"), "UTF8");
            case "Identifier" ->
                new Wire("net.kyori.adventure.key.Key", JavaAst.qualified("WireCodecs.IDENTIFIER"), "IDENTIFIER");
            case "BlockPos" ->
                new Wire(
                        "org.stackanvil.packetforge.commons.BlockPosition",
                        JavaAst.qualified("WireCodecs.BLOCK_POSITION"),
                        "BLOCK_POSITION");
            case "CompoundTag" ->
                new Wire(
                        "org.stackanvil.packetforge.commons.NbtTag.Compound",
                        JavaAst.qualified("NbtCodecs.NULLABLE_COMPOUND"),
                        "NBT_COMPOUND_NULLABLE");
            case "Component" -> TextWire.component(false);
            case "Tag" ->
                new Wire("org.stackanvil.packetforge.commons.NbtTag", JavaAst.qualified("NbtCodecs.TAG"), "NBT");
            case "UUID" -> new Wire("java.util.UUID", JavaAst.qualified("WireCodecs.UUID_CODEC"), "UUID_CODEC");
            case "byte[]" -> new Wire("byte[]", CodecAst.factory("byteArray", CodecAst.unbounded()), "byteArray");
            case "VecDelta" -> new MovementDeltaAnalyzer(analyzer).value();
            case "BlockState" -> new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "REGISTRY_BLOCK_STATE");
            default -> null;
        };
    }

    private Wire vectorValueType(String name) {
        return switch (name) {
            case "ChunkPos" ->
                new Wire(
                        "org.stackanvil.packetforge.commons.ChunkPosition",
                        JavaAst.qualified("WireCodecs.CHUNK_POSITION"),
                        "CHUNK_POSITION");
            case "Vec3i" ->
                new Wire(
                        "org.stackanvil.packetforge.commons.IntVector3",
                        JavaAst.qualified("VectorCodecs.INT"),
                        "VECTOR3I");
            case "Vec3" ->
                new Wire(
                        "org.stackanvil.packetforge.commons.Vector3",
                        JavaAst.qualified("VectorCodecs.DOUBLE"),
                        "VECTOR3");
            default -> null;
        };
    }

    private Wire genericValueType(String name) {
        var parsed = StaticJavaParser.parseType(name);
        if (!parsed.isClassOrInterfaceType()
                || parsed.asClassOrInterfaceType().getTypeArguments().isEmpty()) return null;
        String raw = parsed.asClassOrInterfaceType().getNameAsString();
        var arguments = parsed.asClassOrInterfaceType().getTypeArguments().get();
        if (Set.of("Optional", "List", "Set", "Collection", "ArrayList", "HashSet")
                        .contains(raw)
                && arguments.size() == 1)
            return collectionType(raw, arguments.get(0).asString());
        if (raw.equals("Pair") && arguments.size() == 2) return pairType(arguments.get(0), arguments.get(1));
        if (raw.equals("Holder") && arguments.size() == 1)
            return valueType(arguments.get(0).asString());
        if (raw.equals("ResourceKey"))
            return new Wire("net.kyori.adventure.key.Key", JavaAst.qualified("WireCodecs.IDENTIFIER"), "IDENTIFIER");
        return null;
    }

    private Wire collectionType(String raw, String innerName) {
        Wire inner = valueType(innerName);
        String kind = raw.equals("Optional") ? "optional" : raw.contains("Set") ? "set" : "list";
        String javaType = kind.equals("optional") ? "Optional" : kind.equals("set") ? "Set" : "List";
        return new Wire(
                "java.util." + javaType + "<" + boxed(inner.type()) + ">",
                inner.codec() == null ? null : CodecAst.container(kind, inner.codec(), "Integer.MAX_VALUE"),
                new WireShape.Container(kind, List.of(inner.kind())));
    }

    private Wire pairType(Type firstType, Type secondType) {
        Wire first = valueType(firstType.asString()), second = valueType(secondType.asString());
        return new Wire(
                "org.stackanvil.packetforge.commons.Pair<" + boxed(first.type()) + ", " + boxed(second.type()) + ">",
                null,
                "program-pair<" + first.shape() + "," + second.shape() + ">");
    }

    private Wire namedValueType(String name) {
        var target = analyzer.index.source(analyzer.index.resolve(name, source));
        if (target.declaration() instanceof EnumDeclaration) {
            Model enumeration = analyzer.model(target.name());
            return new Wire(
                    enumeration.generatedName(),
                    JavaAst.staticCall("WireCodecs", "enumOrdinal", CodecAst.values(enumeration.generatedName())),
                    new WireShape.Reference(WireShape.Kind.ENUM, enumeration.originalName()));
        }
        try {
            return analyzer.codec(new FieldAccessExpr(new NameExpr(target.name()), "STREAM_CODEC"), target);
        } catch (Unsupported codecMissing) {
            return modelWire(analyzer.model(target.name()));
        }
    }

    SourceIndex.Source helperOwner(String scope, String method) {
        if (!scope.isEmpty()) return analyzer.index.source(analyzer.index.resolve(scope, source));
        SourceIndex.Source target = source;
        while (true) {
            if (!target.declaration().getMethodsByName(method).isEmpty()) return target;
            if (target.declaration() instanceof ClassOrInterfaceDeclaration clazz
                    && clazz.getExtendedTypes().size() == 1) {
                var parent = analyzer.index.source(
                        analyzer.index.resolve(clazz.getExtendedTypes().get(0).getNameWithScope(), target));
                if (!parent.declaration().getMethodsByName(method).isEmpty()) return parent;
            }
            int dot = target.name().lastIndexOf('.');
            if (dot < 0) break;
            String enclosing = target.name().substring(0, dot);
            if (enclosing.equals(target.unit()
                    .getPackageDeclaration()
                    .orElseThrow(() -> new Unsupported("Incomplete serialization declaration"))
                    .getNameAsString())) break;
            target = analyzer.index.source(enclosing);
        }
        throw new Unsupported("Unknown imperative helper: " + method);
    }

    Wire fieldWire(Expression expression) {
        if (expression instanceof FieldAccessExpr field
                && (field.getScope() instanceof ThisExpr || AstPattern.named(field.getScope(), context.valueName))
                && context.fields.containsKey(field.getNameAsString()))
            return context.fields.get(field.getNameAsString());
        throw new Unsupported("Not a known imperative field: " + expression);
    }
}
