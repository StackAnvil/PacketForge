package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.BufferOperations.scalar;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Lowers a deliberately bounded AST language to independent wire codecs. */
final class Analyzer {
    record Wire(String type, Expression codec, String shape, String projection) {
        // Imperative fields can carry only a type and shape. Their program owns the I/O.
        Wire {
            codec = codec == null ? null : codec.clone();
        }

        @Override
        public Expression codec() {
            return codec == null ? null : codec.clone();
        }

        Wire(String type, Expression codec, String shape) {
            this(type, codec, shape, "");
        }
    }

    record DispatchCase(String key, Wire value, String name) {
        DispatchCase(String key, Wire value) {
            this(key, value, key);
        }
    }

    record Dispatch(
            String name,
            Wire key,
            List<DispatchCase> cases,
            String sourceOwner,
            String originalExpression,
            Wire implementation,
            String registry,
            String sourceCodecField,
            Wire fallback) {
        Dispatch(
                String name,
                Wire key,
                List<DispatchCase> cases,
                String sourceOwner,
                String originalExpression,
                Wire implementation,
                String registry,
                String sourceCodecField) {
            this(name, key, cases, sourceOwner, originalExpression, implementation, registry, sourceCodecField, null);
        }

        Dispatch(
                String name,
                Wire key,
                List<DispatchCase> cases,
                String sourceOwner,
                String originalExpression,
                Wire implementation,
                String registry) {
            this(name, key, cases, sourceOwner, originalExpression, implementation, registry, "STREAM_CODEC");
        }

        Dispatch(
                String name,
                Wire key,
                List<DispatchCase> cases,
                String sourceOwner,
                String originalExpression,
                Wire implementation) {
            this(name, key, cases, sourceOwner, originalExpression, implementation, "");
        }
    }

    record RegistryGap(int id, String name, String reason) {}

    record Field(String name, String originalType, Wire read, Wire write) {}

    record Program(BlockStmt decode, BlockStmt encode, List<String> operations, List<MethodDeclaration> helpers) {
        Program {
            decode = decode.clone();
            encode = encode.clone();
            helpers = helpers.stream().map(MethodDeclaration::clone).toList();
        }
    }

    record Model(
            String originalName,
            String generatedName,
            List<Field> fields,
            List<String> constants,
            boolean packet,
            List<Statement> validations,
            Program program,
            String factory,
            String sourceCodecField,
            String decodeFailure) {
        Model(
                String originalName,
                String generatedName,
                List<Field> fields,
                List<String> constants,
                boolean packet,
                List<Statement> validations,
                Program program,
                String factory,
                String sourceCodecField) {
            this(
                    originalName,
                    generatedName,
                    fields,
                    constants,
                    packet,
                    validations,
                    program,
                    factory,
                    sourceCodecField,
                    "");
        }

        Model(
                String originalName,
                String generatedName,
                List<Field> fields,
                List<String> constants,
                boolean packet,
                List<Statement> validations,
                Program program,
                String factory) {
            this(originalName, generatedName, fields, constants, packet, validations, program, factory, "STREAM_CODEC");
        }

        Model(
                String originalName,
                String generatedName,
                List<Field> fields,
                List<String> constants,
                boolean packet,
                List<Statement> validations,
                Program program) {
            this(originalName, generatedName, fields, constants, packet, validations, program, "");
        }

        Model(String originalName, String generatedName, List<Field> fields, List<String> constants, boolean packet) {
            this(originalName, generatedName, fields, constants, packet, List.of(), null);
        }

        Model(
                String originalName,
                String generatedName,
                List<Field> fields,
                List<String> constants,
                boolean packet,
                List<Statement> validations) {
            this(originalName, generatedName, fields, constants, packet, validations, null);
        }
    }

    record ContextRule(String predicate, String allowedModel, String fallbackModel, String rejection) {}

    record Registration(
            String state,
            String flow,
            int id,
            String name,
            String originalClass,
            String codecExpression,
            String source,
            int line,
            boolean supported,
            String reason,
            String generatedClass,
            ContextRule contextRule) {
        Registration(
                String state,
                String flow,
                int id,
                String name,
                String originalClass,
                String codecExpression,
                String source,
                int line,
                boolean supported,
                String reason,
                String generatedClass) {
            this(
                    state,
                    flow,
                    id,
                    name,
                    originalClass,
                    codecExpression,
                    source,
                    line,
                    supported,
                    reason,
                    generatedClass,
                    null);
        }
    }

    private record Decoded(String name, Expression value) {}

    final SourceIndex index;
    private final Path root;
    final Map<String, Model> models = new TreeMap<>();
    final Map<String, Dispatch> dispatches = new TreeMap<>();
    final Set<String> activeDispatches = new HashSet<>();
    final Map<String, List<RegistryGap>> registryGaps = new TreeMap<>();
    final Map<String, String> codecVariants = new HashMap<>();
    private final Map<String, Wire> bindings = new HashMap<>();

    NameExpr bind(Wire wire) {
        String name = "$wire_" + bindings.size();
        bindings.put(name, wire);
        return new NameExpr(name);
    }

    private final Map<String, String> failures = new HashMap<>();
    private final Set<String> active = new HashSet<>();
    private final Map<String, List<Statement>> validations = new HashMap<>();

    Analyzer(Path sources) {
        root = sources;
        index = new SourceIndex(sources);
        buffers = new BufferOperations(this);
    }

    List<Registration> analyze() throws IOException {
        return new ProtocolRegistrations(this).collect(root);
    }

    private boolean isPacket(SourceIndex.Source source, Set<String> visited) {
        if (!visited.add(source.name())) return false;
        if (source.name().equals("net.minecraft.network.protocol.Packet")) return true;
        List<com.github.javaparser.ast.type.ClassOrInterfaceType> parents = new ArrayList<>();
        if (source.declaration() instanceof RecordDeclaration record) parents.addAll(record.getImplementedTypes());
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz) {
            parents.addAll(clazz.getImplementedTypes());
            parents.addAll(clazz.getExtendedTypes());
        }
        for (var parent : parents) {
            if (parent.getNameAsString().equals("Packet")) return true;
            try {
                if (isPacket(index.source(index.resolve(parent.getNameWithScope(), source)), visited)) return true;
            } catch (Unsupported ignored) {
            }
        }
        return false;
    }

    Model model(String name) {
        return model(name, "STREAM_CODEC");
    }

    Model model(String name, String codecField) {
        String key = codecField.equals("STREAM_CODEC") ? name : name + "#" + codecField;
        String generated = index.generated(name) + (codecField.equals("STREAM_CODEC") ? "" : "_" + codecField);
        String previousVariant = codecVariants.put(name, key);
        try {
            return lowerModel(name, codecField, key, generated);
        } finally {
            if (previousVariant == null) codecVariants.remove(name);
            else codecVariants.put(name, previousVariant);
        }
    }

    private Model lowerModel(String name, String codecField, String key, String generated) {
        if (models.containsKey(key)) return models.get(key);
        if (failures.containsKey(key)) throw new Unsupported(failures.get(key));
        if (!active.add(key)) throw new Unsupported("Recursive codec dependency: " + name);
        try {
            var source = index.source(name);
            var declaration = source.declaration();
            if (declaration instanceof EnumDeclaration enumeration) {
                Model model = new Model(
                        name,
                        index.generated(name),
                        List.of(),
                        enumeration.getEntries().stream()
                                .map(EnumConstantDeclaration::getNameAsString)
                                .toList(),
                        false);
                if (model.constants().isEmpty()) throw new Unsupported("Empty enum: " + name);
                models.put(key, model);
                return model;
            }
            boolean packet = isPacket(source, new HashSet<>());
            Expression codec = declaration
                    .getFieldByName(codecField)
                    .map(f -> f.getVariable(0).getInitializer().orElseThrow())
                    .orElseGet(() -> {
                        if (!codecField.equals("STREAM_CODEC"))
                            throw new Unsupported("Missing named codec field: " + name + "." + codecField);
                        return StaticJavaParser.parseExpression("Packet.codec("
                                + declaration.getNameAsString()
                                + "::write, "
                                + declaration.getNameAsString()
                                + "::new)");
                    });
            ModelLayout layout = new ModelExtractor(this).extract(codec, source, generated);
            List<Field> fields = layout.fields();
            List<Statement> guards = new ArrayList<>(validations.getOrDefault(name, List.of()));
            guards.addAll(layout.validations());
            guards.addAll(recordGuards(source, fields));
            Model model = new Model(
                    key,
                    generated,
                    fields,
                    List.of(),
                    packet,
                    List.copyOf(guards),
                    layout.program(),
                    "",
                    codecField,
                    layout.decodeFailure());
            models.put(key, model);
            return model;
        } catch (Unsupported e) {
            failures.put(key, e.getMessage());
            throw e;
        } finally {
            active.remove(key);
        }
    }

    List<Field> composite(MethodCallExpr call, SourceIndex.Source source) {
        var args = call.getArguments();
        if (args.isEmpty()
                || args.size() % 2 != 1
                || !(args.get(args.size() - 1) instanceof MethodReferenceExpr constructor)
                || !index.resolve(constructor.getScope().toString(), source).equals(source.name()))
            throw new Unsupported("Composite does not end in its constructor or factory");
        if (!constructor.getIdentifier().equals("new")) {
            var factories = source.declaration().getMethodsByName(constructor.getIdentifier());
            if (factories.size() != 1
                    || !factories.getFirst().isStatic()
                    || factories.getFirst().getBody().isEmpty()) throw new Unsupported("Unknown composite factory");
            var body = factories.getFirst().getBody().get();
            if (body.getStatements().size() != 1
                    || !(body.getStatement(0) instanceof ReturnStmt returned)
                    || !(returned.getExpression().orElse(null) instanceof ObjectCreationExpr created)
                    || !created.getArguments().stream()
                            .map(Object::toString)
                            .toList()
                            .equals(factories.getFirst().getParameters().stream()
                                    .map(p -> p.getNameAsString())
                                    .toList())) throw new Unsupported("Composite factory transforms its arguments");
        }
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < args.size() - 1; i += 2) {
            String name = getterField(args.get(i + 1), source);
            String fieldType = declaredType(name, source);
            Wire wire = codec(args.get(i), source);
            fields.add(new Field(name, fieldType, wire, wire));
        }
        if (source.declaration() instanceof RecordDeclaration record
                && !record.getParameters().stream()
                        .map(p -> p.getNameAsString())
                        .toList()
                        .equals(fields.stream().map(Field::name).toList()))
            throw new Unsupported("Composite getter order differs from record constructor");
        return fields;
    }

    List<Field> memberCodec(MethodCallExpr call, SourceIndex.Source source) {
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                && !clazz.getExtendedTypes().isEmpty())
            throw new Unsupported("Inherited packet/value layout: " + source.name());
        if (call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof MethodReferenceExpr writer)
                || !(call.getArgument(1) instanceof MethodReferenceExpr reader))
            throw new Unsupported("Codec is not a writer/constructor pair");
        if (!reader.getIdentifier().equals("new")
                || !index.resolve(reader.getScope().toString(), source).equals(source.name())
                || !index.resolve(writer.getScope().toString(), source).equals(source.name()))
            throw new Unsupported("Codec reader is not its constructor");
        var constructors = source.declaration().getMembers().stream()
                .filter(x -> x instanceof ConstructorDeclaration c
                        && c.getParameters().size() == 1
                        && CodecMethods.buffer(c.getParameter(0).getTypeAsString()))
                .map(x -> (ConstructorDeclaration) x)
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Expected one buffer constructor");
        var constructor = constructors.getFirst();
        String input = constructor.getParameter(0).getNameAsString();
        List<Decoded> decoded = new ArrayList<>();
        var statements = new ArrayList<>(constructor.getBody().getStatements());
        List<Statement> guards = new ArrayList<>();
        while (!statements.isEmpty()
                && statements.getLast() instanceof IfStmt guard
                && guard.getElseStmt().isEmpty()) {
            var thrown = guard.getThenStmt().isBlockStmt()
                            && guard.getThenStmt().asBlockStmt().getStatements().size() == 1
                    ? guard.getThenStmt().asBlockStmt().getStatement(0)
                    : guard.getThenStmt();
            if (!(thrown instanceof ThrowStmt throwing)
                    || !(throwing.getExpression() instanceof ObjectCreationExpr creation)
                    || !creation.getTypeAsString().equals("IllegalArgumentException")
                    || !guard.findAll(MethodCallExpr.class).isEmpty()) break;
            IfStmt copy = guard.clone();
            for (var access : new ArrayList<>(copy.findAll(FieldAccessExpr.class)))
                if (access.getScope() instanceof ThisExpr) access.replace(new NameExpr(access.getNameAsString()));
            guards.addFirst(copy);
            statements.removeLast();
        }
        validations.put(source.name(), List.copyOf(guards));
        if (statements.size() == 1
                && statements.get(0) instanceof ExplicitConstructorInvocationStmt invocation
                && invocation.isThis()
                && source.declaration() instanceof RecordDeclaration record) {
            if (invocation.getArguments().size() != record.getParameters().size())
                throw new Unsupported("Record constructor arity mismatch");
            for (int i = 0; i < record.getParameters().size(); i++)
                decoded.add(new Decoded(record.getParameter(i).getNameAsString(), invocation.getArgument(i)));
        } else {
            for (Statement statement : statements) {
                if (!(statement instanceof ExpressionStmt expr)
                        || !(expr.getExpression() instanceof AssignExpr assignment)
                        || assignment.getOperator() != AssignExpr.Operator.ASSIGN)
                    throw new Unsupported(
                            "Reader has control flow or intermediate operations: " + shortText(statement));
                decoded.add(new Decoded(directField(assignment.getTarget()), assignment.getValue()));
            }
        }
        List<MethodDeclaration> writers = source.declaration().getMethodsByName(writer.getIdentifier()).stream()
                .filter(m -> m.getParameters().size() == 1
                        && CodecMethods.buffer(m.getParameter(0).getTypeAsString()))
                .toList();
        if (writers.size() != 1) throw new Unsupported("Expected one buffer writer");
        var method = writers.getFirst();
        String output = method.getParameter(0).getNameAsString();
        List<Field> fields = new ArrayList<>();
        var writes = method.getBody().orElseThrow().getStatements();
        if (writes.size() != decoded.size()) throw new Unsupported("Reader/writer operation counts differ");
        for (int i = 0; i < writes.size(); i++) {
            Decoded read = decoded.get(i);
            if (!(writes.get(i) instanceof ExpressionStmt expr)
                    || !(expr.getExpression() instanceof MethodCallExpr write))
                throw new Unsupported("Writer has control flow or intermediate operations");
            Wire readWire = read(read.value(), input, source);
            Wire writeWire = write(write, output, read.name(), readWire, source);
            if (!readWire.shape().equals(writeWire.shape()) || !readWire.type().equals(writeWire.type()))
                throw new Unsupported("Reader/writer wire types differ for " + read.name());
            fields.add(new Field(read.name(), declaredType(read.name(), source), readWire, writeWire));
        }
        Set<String> names = new HashSet<>();
        for (Field field : fields) if (!names.add(field.name())) throw new Unsupported("Repeated field assignment");
        if (source.declaration() instanceof RecordDeclaration record
                && record.getParameters().size() != fields.size())
            throw new Unsupported("Record contains fields outside its wire layout");
        return fields;
    }

    private final BufferOperations buffers;

    Wire read(Expression expression, String buffer, SourceIndex.Source source) {
        return buffers.read(expression, buffer, source);
    }

    Wire write(MethodCallExpr call, String buffer, String field, Wire read, SourceIndex.Source source) {
        return buffers.write(call, buffer, field, read, source);
    }

    static Wire either(Wire left, Wire right) {
        return new Wire(
                "org.stackanvil.packetforge.commons.Either<" + boxed(left.type()) + ", " + boxed(right.type()) + ">",
                CodecAst.factory("either", left.codec(), right.codec()),
                "either<" + left.shape() + "," + right.shape() + ">");
    }

    static final Wire VECTOR =
            new Wire("org.stackanvil.packetforge.commons.Vector3", JavaAst.qualified("VectorCodecs.DOUBLE"), "VECTOR3");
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
        if (expression instanceof CastExpr cast) return codec(cast.getExpression(), source);
        if (expression instanceof EnclosedExpr enclosed) return codec(enclosed.getInner(), source);
        if (expression instanceof NameExpr bound && bindings.containsKey(bound.getNameAsString()))
            return bindings.get(bound.getNameAsString());
        if (expression instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent()) {
            var operation = CodecMethods.of(anonymous).bufferRead();
            return read(operation, "input", source);
        }
        if (expression instanceof FieldAccessExpr access) return codecField(access, source);
        if (expression instanceof NameExpr name)
            return codec(
                    new FieldAccessExpr(new NameExpr(source.declaration().getNameAsString()), name.getNameAsString()),
                    source);
        if (expression instanceof MethodCallExpr unscoped
                && unscoped.getScope().isEmpty()
                && source.name().equals("net.minecraft.network.codec.ByteBufCodecs"))
            return codec(unscoped.clone().setScope(new NameExpr("ByteBufCodecs")), source);
        if (expression instanceof MethodCallExpr call && call.getScope().isPresent()) return codecCall(call, source);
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
                    return new SentinelOptionalAnalyzer(this).lower(call, target);
                } catch (Unsupported notSentinel) {
                }
            String alias = owner + "#stream-alias";
            if (streamCodec != null && active.add(alias)) {
                try {
                    return codec(streamCodec, target);
                } catch (Unsupported ignored) {
                } finally {
                    active.remove(alias);
                }
            }
            Model nested = model(owner);
            return new Wire(nested.generatedName(), CodecAst.model(nested.generatedName()), "model:" + owner);
        }
        Expression initializer = target.initializer(field);
        String key = owner + "." + field;
        if (!active.add(key)) throw new Unsupported("Recursive codec alias: " + key);
        try {
            return codec(initializer, target);
        } finally {
            active.remove(key);
        }
    }

    private Wire componentPatch(boolean delimited) {
        Wire table = componentTable();
        String name = table.shape().substring("dispatch:".length());
        return new Wire(
                "org.stackanvil.packetforge.commons.ComponentPatch",
                CodecAst.lazy(JavaAst.staticCall(
                        "ComponentCodecs", "patch", CodecAst.tableMethod(name, "_types"), JavaAst.bool(delimited))),
                "COMPONENT_PATCH:" + name);
    }

    /** Resolve syntax-only rules before inspecting declarations or evaluating a factory. */
    private Wire codecCall(MethodCallExpr call, SourceIndex.Source source) {
        var direct = CodecRules.match(call, this, source);
        if (direct.isPresent()) return direct.get();
        var owner = call.getScope().orElseThrow().toString();
        String method = call.getNameAsString();
        int arity = call.getArguments().size();
        if (owner.equals("ByteBufCodecs")) {
            Wire builtIn = bufferFactory(method, call, source);
            if (builtIn != null) return builtIn;
        }
        if (owner.equals("StreamCodec")) {
            if (method.equals("composite")) return compositeWire(call, source);
            if (method.equals("recursive") && arity == 1) return recursiveCodec(call.getArgument(0), source);
        }
        if (method.equals("dispatch") && arity == 2) return new DispatchAnalyzer(this).lower(call, source);
        if (method.equals("map") && arity == 2) return mappedCodec(call, source);
        return domainFactory(call, source, owner, method);
    }

    private Wire domainFactory(MethodCallExpr call, SourceIndex.Source source, String owner, String method) {
        if (owner.equals("MinMaxBounds.Bounds")
                && method.equals("createStreamCodec")
                && call.getArguments().size() == 1) {
            verifyBounds(index.source(index.resolve(owner, source)).method(method, 1));
            Wire inner = codec(call.getArgument(0), source);
            return new Wire(
                    "org.stackanvil.packetforge.commons.NumericBounds<" + boxed(inner.type()) + ">",
                    JavaAst.staticCall("NumericBounds", "codec", inner.codec()),
                    "bounds<" + inner.shape() + ">");
        }
        if (owner.equals("EnumStreamCodec")
                && method.equals("custom")
                && call.getArguments().size() == 2
                && call.getArgument(0) instanceof MethodReferenceExpr writer
                && call.getArgument(1) instanceof MethodReferenceExpr reader
                && writer.getScope().equals(reader.getScope())) {
            Wire result = new EnumCodecAnalyzer(this)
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
            return new CustomPayloadAnalyzer(this).lower(call, source);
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
                .filter(c -> c.getNameAsString().equals("intRange")
                        && c.getArguments().size() == 2
                        && c.getParentNode().orElse(null) instanceof MethodCallExpr parent
                        && parent.getNameAsString().equals("optionalAlwaysPresentFieldOf")
                        && parent.getArguments().size() == 3
                        && parent.getArgument(1).toString().equals("\"count\""))
                .toList();
        if (bounds.size() != 1) throw new Unsupported("Item validation has no unambiguous count range");
        return new Wire(
                inner.type(),
                JavaAst.staticCall(
                        "ComponentCodecs",
                        "validatedCount",
                        inner.codec(),
                        CodecAst.number(integer(bounds.getFirst().getArgument(0), item)),
                        CodecAst.number(integer(bounds.getFirst().getArgument(1), item))),
                inner.shape(),
                item.name() + "#validatedStreamCodec:CODEC");
    }

    private Wire recursiveCodec(Expression argument, SourceIndex.Source source) {
        if (!(argument instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1
                || !(lambda.getBody() instanceof ExpressionStmt statement))
            throw new Unsupported("Expected a recursive codec lambda");
        String generated = index.generated(source.name());
        Wire reference = new Wire(generated, CodecAst.lazy(CodecAst.model(generated)), "model:" + source.name());
        return codec(
                ObjectProjection.substitute(
                        statement.getExpression(), Map.of(lambda.getParameter(0).getNameAsString(), bind(reference))),
                source);
    }

    private Wire bufferFactory(String method, MethodCallExpr call, SourceIndex.Source source) {
        int arity = call.getArguments().size();
        return switch (method) {
            case "enumCodec", "sparseEnumCodec" -> new EnumCodecAnalyzer(this).factory(method, call, source);
            case "idMapper" ->
                switch (arity) {
                    case 1 -> scalar("VarInt");
                    case 2 ->
                        source.declaration() instanceof EnumDeclaration
                                ? new EnumCodecAnalyzer(this).idMapper(call, source)
                                : scalar("VarInt");
                    default -> null;
                };
            case "fromCodec", "fromCodecTrusted", "fromCodecWithRegistries", "fromCodecWithRegistriesTrusted" ->
                arity == 0 ? null : nbtFactory(call.getArgument(0), source, method.contains("Trusted"));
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

    private Wire mappedCodec(MethodCallExpr call, SourceIndex.Source source) {
        String decode = call.getArgument(0).toString(),
                encode = call.getArgument(1).toString();
        Wire inner = codec(call.getScope().get(), source);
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
                String field = getterField(call.getArgument(1), target);
                String targetKey = codecVariants.getOrDefault(targetName, targetName);
                String targetGenerated = index.generated(targetName)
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
                Model existing = models.get(targetKey);
                if (existing != null && !existing.fields().equals(projected.fields()))
                    throw new Unsupported("Conflicting mapped wire projections for " + targetName);
                models.putIfAbsent(targetKey, projected);
                return modelWire(models.get(targetKey));
            } catch (Unsupported domainProjection) {
            }
        // StreamCodec.map changes the domain representation, not the bytes of its base
        // codec.
        return new Wire(
                inner.type(), inner.codec(), inner.shape(), source.name() + "#map(" + decode + ", " + encode + ")");
    }

    private Wire resolveFactory(MethodCallExpr factory, SourceIndex.Source source) {
        String identity = "factory:" + source.name() + "#" + factory;
        if (active.add(identity))
            try {
                return new StaticCodecResolver(this).factory(factory, source);
            } catch (Unsupported unsupported) {
                throw new Unsupported(
                        "Unsupported stream codec: " + shortText(factory) + "; factory: " + unsupported.getMessage());
            } finally {
                active.remove(identity);
            }
        throw new Unsupported("Recursive codec factory: " + shortText(factory));
    }

    private Wire componentTable() {
        var source = index.source("net.minecraft.core.component.TypedDataComponent");
        return new DispatchAnalyzer(this)
                .lower(
                        StaticJavaParser.parseExpression(
                                        "ByteBufCodecs.registry(Registries.DATA_COMPONENT_TYPE).dispatch(TypedDataComponent::type, net.minecraft.core.component.DataComponentType::streamCodec)")
                                .asMethodCallExpr(),
                        source);
    }

    Wire compositeWire(MethodCallExpr call, SourceIndex.Source source) {
        call = call.clone();
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression argument = call.getArgument(i);
            while (argument instanceof CastExpr || argument instanceof EnclosedExpr)
                argument = argument instanceof CastExpr cast
                        ? cast.getExpression()
                        : argument.asEnclosedExpr().getInner();
            call.setArgument(i, argument);
        }
        var arguments = call.getArguments();
        if (arguments.isEmpty() || arguments.size() % 2 != 1) throw new Unsupported("Invalid composite codec arity");
        Expression factory = arguments.get(arguments.size() - 1);
        String owner;
        if (factory instanceof MethodReferenceExpr reference)
            owner = index.resolve(reference.getScope().toString(), source);
        else if (factory instanceof LambdaExpr) owner = source.name();
        else throw new Unsupported("Composite codec has no constructor function");
        List<Field> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < arguments.size() - 1; i += 2) {
            Wire wire = codec(arguments.get(i), source);
            Expression getter = arguments.get(i + 1);
            String name;
            if (getter instanceof MethodReferenceExpr reference) name = reference.getIdentifier();
            else if (factory instanceof LambdaExpr lambda
                    && lambda.getParameters().size() == (arguments.size() - 1) / 2)
                name = lambda.getParameter(i / 2).getNameAsString();
            else if (getter instanceof LambdaExpr lambda
                    && lambda.getBody() instanceof ExpressionStmt body
                    && body.getExpression() instanceof FieldAccessExpr field) name = field.getNameAsString();
            else name = "field" + i / 2;
            if (name.startsWith("get") && name.length() > 3 && Character.isUpperCase(name.charAt(3)))
                name = Character.toLowerCase(name.charAt(3)) + name.substring(4);
            if (!names.add(name)) {
                name += "_" + i / 2;
                names.add(name);
            }
            String originalType;
            try {
                originalType = declaredType(getterField(getter, index.source(owner)), index.source(owner));
            } catch (Unsupported ignored) {
                originalType = wire.type();
            }
            fields.add(new Field(name, originalType, wire, wire));
        }
        String generated;
        try {
            generated = index.generated(owner);
        } catch (Unsupported missingExternal) {
            generated = "org.stackanvil.packetforge.protocol.type.external." + owner;
        }
        String modelKey = codecVariants.getOrDefault(owner, owner);
        if (!modelKey.equals(owner)) generated += "_" + modelKey.substring(owner.length() + 1);
        try {
            var declaration = index.source(owner).declaration();
            boolean generic = declaration instanceof ClassOrInterfaceDeclaration c
                            && !c.getTypeParameters().isEmpty()
                    || declaration instanceof RecordDeclaration r
                            && !r.getTypeParameters().isEmpty();
            if (generic) {
                String suffix = Integer.toUnsignedString(fields.toString().hashCode());
                modelKey += "#" + suffix;
                generated += "_" + suffix;
            }
        } catch (Unsupported external) {
        }
        Model projection = new Model(
                modelKey,
                generated,
                List.copyOf(fields),
                List.of(),
                false,
                recordGuards(owner, fields),
                null,
                factory.toString());
        Model existing = models.get(modelKey);
        if (existing != null && !existing.fields().equals(projection.fields()))
            throw new Unsupported("Conflicting wire projections for " + owner);
        models.putIfAbsent(modelKey, projection);
        return modelWire(models.get(modelKey));
    }

    private List<Statement> recordGuards(String name, List<Field> fields) {
        try {
            return recordGuards(index.source(name), fields);
        } catch (Unsupported externalDomainType) {
            return List.of();
        }
    }

    private List<Statement> recordGuards(SourceIndex.Source source, List<Field> fields) {
        if (!(source.declaration() instanceof RecordDeclaration record)) return List.of();
        Set<String> names = fields.stream().map(Field::name).collect(java.util.stream.Collectors.toSet());
        List<Statement> guards = new ArrayList<>();
        for (var member : record.getMembers())
            if (member instanceof CompactConstructorDeclaration constructor)
                for (var statement : constructor.getBody().getStatements()) {
                    if (!(statement instanceof IfStmt guard)
                            || guard.getElseStmt().isPresent()) continue;
                    Statement body = guard.getThenStmt();
                    if (body instanceof BlockStmt block && block.getStatements().size() == 1)
                        body = block.getStatement(0);
                    if (!(body instanceof ThrowStmt thrown)
                            || !(thrown.getExpression() instanceof ObjectCreationExpr exception)
                            || !exception.getTypeAsString().equals("IllegalArgumentException")) continue;
                    if (guard.findAll(NameExpr.class).stream().anyMatch(n -> !names.contains(n.getNameAsString())))
                        continue;
                    if (guard.findAll(FieldAccessExpr.class).stream()
                            .anyMatch(f -> !(f.getScope() instanceof ThisExpr))) continue;
                    boolean unsafe = false;
                    for (var call : guard.findAll(MethodCallExpr.class)) {
                        if (!Set.of("size", "isEmpty").contains(call.getNameAsString())
                                || !call.getArguments().isEmpty()
                                || !(call.getScope().orElse(null) instanceof NameExpr name)) {
                            unsafe = true;
                            break;
                        }
                        var field = fields.stream()
                                .filter(f -> f.name().equals(name.getNameAsString()))
                                .findFirst()
                                .orElse(null);
                        if (field == null || !field.read().type().startsWith("java.util.")) {
                            unsafe = true;
                            break;
                        }
                    }
                    if (!unsafe) guards.add(guard.clone());
                }
        return List.copyOf(guards);
    }

    String integer(Expression expression, SourceIndex.Source source) {
        if (expression instanceof EnclosedExpr enclosed) return integer(enclosed.getInner(), source);
        if (expression instanceof BinaryExpr binary) {
            int left = Integer.parseInt(integer(binary.getLeft(), source)),
                    right = Integer.parseInt(integer(binary.getRight(), source));
            return Integer.toString(
                    switch (binary.getOperator()) {
                        case BINARY_OR -> left | right;
                        case BINARY_AND -> left & right;
                        case XOR -> left ^ right;
                        case LEFT_SHIFT -> left << right;
                        case SIGNED_RIGHT_SHIFT -> left >> right;
                        case UNSIGNED_RIGHT_SHIFT -> left >>> right;
                        case PLUS -> left + right;
                        case MINUS -> left - right;
                        case MULTIPLY -> left * right;
                        default -> throw new Unsupported("Unsupported integer operation: " + binary);
                    });
        }
        if (expression instanceof IntegerLiteralExpr literal)
            return Integer.toString(literal.asNumber().intValue());
        if (expression instanceof LongLiteralExpr literal)
            return Integer.toString(Math.toIntExact(literal.asNumber().longValue()));
        if (expression instanceof NameExpr name) {
            Expression initializer = source.initializer(name.getNameAsString());
            return integer(initializer, source);
        }
        if (expression instanceof FieldAccessExpr access) {
            if (access.toString().equals("Integer.MAX_VALUE")) return "Integer.MAX_VALUE";
            if (access.getScope() instanceof FieldAccessExpr constant) {
                var owner = index.source(index.resolve(constant.getScope().toString(), source));
                if (owner.declaration() instanceof EnumDeclaration enumeration) {
                    var entry = enumeration.getEntries().stream()
                            .filter(e -> e.getNameAsString().equals(constant.getNameAsString()))
                            .findFirst()
                            .orElseThrow(() -> new Unsupported("Unknown enum constant: " + constant));
                    var constructors = enumeration.getMembers().stream()
                            .filter(m -> m instanceof ConstructorDeclaration)
                            .map(m -> (ConstructorDeclaration) m)
                            .toList();
                    return integer(
                            new EnumCodecAnalyzer(this)
                                    .constructorField(
                                            constructors,
                                            entry.getArguments(),
                                            access.getNameAsString(),
                                            new HashSet<>()),
                            owner);
                }
            }
            var owner = index.source(index.resolve(access.getScope().toString(), source));
            return integer(owner.initializer(access.getNameAsString()), owner);
        }
        throw new Unsupported("Non-literal codec limit: " + expression);
    }

    static Wire string(String max) {
        return new Wire("String", CodecAst.factory("string", CodecAst.number(max)), "UTF8");
    }

    static Wire container(String kind, Wire inner, String max) {
        String type = switch (kind) {
            case "optional" -> "java.util.Optional<" + boxed(inner.type()) + ">";
            case "list" -> "java.util.List<" + boxed(inner.type()) + ">";
            case "set" -> "java.util.Set<" + boxed(inner.type()) + ">";
            case "nullable" -> boxed(inner.type());
            default -> throw new Unsupported("Unknown container: " + kind);
        };
        var codec = CodecAst.container(kind, inner.codec(), max);
        return new Wire(type, codec, kind + "<" + inner.shape() + ">");
    }

    static String boxed(String type) {
        return switch (type) {
            case "boolean" -> "Boolean";
            case "byte" -> "Byte";
            case "short" -> "Short";
            case "int" -> "Integer";
            case "long" -> "Long";
            case "float" -> "Float";
            case "double" -> "Double";
            default -> type;
        };
    }

    static Wire modelWire(Model model) {
        return new Wire(model.generatedName(), CodecAst.model(model.generatedName()), "model:" + model.originalName());
    }

    private static final AstPattern FIELD_GETTER = AstPattern.expression("$value.$field");

    String getterField(Expression expression, SourceIndex.Source source) {
        if (expression instanceof MethodReferenceExpr getter
                && index.resolve(getter.getScope().toString(), source).equals(source.name())) {
            String name = getter.getIdentifier();
            if (source.declaration() instanceof RecordDeclaration record
                    && source.declaration().getMethodsByName(name).isEmpty()
                    && record.getParameters().stream()
                            .anyMatch(p -> p.getNameAsString().equals(name))) return name;
            var methods = source.declaration().getMethodsByName(name);
            if (methods.size() == 1
                    && methods.getFirst().getBody().isEmpty()
                    && source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                    && clazz.isInterface()) return name;
            if (methods.size() == 1
                    && methods.getFirst().getParameters().isEmpty()
                    && methods.getFirst().getBody().isPresent()) {
                var body = methods.getFirst().getBody().orElseThrow();
                if (body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt returned)
                    return directField(returned.getExpression().orElseThrow());
            }
        }
        var accessor = FIELD_GETTER.matchLambda(expression, "value");
        if (accessor.isPresent()) return accessor.get().name("field");
        throw new Unsupported("Composite getter is not a direct field accessor: " + shortText(expression));
    }

    static String directField(Expression expression) {
        if (expression instanceof FieldAccessExpr field && field.getScope() instanceof ThisExpr)
            return field.getNameAsString();
        throw new Unsupported("Expression is not a direct field: " + shortText(expression));
    }

    static String declaredType(String name, SourceIndex.Source source) {
        if (source.declaration() instanceof RecordDeclaration record)
            return record.getParameters().stream()
                    .filter(p -> p.getNameAsString().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new Unsupported("Unknown record field: " + name))
                    .getTypeAsString();
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz && clazz.isInterface()) {
            var methods = clazz.getMethodsByName(name);
            if (methods.size() == 1 && methods.getFirst().getParameters().isEmpty())
                return methods.getFirst().getTypeAsString();
        }
        return source
                .declaration()
                .getFieldByName(name)
                .orElseThrow(() -> new Unsupported("Unknown field: " + name))
                .getVariables()
                .stream()
                .filter(v -> v.getNameAsString().equals(name))
                .findFirst()
                .orElseThrow()
                .getTypeAsString();
    }

    static String shortText(Node node) {
        String text = node.toString().replaceAll("\\s+", " ");
        return text.length() > 180 ? text.substring(0, 177) + "..." : text;
    }
}
