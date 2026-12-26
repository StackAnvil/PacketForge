package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.CodecMethods.buffer;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.visitor.ModifierVisitor;
import com.github.javaparser.ast.visitor.Visitable;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.TypeRef;

/** Rewrites imperative Java buffer operations into standalone wire codec calls. */
final class MinecraftJavaAdapter extends ModifierVisitor<Void> {
    private final ImperativeContext context;
    private final Analyzer analyzer;
    private final SourceIndex.Source source;
    private final ImperativeTypes types;
    private final ObjectProjection projection;
    private final String buffer;
    private final boolean encode;

    MinecraftJavaAdapter(ImperativeContext context, ImperativeTypes types, String buffer, boolean encode) {
        this.context = context;
        this.analyzer = context.analyzer;
        this.source = context.source;
        this.types = types;
        this.projection = new ObjectProjection(analyzer, source, types);
        this.buffer = buffer;
        this.encode = encode;
    }

    void prepare(Statement statement) {
        statement.accept(this, null);
        String target = encode ? "output" : "input";
        if (!buffer.equals(target))
            statement
                    .findAll(NameExpr.class, n -> n.getNameAsString().equals(buffer))
                    .forEach(n -> n.setName(target));
    }

    private Expression lower(Expression expression) {
        return (Expression) expression.accept(this, null);
    }

    private Expression[] arguments(MethodCallExpr call) {
        return call.getArguments().stream().map(this::lower).toArray(Expression[]::new);
    }

    @Override
    public Visitable visit(MethodCallExpr call, Void ignored) {
        String scope = call.getScope().map(Object::toString).orElse("");
        String method = call.getNameAsString();
        int n = call.getArguments().size();
        if (scope.equals(buffer)) return bufferCall(call, method);
        if (n > 0 && AstPattern.named(call.getArgument(0), buffer)) {
            if (method.equals(encode ? "encode" : "decode") && n == (encode ? 2 : 1))
                return transfer(
                        analyzer.codec(
                                call.getScope().orElseThrow(() -> new Unsupported("Missing codec receiver")), source),
                        call);
            if (Set.of("VarInt", "VarLong").contains(scope)
                    && method.equals(encode ? "write" : "read")
                    && n == (encode ? 2 : 1)) return primitive(BufferOperations.scalar(scope), call, 1);
            if (scope.equals("VecDelta") && n == 2 && method.equals(encode ? "write" : "read")) {
                new MovementDeltaAnalyzer(analyzer).value();
                return context.bindings.movement(buffer, encode, lower(call.getArgument(1)));
            }
        }
        if (encode && scope.equals(context.valueName) && n == 0 && context.fields.containsKey(method))
            return JavaAst.call(JavaAst.name("value"), method);
        if (scope.equals("Lists") && AstPattern.calls(call, "newArrayList", 0))
            return JavaAst.object("java.util.ArrayList<>");
        if (scope.equals("Pair") && AstPattern.calls(call, "of", 2))
            return JavaAst.object("org.stackanvil.packetforge.commons.Pair<>", arguments(call));
        if (Set.of("Optional", "List", "Set", "Map").contains(scope)
                && Set.of("of", "empty", "ofNullable", "copyOf").contains(method))
            return JavaAst.call(new NameExpr("java.util." + scope), method, arguments(call));
        if (Set.of("Mth", "Math").contains(scope)
                && Set.of("clamp", "abs", "min", "max").contains(method))
            return JavaAst.call(JavaAst.name("Math"), method, arguments(call));
        Expression specialized = switch (method) {
            case "get" -> enumValues(call);
            case "map" -> optionalProjection(call);
            case "ifPresent" -> optionalWriter(call);
            case "byId", "getId" -> blockState(call, scope, method);
            case "ordinal" -> ordinal(call);
            default -> null;
        };
        if (specialized != null) return specialized;
        var accessor = accessorCall(call, method);
        return accessor != null ? accessor : helperCall(call, scope, method);
    }

    private Expression bufferCall(MethodCallExpr call, String method) {
        if (AstPattern.calls(call, encode ? "writeBytes" : "readBytes", 1)) {
            context.bindings.operations.add("FIXED_BYTES");
            if (!encode)
                return JavaAst.staticCall("WireCodecs", "readFixedInto", JavaAst.name(buffer), call.getArgument(0));
            var value = lower(call.getArgument(0));
            var length = JavaAst.field(JavaAst.enclosed(value), "length");
            return JavaAst.call(
                    JavaAst.staticCall("WireCodecs", "fixedBytes", length), "encode", JavaAst.name(buffer), value);
        }
        if (!encode && method.startsWith("read"))
            return primitive(analyzer.buffers.read(call, buffer, source), call, 0);
        if (encode && method.startsWith("write") && !call.getArguments().isEmpty())
            return primitive(analyzer.buffers.directWrite(call, buffer, context, types), call, 0);
        throw new Unsupported("Unsupported imperative buffer operation: " + call);
    }

    private Expression blockState(MethodCallExpr call, String scope, String method) {
        if (call.getArguments().size() != 1) return null;
        if (method.equals("byId")) {
            if (!(call.getScope().orElse(null) instanceof FieldAccessExpr registry)
                    || !registry.getNameAsString().equals("BLOCK_STATE_REGISTRY")) return null;
            scope = registry.getScope().toString();
        }
        if (!analyzer.index.resolve(scope, source).equals("net.minecraft.world.level.block.Block")) return null;
        context.bindings.operations.add("REGISTRY_BLOCK_STATE");
        return lower(call.getArgument(0));
    }

    private Expression transfer(Wire wire, MethodCallExpr call) {
        return encode ? encode(wire, lower(call.getArgument(1))) : decode(wire);
    }

    private Expression primitive(Wire wire, MethodCallExpr call, int index) {
        var binding = new JavaFlowEmitter.Binding(wire);
        return encode ? encode(wire, binding.coerce(lower(call.getArgument(index)))) : binding.decoded(decode(wire));
    }

    private Expression ordinal(MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) return null;
        var receiver = call.getScope().get();
        String type = types.expressionType(receiver);
        Wire wire = type == null ? types.fieldWire(receiver) : types.valueType(type);
        if (!wire.kind().is(WireShape.Kind.ENUM)) throw new Unsupported("Ordinal receiver is not an enum");
        return JavaAst.call(lower(receiver), "ordinal");
    }

    private Expression enumValues(MethodCallExpr original) {
        if (original.getArguments().size() != 1
                || !(original.getScope().orElse(null) instanceof FieldAccessExpr values)
                || !values.getNameAsString().equals("VALUES")) return null;
        var owner = analyzer.index.source(values.getScope().toString(), source);
        if (!(owner.declaration() instanceof EnumDeclaration)) throw new Unsupported("Indexed values are not an enum");
        var initializer = owner.findInitializer("VALUES").orElseThrow(() -> new Unsupported("Enum has no values list"));
        if (!initializer.toString().equals("List.of(values())"))
            throw new Unsupported("Enum values list changes its order");
        Expression valuesMethod =
                JavaAst.call(JavaAst.qualified(analyzer.model(owner.name()).generatedName()), "values");
        return JavaAst.arrayAccess(
                valuesMethod, (Expression) original.getArgument(0).accept(this, null));
    }

    private Expression optionalProjection(MethodCallExpr call) {
        if (call.getArguments().size() != 1 || !(call.getArgument(0) instanceof MethodReferenceExpr)) return null;
        Field projected = types.optionalMapping(call);
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        call.setArgument(
                0,
                JavaAst.lambda(
                        "$packetforge_mapped_value",
                        JavaAst.call(JavaAst.name("$packetforge_mapped_value"), projected.name())));
        return call;
    }

    private Expression optionalWriter(MethodCallExpr call) {
        if (call.getArguments().size() != 1
                || !(call.getArgument(0) instanceof MethodReferenceExpr reference)
                || !AstPattern.named(reference.getScope(), buffer)
                || !reference.getIdentifier().startsWith("write")
                || !encode
                || !(call.getScope().orElse(null) instanceof MethodCallExpr mapped)) return null;
        Field projected = types.optionalMapping(mapped);
        Wire wire = analyzer.buffers.read(
                new MethodCallExpr(
                        new NameExpr("input"), reference.getIdentifier().replaceFirst("write", "read")),
                "input",
                source);
        if (!wire.type().equals(projected.read().type()))
            throw new Unsupported("Optional projection writer changes its value type");
        call.setScope((Expression) call.getScope().get().accept(this, null));
        call.setArgument(
                0,
                JavaAst.lambda(
                        "$packetforge_optional_value", encode(wire, JavaAst.name("$packetforge_optional_value"))));
        return call;
    }

    private static final Set<String> COLLECTION_METHODS = Set.of(
            "isPresent", "isEmpty", "get", "orElse", "orElseThrow", "size", "add", "put", "contains", "iterator");

    private Expression accessorCall(MethodCallExpr call, String method) {
        if (call.getScope().isEmpty()) return null;
        var receiver = call.getScope().get();
        String type = types.expressionType(receiver);
        if (type == null) return null;
        boolean noArgs = call.getArguments().isEmpty();
        var parsed = new TypeRef(type).ast();
        if (!parsed.isClassOrInterfaceType()) return null;
        var owner = parsed.asClassOrInterfaceType();
        boolean generic = owner.getTypeArguments().isPresent();
        var target = switch (owner.getNameWithScope()) {
            case "VecDelta" -> noArgs && method.equals("stepCount") ? method : null;
            case "Vec3", "ChunkPos" -> noArgs && Set.of("x", "y", "z").contains(method) ? method : null;
            case "BlockPos", "Vec3i" ->
                noArgs && Set.of("getX", "getY", "getZ").contains(method)
                        ? method.substring(3).toLowerCase(Locale.ROOT)
                        : null;
            case "Pair" ->
                noArgs && generic
                        ? Map.of("getFirst", "first", "getSecond", "second").get(method)
                        : null;
            case "Optional", "List", "Set", "Map", "ArrayList", "HashSet", "Collection" ->
                generic && COLLECTION_METHODS.contains(method) ? method : null;
            default -> null;
        };
        if (target == null) return null;
        return JavaAst.call(lower(receiver), target, arguments(call));
    }

    private Expression helperCall(MethodCallExpr call, String scope, String method) {
        SourceIndex.Source target = types.helperOwner(scope, method);
        var candidates = target.declaration().getMethodsByName(method).stream()
                .filter(m -> m.isStatic()
                        && m.getParameters().size() == call.getArguments().size())
                .toList();
        if (candidates.size() != 1) throw new Unsupported("Ambiguous imperative helper: " + call);
        var helper = candidates.getFirst();
        if (helper.getParameters().size() == (encode ? 2 : 1)
                && buffer(helper.getParameter(0).getTypeAsString())
                && AstPattern.named(call.getArgument(0), buffer)) {
            String type = encode ? helper.getParameter(1).getTypeAsString() : helper.getTypeAsString();
            if (analyzer.index.resolve(type, target).equals(target.name()))
                return transfer(modelWire(analyzer.model(target.name())), call);
        }
        String key = target.name() + ":" + method;
        String generated = "$helper_" + Integer.toUnsignedString(key.hashCode()) + "_" + method;
        if (!context.bindings.helpers.containsKey(generated)) {
            if ((!helper.getType().isPrimitiveType() && !helper.getType().isVoidType())
                    || helper.getParameters().stream()
                            .anyMatch(p -> !p.getType().isPrimitiveType() && !buffer(p.getTypeAsString())))
                throw new Unsupported("Imperative helper has domain object parameters");
            MethodDeclaration lowered = helper.clone();
            // Register before visiting recursive calls.
            context.bindings.helpers.put(generated, lowered);
            lowered.setName(generated).setPublic(false).setPrivate(true).setProtected(false);
            String helperBuffer = "$noBuffer";
            for (var parameter : lowered.getParameters())
                if (buffer(parameter.getTypeAsString())) {
                    helperBuffer = parameter.getNameAsString();
                    parameter.setType("ByteBuf");
                }
            for (var variable : lowered.findAll(VariableDeclarator.class))
                context.localTypes.put(variable.getNameAsString(), variable.getTypeAsString());
            lowered.getBody()
                    .orElseThrow(() -> new Unsupported("Incomplete serialization declaration"))
                    .accept(new MinecraftJavaAdapter(context, types, helperBuffer, encode), null);
        }
        return new MethodCallExpr(null, generated, new NodeList<>(arguments(call)));
    }

    private Expression decode(Wire wire) {
        return context.bindings.read(wire, buffer);
    }

    private Expression encode(Wire wire, Expression value) {
        return context.bindings.write(wire, buffer, value);
    }

    @Override
    public Visitable visit(FieldAccessExpr field, Void ignored) {
        if (Set.of("Integer", "Long", "Float", "Double")
                        .contains(field.getScope().toString())
                && Set.of("MIN_VALUE", "MAX_VALUE").contains(field.getNameAsString())) return field;
        if (field.getNameAsString().equals("length")) {
            field.setScope((Expression) field.getScope().accept(this, null));
            return field;
        }
        if (field.getScope() instanceof ThisExpr || AstPattern.named(field.getScope(), context.valueName)) {
            if (!context.fields.containsKey(field.getNameAsString()))
                throw new Unsupported("Unknown imperative field: " + field);
            return encode
                    ? JavaAst.call(JavaAst.name("value"), field.getNameAsString())
                    : new NameExpr(ImperativeContext.local(field.getNameAsString()));
        }
        return qualifiedConstant(field);
    }

    private Expression qualifiedConstant(FieldAccessExpr field) {
        var target = analyzer.index.source(field.getScope().toString(), source);
        String name = field.getNameAsString();
        if (target.declaration() instanceof EnumDeclaration enumeration
                && enumeration.getEntries().stream()
                        .anyMatch(c -> c.getNameAsString().equals(name)))
            return JavaAst.qualified(MinecraftNames.generated(target) + "." + name);
        var initializer = target.initializer(name);
        if (initializer.toString().equals("Component.empty()"))
            return JavaAst.staticCall("net.kyori.adventure.text.Component", "empty");
        if (initializer instanceof LiteralExpr) return initializer.clone();
        throw new Unsupported("Unknown imperative constant: " + field);
    }

    @Override
    public Visitable visit(ObjectCreationExpr creation, Void ignored) {
        if (creation.getType().getNameAsString().equals("ArrayList")
                && creation.getArguments().isEmpty()
                && creation.getAnonymousClassBody().isEmpty()) return JavaAst.object("java.util.ArrayList<>");
        if (Set.of("IllegalArgumentException", "IllegalStateException").contains(creation.getTypeAsString())) {
            super.visit(creation, ignored);
            return creation;
        }
        String owner = analyzer.index.resolve(creation.getType().getNameWithScope(), source);
        if (!encode && owner.equals(source.name()))
            return construct(creation, source, context.generatedName, List.copyOf(context.fields.keySet()));
        var mapped = VECTORS.get(owner);
        if (mapped != null) {
            List<String> names = owner.endsWith("ChunkPos") ? List.of("x", "z") : List.of("x", "y", "z");
            if (creation.getArguments().size() != names.size()) throw new Unsupported("Wrong coordinate arity");
            super.visit(creation, ignored);
            context.bindings.components.put(mapped, names);
            return creation.setType(mapped);
        }
        Wire wire = analyzer.codec(new FieldAccessExpr(new NameExpr(owner), "STREAM_CODEC"), source);
        if (!wire.kind().is(WireShape.Kind.MODEL))
            throw new Unsupported("Imperative code constructs a game object: " + creation);
        var model = analyzer.models.get(wire.kind().reference(WireShape.Kind.MODEL));
        var names = model.fields().stream().map(Field::name).toList();
        context.bindings.components.put(model.generatedName(), names);
        return construct(creation, analyzer.index.source(owner), model.generatedName(), names);
    }

    private static final Map<String, String> VECTORS = Map.of(
            "net.minecraft.core.BlockPos", BufferOperations.scalar("BlockPos").type(),
            "net.minecraft.core.Vec3i", "org.stackanvil.packetforge.commons.IntVector3",
            "net.minecraft.world.phys.Vec3", org.stackanvil.packetforge.generator.schema.Wires.VECTOR.type(),
            "net.minecraft.world.level.ChunkPos",
                    BufferOperations.scalar("ChunkPos").type());

    private Expression construct(
            ObjectCreationExpr creation, SourceIndex.Source owner, String type, List<String> fields) {
        var values = projection.fields(owner, creation.getArguments(), new HashSet<>());
        var arguments = new NodeList<Expression>();
        for (String field : fields) {
            var value = values.get(field);
            if (value == null) throw new Unsupported("Constructor does not initialize " + field);
            arguments.add(lower(value));
        }
        return JavaAst.object(type, arguments.toArray(Expression[]::new));
    }

    @Override
    public Visitable visit(CastExpr cast, Void ignored) {
        String originalType = cast.getTypeAsString();
        super.visit(cast, ignored);
        if (!cast.getType().isPrimitiveType())
            cast.setType(JavaAst.type(types.valueType(originalType).type()));
        return cast;
    }

    @Override
    public Visitable visit(ArrayCreationExpr creation, Void ignored) {
        String component = creation.getElementType().asString();
        if (creation.getLevels().size() != 1
                || creation.getLevels().get(0).getDimension().isEmpty())
            throw new Unsupported("Array allocation is not a bounded one-dimensional wire array");
        Expression count = creation.getLevels().get(0).getDimension().get();
        if (!(count instanceof IntegerLiteralExpr literal
                && literal.asNumber().intValue() >= 0
                && literal.asNumber().intValue() <= 65536)) {
            if (encode
                    || !(count instanceof NameExpr name)
                    || !context.boundedArrayCounts.contains(name.getNameAsString()))
                throw new Unsupported("Array allocation count has no proven input-byte bound");
            creation.getLevels()
                    .get(0)
                    .setDimension(JavaAst.staticCall(
                            "WireCodecs", "boundedCount", count, JavaAst.call(JavaAst.name(buffer), "readableBytes")));
        }
        Wire wire = types.valueType(component);
        creation.setElementType(JavaAst.type(wire.type()));
        return creation;
    }

    @Override
    public Visitable visit(VariableDeclarationExpr declaration, Void ignored) {
        super.visit(declaration, ignored);
        for (var variable : declaration.getVariables()) {
            Wire wire = types.valueType(variable.getTypeAsString());
            variable.setType(JavaAst.type(wire.type()));
        }
        return declaration;
    }
}
