package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.CodecMethods.buffer;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.visitor.ModifierVisitor;
import com.github.javaparser.ast.visitor.Visitable;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Rewrites imperative Java buffer operations into standalone wire codec calls. */
final class ImperativeTranslator extends ModifierVisitor<Void> {
    private final ImperativeContext context;
    private final Analyzer analyzer;
    private final SourceIndex.Source source;
    private final ImperativeTypes types;
    private final ObjectProjection projection;
    private final String buffer;
    private final boolean encode;

    ImperativeTranslator(ImperativeContext context, ImperativeTypes types, String buffer, boolean encode) {
        this.context = context;
        this.analyzer = context.analyzer;
        this.source = context.source;
        this.types = types;
        this.projection = new ObjectProjection(analyzer, source, types);
        this.buffer = buffer;
        this.encode = encode;
    }

    @Override
    public Visitable visit(MethodCallExpr call, Void ignored) {
        MethodCallExpr original = call.clone();
        String scope = original.getScope().map(Object::toString).orElse("");
        String method = original.getNameAsString();
        if (scope.equals(buffer)) return bufferCall(call, original, method);
        Expression rewritten = wireOperation(call, original, scope, method);
        if (rewritten == null) rewritten = dataStructureCall(call, original, scope, method);
        if (rewritten == null) rewritten = accessorCall(call, original, scope, method);
        if (rewritten == null) rewritten = helperCall(call, original, scope, method);
        return rewritten;
    }

    private Expression bufferCall(MethodCallExpr call, MethodCallExpr original, String method) {
        if (method.equals("readBytes") && !encode && call.getArguments().size() == 1) {
            context.reads.add("FIXED_BYTES");
            return JavaAst.staticCall("WireCodecs", "readFixedInto", JavaAst.name(buffer), call.getArgument(0));
        }
        if (method.equals("writeBytes") && encode && call.getArguments().size() == 1) {
            context.writes.add("FIXED_BYTES");
            Expression value = (Expression) call.getArgument(0).accept(this, null);
            Expression length = JavaAst.field(JavaAst.enclosed(value), "length");
            return JavaAst.call(
                    JavaAst.staticCall("WireCodecs", "fixedBytes", length), "encode", JavaAst.name(buffer), value);
        }
        if (!encode && method.startsWith("read")) return bufferRead(original);
        if (encode && method.startsWith("write") && !call.getArguments().isEmpty())
            return bufferWrite(call, original, method);
        throw new Unsupported("Unsupported imperative buffer operation: " + original);
    }

    private Expression bufferRead(MethodCallExpr original) {
        Wire wire = analyzer.read(original, buffer, source);
        context.reads.add(ImperativeContext.physical(wire.shape()));
        Expression value = decode(wire);
        if (Set.of("boolean", "byte", "short", "int", "long", "float", "double").contains(wire.type()))
            value = JavaAst.castEnclosed(wire.type(), value);
        if (original.getNameAsString().equals("readUnsignedByte"))
            value = JavaAst.cast("short", JavaAst.cast("int", JavaAst.enclosed(value)));
        return value;
    }

    private Expression bufferWrite(MethodCallExpr call, MethodCallExpr original, String method) {
        String suffix = method.substring(5);
        Wire wire;
        if (Set.of("Optional", "Nullable", "Collection").contains(suffix)
                && original.getArgument(0) instanceof FieldAccessExpr field
                && field.getScope() instanceof ThisExpr
                && context.fields.containsKey(field.getNameAsString())) {
            wire = analyzer.write(
                    original, buffer, field.getNameAsString(), context.fields.get(field.getNameAsString()), source);
        } else if (suffix.equals("Enum")) {
            wire = types.fieldWire(original.getArgument(0));
            if (!wire.shape().startsWith("enum:")) throw new Unsupported("Imperative enum write is not an enum field");
        } else {
            String readMethod = method.replaceFirst("write", "read");
            MethodCallExpr read = new MethodCallExpr(new NameExpr("input"), readMethod);
            for (int i = 1; i < original.getArguments().size(); i++)
                read.addArgument(original.getArgument(i).clone());
            wire = analyzer.read(read, "input", source);
        }
        context.writes.add(ImperativeContext.physical(wire.shape()));
        Expression argument = (Expression) call.getArgument(0).accept(this, null);
        if (Set.of("boolean", "byte", "short", "int", "long", "float", "double").contains(wire.type()))
            argument = JavaAst.castEnclosed(wire.type(), argument);
        return encode(wire, argument);
    }

    private Expression wireOperation(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        Expression movement = movementDelta(original, scope, method);
        if (movement != null) return movement;
        Expression blockState = blockState(original, scope, method);
        if (blockState != null) return blockState;
        Expression varInt = varInt(call, original, scope, method);
        if (varInt != null) return varInt;
        if (scope.equals(context.valueName)
                && encode
                && call.getArguments().isEmpty()
                && context.fields.containsKey(method)) {
            call.setScope(new NameExpr("value"));
            return call;
        }
        if (method.equals("decode")
                && original.getArguments().size() == 1
                && original.getArgument(0).toString().equals(buffer)
                && !encode) {
            Wire wire = analyzer.codec(
                    original.getScope().orElseThrow(() -> new Unsupported("Incomplete serialization declaration")),
                    source);
            context.reads.add(ImperativeContext.physical(wire.shape()));
            return decode(wire);
        }
        if (method.equals("encode")
                && original.getArguments().size() == 2
                && original.getArgument(0).toString().equals(buffer)
                && encode) {
            Wire wire = analyzer.codec(
                    original.getScope().orElseThrow(() -> new Unsupported("Incomplete serialization declaration")),
                    source);
            context.writes.add(ImperativeContext.physical(wire.shape()));
            Expression value = (Expression) call.getArgument(1).accept(this, null);
            return encode(wire, value);
        }
        return enumOrdinal(call, original, method);
    }

    private Expression movementDelta(MethodCallExpr original, String scope, String method) {
        if (!scope.equals("VecDelta")
                || !Set.of("read", "write").contains(method)
                || original.getArguments().size() != 2
                || !original.getArgument(0).toString().equals(buffer)) return null;
        new MovementDeltaAnalyzer(analyzer).value();
        if (encode && method.equals("write")) context.writes.add("MOVEMENT_DELTA");
        else if (!encode && method.equals("read")) context.reads.add("MOVEMENT_DELTA");
        else throw new Unsupported("Movement-delta helper used in the wrong direction");
        Expression argument = (Expression) original.getArgument(1).accept(this, null);
        return JavaAst.staticCall("MovementCodecs", method, JavaAst.name(buffer), argument);
    }

    private Expression blockState(MethodCallExpr original, String scope, String method) {
        if (method.equals("byId")
                && original.getArguments().size() == 1
                && original.getScope().orElse(null) instanceof FieldAccessExpr registry
                && registry.getNameAsString().equals("BLOCK_STATE_REGISTRY")
                && analyzer.index
                        .resolve(registry.getScope().toString(), source)
                        .equals("net.minecraft.world.level.block.Block")) {
            context.reads.add("REGISTRY_BLOCK_STATE");
            return (Expression) original.getArgument(0).accept(this, null);
        }
        if (method.equals("getId")
                && original.getArguments().size() == 1
                && analyzer.index.resolve(scope, source).equals("net.minecraft.world.level.block.Block")) {
            context.writes.add("REGISTRY_BLOCK_STATE");
            return (Expression) original.getArgument(0).accept(this, null);
        }
        return null;
    }

    private Expression varInt(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        if (Set.of("VarInt", "VarLong").contains(scope)
                && method.equals("read")
                && original.getArguments().size() == 1
                && original.getArgument(0).toString().equals(buffer)
                && !encode)
            return (Expression) new MethodCallExpr(new NameExpr(buffer), "read" + scope).accept(this, null);
        if (Set.of("VarInt", "VarLong").contains(scope)
                && method.equals("write")
                && original.getArguments().size() == 2
                && original.getArgument(0).toString().equals(buffer)
                && encode)
            return (Expression) new MethodCallExpr(
                            new NameExpr(buffer),
                            "write" + scope,
                            new NodeList<>(original.getArgument(1).clone()))
                    .accept(this, null);
        return null;
    }

    private Expression enumOrdinal(MethodCallExpr call, MethodCallExpr original, String method) {
        if (!method.equals("ordinal")
                || !call.getArguments().isEmpty()
                || original.getScope().isEmpty()) return null;
        String type = types.expressionType(original.getScope().get());
        Wire wire = type == null ? types.fieldWire(original.getScope().get()) : types.valueType(type);
        if (!wire.shape().startsWith("enum:")) throw new Unsupported("Ordinal receiver is not an enum");
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        return call;
    }

    private Expression dataStructureCall(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        Expression value = collectionAndPair(call, original, scope, method);
        if (value != null) return value;
        value = enumValues(original, method);
        if (value != null) return value;
        value = optionalProjection(call, original, method);
        if (value != null) return value;
        value = optionalWriter(call, original, method);
        if (value != null) return value;
        value = staticFactory(call, original, scope, method);
        if (value != null) return value;
        return math(call, original, scope, method);
    }

    private Expression collectionAndPair(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        if (scope.equals("Lists")
                && method.equals("newArrayList")
                && original.getArguments().isEmpty()) return JavaAst.object("java.util.ArrayList<>");
        if (scope.equals("Pair")
                && method.equals("of")
                && original.getArguments().size() == 2) {
            Expression a = (Expression) original.getArgument(0).accept(this, null),
                    b = (Expression) original.getArgument(1).accept(this, null);
            return JavaAst.object("org.stackanvil.packetforge.commons.Pair<>", a, b);
        }
        return null;
    }

    private Expression enumValues(MethodCallExpr original, String method) {
        if (!method.equals("get")
                || original.getArguments().size() != 1
                || !(original.getScope().orElse(null) instanceof FieldAccessExpr values)
                || !values.getNameAsString().equals("VALUES")) return null;
        var owner =
                analyzer.index.source(analyzer.index.resolve(values.getScope().toString(), source));
        if (!(owner.declaration() instanceof EnumDeclaration)) throw new Unsupported("Indexed values are not an enum");
        var initializer = owner.declaration()
                .getFieldByName("VALUES")
                .flatMap(f -> f.getVariable(0).getInitializer())
                .orElseThrow(() -> new Unsupported("Enum has no values list"));
        if (!initializer.toString().equals("List.of(values())"))
            throw new Unsupported("Enum values list changes its order");
        Expression valuesMethod =
                JavaAst.call(JavaAst.qualified(analyzer.model(owner.name()).generatedName()), "values");
        return JavaAst.arrayAccess(
                valuesMethod, (Expression) original.getArgument(0).accept(this, null));
    }

    private Expression optionalProjection(MethodCallExpr call, MethodCallExpr original, String method) {
        if (!method.equals("map")
                || call.getArguments().size() != 1
                || !(original.getArgument(0) instanceof MethodReferenceExpr)) return null;
        Field projected = types.optionalMapping(original);
        call.setScope((Expression) original.getScope().orElseThrow().accept(this, null));
        call.setArgument(
                0,
                JavaAst.lambda(
                        "$packetforge_mapped_value",
                        JavaAst.call(JavaAst.name("$packetforge_mapped_value"), projected.name())));
        return call;
    }

    private Expression optionalWriter(MethodCallExpr call, MethodCallExpr original, String method) {
        if (!method.equals("ifPresent")
                || call.getArguments().size() != 1
                || !(original.getArgument(0) instanceof MethodReferenceExpr reference)
                || !reference.getScope().toString().equals(buffer)
                || !reference.getIdentifier().startsWith("write")
                || !encode
                || !(original.getScope().orElse(null) instanceof MethodCallExpr mapped)) return null;
        Field projected = types.optionalMapping(mapped);
        Wire wire = analyzer.read(
                new MethodCallExpr(
                        new NameExpr("input"), reference.getIdentifier().replaceFirst("write", "read")),
                "input",
                source);
        if (!wire.type().equals(projected.read().type()))
            throw new Unsupported("Optional projection writer changes its value type");
        context.writes.add(ImperativeContext.physical(wire.shape()));
        call.setScope((Expression) original.getScope().get().accept(this, null));
        call.setArgument(
                0,
                JavaAst.lambda(
                        "$packetforge_optional_value",
                        JavaAst.call(
                                JavaAst.expression(wire.codec()),
                                "encode",
                                JavaAst.name(buffer),
                                JavaAst.name("$packetforge_optional_value"))));
        return call;
    }

    private Expression staticFactory(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        if (!Set.of("Optional", "List", "Set", "Map").contains(scope)
                || !Set.of("of", "empty", "ofNullable", "copyOf").contains(method)) return null;
        call.setScope(new NameExpr("java.util." + scope));
        for (int i = 0; i < call.getArguments().size(); i++)
            call.setArgument(i, (Expression) call.getArgument(i).accept(this, null));
        return call;
    }

    private Expression math(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        if (!(scope.equals("Mth") || scope.equals("Math"))
                || !Set.of("clamp", "abs", "min", "max").contains(method)) return null;
        call.setScope(new NameExpr("Math"));
        for (int i = 0; i < call.getArguments().size(); i++)
            call.setArgument(i, (Expression) call.getArgument(i).accept(this, null));
        return call;
    }

    private Expression accessorCall(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        String scopeType = types.expressionType(original.getScope().orElse(new NameExpr("$unknown")));
        if (scopeType == null
                && original.getScope().orElse(null) instanceof FieldAccessExpr access
                && access.getScope() instanceof ThisExpr)
            scopeType = context.originalTypes.get(access.getNameAsString());
        Expression value = valueAccessor(call, original, scopeType, method);
        if (value != null) return value;
        value = pairAccessor(call, original, scopeType, method);
        if (value != null) return value;
        value = collectionAccessor(call, original, scopeType, method);
        if (value != null) return value;
        value = coordinateAccessor(call, original, scopeType, method);
        if (value != null) return value;
        return vectorAccessor(call, original, scopeType, method);
    }

    private Expression valueAccessor(MethodCallExpr call, MethodCallExpr original, String scopeType, String method) {
        if (!method.equals("stepCount")
                || scopeType == null
                || !scopeType.equals("VecDelta")
                || !original.getArguments().isEmpty()) return null;
        call.setScope((Expression) original.getScope().orElseThrow().accept(this, null));
        return call;
    }

    private Expression pairAccessor(MethodCallExpr call, MethodCallExpr original, String scopeType, String method) {
        if (scopeType == null
                || !scopeType.startsWith("Pair<")
                || !Set.of("getFirst", "getSecond").contains(method)
                || !original.getArguments().isEmpty()) return null;
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        call.setName(method.equals("getFirst") ? "first" : "second");
        return call;
    }

    private Expression collectionAccessor(
            MethodCallExpr call, MethodCallExpr original, String scopeType, String method) {
        if (scopeType == null
                || !Set.of(
                                "isPresent",
                                "isEmpty",
                                "get",
                                "orElse",
                                "orElseThrow",
                                "size",
                                "add",
                                "put",
                                "contains",
                                "iterator")
                        .contains(method)
                || !scopeType.matches("(?:Optional|List|Set|Map|ArrayList|HashSet|Collection)<.*")) return null;
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        for (int i = 0; i < call.getArguments().size(); i++)
            call.setArgument(i, (Expression) call.getArgument(i).accept(this, null));
        return call;
    }

    private Expression coordinateAccessor(
            MethodCallExpr call, MethodCallExpr original, String scopeType, String method) {
        if (!Set.of("getX", "getY", "getZ").contains(method)
                || !original.getArguments().isEmpty()
                || !Set.of("BlockPos", "Vec3i").contains(scopeType == null ? "" : scopeType)) return null;
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        call.setName(method.substring(3).toLowerCase(Locale.ROOT));
        return call;
    }

    private Expression vectorAccessor(MethodCallExpr call, MethodCallExpr original, String scopeType, String method) {
        if (!Set.of("x", "y", "z").contains(method)
                || !original.getArguments().isEmpty()
                || scopeType == null
                || !Set.of("Vec3", "ChunkPos").contains(scopeType)) return null;
        call.setScope((Expression) call.getScope().orElseThrow().accept(this, null));
        return call;
    }

    private Expression helperCall(MethodCallExpr call, MethodCallExpr original, String scope, String method) {
        SourceIndex.Source target = types.helperOwner(scope, method);
        var candidates = target.declaration().getMethodsByName(method).stream()
                .filter(m -> m.isStatic()
                        && m.getParameters().size() == original.getArguments().size())
                .toList();
        if (candidates.size() != 1) throw new Unsupported("Ambiguous imperative helper: " + original);
        var helper = candidates.getFirst();
        if (!encode
                && helper.getParameters().size() == 1
                && buffer(helper.getParameter(0).getTypeAsString())
                && original.getArgument(0).toString().equals(buffer)
                && analyzer.index.resolve(helper.getTypeAsString(), target).equals(target.name())) {
            Wire wire = modelWire(analyzer.model(target.name()));
            context.reads.add(ImperativeContext.physical(wire.shape()));
            return decode(wire);
        }
        if (encode
                && helper.getParameters().size() == 2
                && buffer(helper.getParameter(0).getTypeAsString())
                && original.getArgument(0).toString().equals(buffer)
                && analyzer.index
                        .resolve(helper.getParameter(1).getTypeAsString(), target)
                        .equals(target.name())) {
            Wire wire = modelWire(analyzer.model(target.name()));
            context.writes.add(ImperativeContext.physical(wire.shape()));
            Expression value = (Expression) original.getArgument(1).accept(this, null);
            return encode(wire, value);
        }
        String key = target.name() + ":" + method;
        String generated = "$helper_" + Integer.toUnsignedString(key.hashCode()) + "_" + method;
        if (!context.helperCode.containsKey(key)) {
            if ((!helper.getType().isPrimitiveType() && !helper.getType().isVoidType())
                    || helper.getParameters().stream()
                            .anyMatch(p -> !p.getType().isPrimitiveType() && !buffer(p.getTypeAsString())))
                throw new Unsupported("Imperative helper has domain object parameters");
            MethodDeclaration lowered = helper.clone();
            // Register before visiting recursive calls.
            context.helperCode.put(key, lowered);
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
                    .accept(new ImperativeTranslator(context, types, helperBuffer, encode), null);
        }
        NodeList<Expression> values = new NodeList<>();
        for (Expression argument : original.getArguments()) values.add((Expression) argument.accept(this, null));
        return new MethodCallExpr(null, generated, values);
    }

    private Expression decode(Wire wire) {
        return JavaAst.call(JavaAst.expression(wire.codec()), "decode", JavaAst.name(buffer));
    }

    private Expression encode(Wire wire, Expression value) {
        return JavaAst.call(JavaAst.expression(wire.codec()), "encode", JavaAst.name(buffer), value);
    }

    @Override
    public Visitable visit(FieldAccessExpr field, Void ignored) {
        FieldAccessExpr original = field.clone();
        if (Set.of("Integer", "Long", "Float", "Double")
                        .contains(original.getScope().toString())
                && Set.of("MIN_VALUE", "MAX_VALUE").contains(original.getNameAsString())) return field;
        if (original.getNameAsString().equals("length")) {
            field.setScope((Expression) field.getScope().accept(this, null));
            return field;
        }
        if (original.getScope() instanceof ThisExpr
                || original.getScope().toString().equals(context.valueName)) {
            if (!context.fields.containsKey(original.getNameAsString()))
                throw new Unsupported("Unknown imperative field: " + original);
            return encode
                    ? JavaAst.call(JavaAst.name("value"), original.getNameAsString())
                    : new NameExpr(ImperativeContext.local(original.getNameAsString()));
        }
        Expression constant = qualifiedConstant(original);
        if (constant != null) return constant;
        throw new Unsupported("Unknown imperative constant: " + original);
    }

    private Expression qualifiedConstant(FieldAccessExpr original) {
        try {
            String owner = analyzer.index.resolve(original.getScope().toString(), source);
            var target = analyzer.index.source(owner);
            if (target.declaration() instanceof EnumDeclaration enumeration
                    && enumeration.getEntries().stream()
                            .anyMatch(c -> c.getNameAsString().equals(original.getNameAsString())))
                return JavaAst.qualified(analyzer.index.generated(owner) + "." + original.getNameAsString());
        } catch (Unsupported ignoredResolution) {
        }
        try {
            var target = analyzer.index.source(
                    analyzer.index.resolve(original.getScope().toString(), source));
            var initializer = target.declaration()
                    .getFieldByName(original.getNameAsString())
                    .flatMap(f -> f.getVariable(0).getInitializer())
                    .orElse(null);
            if (initializer != null && initializer.toString().equals("Component.empty()"))
                return JavaAst.staticCall("net.kyori.adventure.text.Component", "empty");
            if (initializer instanceof LiteralExpr) return initializer.clone();
        } catch (Unsupported missingConstant) {
        }
        return null;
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
        if (!encode
                && analyzer.index.resolve(creation.getTypeAsString(), source).equals(source.name()))
            return sourceCreation(creation);
        String owner = analyzer.index.resolve(creation.getType().getNameWithScope(), source);
        if (knownCreation(owner, creation)) {
            super.visit(creation, ignored);
            creation.setType(knownCreationType(owner));
            return creation;
        }
        Expression projected = projectedCreation(creation, owner);
        if (projected != null) return projected;
        throw new Unsupported("Imperative code constructs a game object: " + creation);
    }

    private Expression sourceCreation(ObjectCreationExpr creation) {
        Map<String, Expression> values = projection.fields(source, creation.getArguments(), new HashSet<>());
        NodeList<Expression> arguments = new NodeList<>();
        for (String field : context.fields.keySet()) {
            Expression value = values.get(field);
            if (value == null) throw new Unsupported("Constructor does not initialize " + field);
            arguments.add((Expression) value.accept(this, null));
        }
        return JavaAst.object(
                context.generatedName, arguments.toArray(com.github.javaparser.ast.expr.Expression[]::new));
    }

    private boolean knownCreation(String owner, ObjectCreationExpr creation) {
        return Set.of("net.minecraft.core.BlockPos", "net.minecraft.core.Vec3i").contains(owner)
                        && creation.getArguments().size() == 3
                || owner.equals("net.minecraft.world.phys.Vec3")
                        && creation.getArguments().size() == 3
                || owner.equals("net.minecraft.world.level.ChunkPos")
                        && creation.getArguments().size() == 2;
    }

    private String knownCreationType(String owner) {
        return owner.endsWith("ChunkPos")
                ? "org.stackanvil.packetforge.commons.ChunkPosition"
                : owner.endsWith("BlockPos")
                        ? "org.stackanvil.packetforge.commons.BlockPosition"
                        : owner.endsWith("Vec3i")
                                ? "org.stackanvil.packetforge.commons.IntVector3"
                                : "org.stackanvil.packetforge.commons.Vector3";
    }

    private Expression projectedCreation(ObjectCreationExpr creation, String owner) {
        try {
            Wire targetWire = analyzer.codec(new FieldAccessExpr(new NameExpr(owner), "STREAM_CODEC"), source);
            if (!targetWire.shape().startsWith("model:")) return null;
            var model = analyzer.models.get(targetWire.shape().substring(6));
            var target = analyzer.index.source(owner);
            Map<String, Expression> values = projection.fields(target, creation.getArguments(), new HashSet<>());
            NodeList<Expression> arguments = new NodeList<>();
            for (var field : model.fields()) {
                if (!values.containsKey(field.name()))
                    throw new Unsupported("Projected constructor omits wire field: " + field.name());
                arguments.add((Expression) values.get(field.name()).accept(this, null));
            }
            return JavaAst.object(
                    model.generatedName(), arguments.toArray(com.github.javaparser.ast.expr.Expression[]::new));
        } catch (Unsupported projectionMissing) {
            return null;
        }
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
