package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.string;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.function.Supplier;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves codec factories and captured constructor values without executing game code. */
final class ExpressionEvaluator {
    private static final AstPattern CONTEXT_FACTORY = AstPattern.expression(
            "StreamCodec.composite(LootContextParamSets.STREAM_CODEC, $arg -> $arg.contextKeySet(), $factory)");

    record Value(
            Expression expression,
            SourceIndex.Source source,
            Map<String, Value> variables,
            List<BodyDeclaration<?>> locals) {
        Value(Expression expression, SourceIndex.Source source) {
            this(expression, source, Map.of(), List.of());
        }

        Value child(Expression expression) {
            return new Value(expression, source, variables, locals);
        }
    }

    record Registration(String registry, String name, Value value) {}

    static final class Rejected extends RuntimeException {
        Rejected(String reason) {
            super(reason);
        }
    }

    private final Analyzer analyzer;
    private final CodecResolver codecs;
    private final ConstantEvaluator constants;

    private final Set<String> active = new HashSet<>();

    ExpressionEvaluator(Analyzer analyzer) {
        this.analyzer = analyzer;
        codecs = new CodecResolver(analyzer);
        constants = new ConstantEvaluator(analyzer);
    }

    private Value bound(Value value) {
        return switch (value.expression()) {
            case NameExpr name -> value.variables().get(name.getNameAsString());
            case FieldAccessExpr field
            when field.getScope() instanceof ThisExpr -> field(value, field.getNameAsString());
            case FieldAccessExpr field
            when field.getScope() instanceof NameExpr name && value.variables().containsKey(name.getNameAsString()) ->
                member(value.variables().get(name.getNameAsString()), field.getNameAsString());
            default -> null;
        };
    }

    Value resolve(Value value) {
        Expression expression = value.expression();
        if (expression instanceof EnclosedExpr enclosed) return resolve(value.child(enclosed.getInner()));
        var local = bound(value);
        if (local != null) return resolve(local);
        if (expression instanceof NameExpr name) return resolveField(value, name.getNameAsString());
        if (expression instanceof ThisExpr && value.variables().containsKey("$this"))
            return value.variables().get("$this");
        if (expression instanceof FieldAccessExpr access) {
            var source = analyzer.index.source(access.getScope().toString(), value.source());
            return resolveField(new Value(access, source), access.getNameAsString());
        }
        return value;
    }

    private Value resolveField(Value value, String name) {
        return guarded("field: " + value.source().name() + "." + name, () -> resolve(field(value, name)));
    }

    private Value field(Value value, String name) {
        if (value.variables().containsKey("$field:" + name))
            return value.variables().get("$field:" + name);
        for (var local : value.locals())
            if (local instanceof FieldDeclaration field)
                for (var variable : field.getVariables())
                    if (variable.getNameAsString().equals(name))
                        return value.child(variable.getInitializer()
                                .orElseThrow(() -> new Unsupported("Uninitialized codec field: " + name)));
        return value.child(value.source().initializer(name));
    }

    private Value member(Value receiver, String name) {
        Value object = object(receiver);
        return field(object, name);
    }

    private Value object(Value receiver) {
        Value value = resolve(receiver);
        if (!(value.expression() instanceof ObjectCreationExpr created))
            throw new Unsupported("Codec accessor receiver is not a static object: " + value.expression());
        if (created.getAnonymousClassBody().isPresent())
            return new Value(
                    created,
                    value.source(),
                    withThis(value),
                    List.copyOf(created.getAnonymousClassBody().get()));
        var owner = analyzer.index.source(created.getType().getNameWithScope(), value.source());
        Map<String, Value> variables = new HashMap<>();
        variables.put("$this", value);
        bindConstructor(owner, created.getArguments().stream().map(value::child).toList(), variables, new HashSet<>());
        return new Value(created, owner, variables, List.of());
    }

    private Map<String, Value> withThis(Value value) {
        Map<String, Value> variables = new HashMap<>(value.variables());
        variables.put("$this", value);
        return variables;
    }

    private void bindConstructor(
            SourceIndex.Source owner, List<Value> arguments, Map<String, Value> fields, Set<String> visited) {
        if (!visited.add(owner.name() + ":" + arguments.size())) throw new Unsupported("Recursive codec constructor");
        if (owner.declaration() instanceof RecordDeclaration record) {
            if (record.getParameters().size() != arguments.size())
                throw new Unsupported("Codec record constructor arity differs");
            for (int i = 0; i < arguments.size(); i++)
                fields.put("$field:" + record.getParameter(i).getNameAsString(), arguments.get(i));
            return;
        }
        var constructors = owner.declaration().getConstructors().stream()
                .filter(c -> c.getParameters().size() == arguments.size())
                .toList();
        if (constructors.isEmpty() && arguments.isEmpty()) return;
        if (constructors.size() != 1) throw new Unsupported("Ambiguous static codec constructor: " + owner.name());
        var constructor = constructors.getFirst();
        Map<String, Value> variables = new HashMap<>(fields);
        for (int i = 0; i < arguments.size(); i++)
            variables.put(constructor.getParameter(i).getNameAsString(), arguments.get(i));
        for (var statement : constructor.getBody().getStatements()) {
            if (statement instanceof ExplicitConstructorInvocationStmt invocation) {
                SourceIndex.Source parent = owner;
                if (!invocation.isThis()) {
                    if (!(owner.declaration() instanceof ClassOrInterfaceDeclaration clazz)
                            || clazz.getExtendedTypes().size() != 1)
                        throw new Unsupported("Unknown codec superclass constructor");
                    parent = analyzer.index.source(
                            clazz.getExtendedTypes().get(0).getNameWithScope(), owner);
                }
                bindConstructor(
                        parent,
                        invocation.getArguments().stream()
                                .map(e -> new Value(e, owner, variables, List.of()))
                                .toList(),
                        fields,
                        visited);
            }
            if (statement instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof AssignExpr assignment
                    && assignment.getTarget() instanceof FieldAccessExpr target
                    && target.getScope() instanceof ThisExpr)
                fields.put(
                        "$field:" + target.getNameAsString(),
                        new Value(assignment.getValue(), owner, new HashMap<>(variables), List.of()));
        }
    }

    Value accessor(Value receiver, String method) {
        Value target = resolve(receiver);
        if (method.equals("streamCodec")
                && target.expression() instanceof MethodCallExpr build
                && AstPattern.calls(build, "build", 0))
            return componentCodec(target.child(build.getScope().orElseThrow()));
        if (method.equals("streamCodec")
                && target.expression() instanceof MethodCallExpr call
                && call.getScope().isPresent()
                && Set.of("singletonType", "codecWithValidation").contains(call.getNameAsString())) {
            var owner = analyzer.index.source(call.getScope().get().toString(), target.source());
            var created = invokeMethod(
                    owner,
                    call.getNameAsString(),
                    call.getArguments().stream().map(target::child).toList());
            return member(created, method);
        }
        Value object = object(receiver);
        if (object.source().declaration() instanceof RecordDeclaration record
                && record.getParameters().stream()
                        .anyMatch(p -> p.getNameAsString().equals(method))) return member(receiver, method);
        var methods = object.locals().stream()
                .filter(m ->
                        m instanceof MethodDeclaration d && d.getNameAsString().equals(method))
                .map(m -> (MethodDeclaration) m)
                .toList();
        if (methods.isEmpty())
            methods = object.source().declaration().getMethodsByName(method).stream()
                    .filter(m -> m.getParameters().isEmpty())
                    .toList();
        SourceIndex.Source methodOwner = object.source();
        while (methods.isEmpty()
                && methodOwner.declaration() instanceof ClassOrInterfaceDeclaration clazz
                && clazz.getExtendedTypes().size() == 1) {
            methodOwner = analyzer.index.source(clazz.getExtendedTypes().get(0).getNameWithScope(), methodOwner);
            methods = methodOwner.declaration().getMethodsByName(method).stream()
                    .filter(m -> m.getParameters().isEmpty())
                    .toList();
        }
        if (methods.size() != 1) throw new Unsupported("Ambiguous codec accessor: " + method);
        return returned(methods.getFirst(), methodOwner, object.variables(), object.locals(), List.of());
    }

    private Value componentCodec(Value value) {
        Value target = resolve(value);
        if (target.expression() instanceof MethodCallExpr apply
                && AstPattern.calls(apply, "apply", 1)
                && apply.getScope().isPresent())
            return componentCodec(
                    invoke(target.child(apply.getScope().get()), List.of(target.child(apply.getArgument(0)))));
        Value network = null, persistent = null;
        while (target.expression() instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (method.equals("networkSynchronized") && call.getArguments().size() == 1) {
                if (network == null) network = target.child(call.getArgument(0));
            } else if (method.equals("persistent") && call.getArguments().size() == 1) {
                if (persistent == null) persistent = target.child(call.getArgument(0));
            } else if (Set.of("cacheEncoding", "ignoreSwapAnimation").contains(method)
                    && call.getArguments().isEmpty()) {
            } else if (method.equals("builder")
                    && call.getScope().map(Object::toString).orElse("").equals("DataComponentType")) {
                if (network != null) return network;
                if (persistent != null)
                    return persistent.child(new MethodCallExpr(new NameExpr("ByteBufCodecs"), "fromCodecWithRegistries")
                            .addArgument(persistent.expression().clone()));
                throw new Unsupported("Component has no persistent or network codec");
            } else throw new Unsupported("Unknown component builder operation: " + method);
            target = resolve(target.child(call.getScope().orElseThrow()));
        }
        throw new Unsupported("Component builder is not statically bound");
    }

    Value invoke(Value function, List<Value> arguments) {
        Value target = resolve(function);
        if (target.expression() instanceof MethodReferenceExpr reference) {
            var source = analyzer.index.source(reference.getScope().toString(), target.source());
            return invokeMethod(source, reference.getIdentifier(), arguments);
        }
        if (target.expression() instanceof LambdaExpr lambda) {
            if (lambda.getParameters().size() != arguments.size() || !(lambda.getBody() instanceof ExpressionStmt body))
                throw new Unsupported("Complex codec factory lambda");
            Map<String, Value> variables = new HashMap<>(target.variables());
            for (int i = 0; i < arguments.size(); i++)
                variables.put(lambda.getParameter(i).getNameAsString(), arguments.get(i));
            return new Value(body.getExpression(), target.source(), variables, target.locals());
        }
        throw new Unsupported("Not a static codec function: " + target.expression());
    }

    Wire factory(MethodCallExpr call, Value context) {
        var source = context.source();
        var owner = call.getScope().isEmpty()
                ? source
                : analyzer.index.source(call.getScope().get().toString(), source);
        return guarded(
                "codec factory: " + owner.name() + "." + call,
                () -> codec(invokeMethod(
                        owner,
                        call.getNameAsString(),
                        call.getArguments().stream().map(context::child).toList())));
    }

    <T> T guarded(String id, Supplier<T> operation) {
        if (!active.add(id)) throw new Unsupported("Recursive " + id);
        try {
            return operation.get();
        } finally {
            active.remove(id);
        }
    }

    private Value invokeMethod(SourceIndex.Source source, String method, List<Value> arguments) {
        var candidates = source.declaration().getMethodsByName(method).stream()
                .filter(m -> m.isStatic()
                        && m.getParameters().size() == arguments.size()
                        && m.getBody().isPresent())
                .toList();
        if (candidates.isEmpty()
                && source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                && clazz.getExtendedTypes().size() == 1)
            return invokeMethod(
                    analyzer.index.source(clazz.getExtendedTypes().get(0).getNameWithScope(), source),
                    method,
                    arguments);
        if (candidates.size() != 1) throw new Unsupported("Ambiguous codec factory: " + source.name() + "." + method);
        return returned(candidates.getFirst(), source, Map.of(), List.of(), arguments);
    }

    private Value returned(
            MethodDeclaration method,
            SourceIndex.Source source,
            Map<String, Value> captures,
            List<BodyDeclaration<?>> locals,
            List<Value> arguments) {
        Map<String, Value> variables = new HashMap<>(captures);
        for (int i = 0; i < arguments.size(); i++)
            variables.put(method.getParameter(i).getNameAsString(), arguments.get(i));
        for (var statement : method.getBody().orElseThrow().getStatements()) {
            if (statement instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof VariableDeclarationExpr declarations)
                for (var variable : declarations.getVariables())
                    variables.put(
                            variable.getNameAsString(),
                            new Value(
                                    variable.getInitializer()
                                            .orElseThrow(
                                                    () -> new Unsupported("Uninitialized codec variable: " + variable)),
                                    source,
                                    new HashMap<>(variables),
                                    locals));
            else if (statement instanceof ReturnStmt returned)
                return new Value(returned.getExpression().orElseThrow(), source, variables, locals);
            else
                throw new Unsupported(
                        "Codec factory contains control flow: " + source.name() + "." + method.getNameAsString());
        }
        throw new Unsupported("Codec factory does not return a value");
    }

    Registration registration(Value value) {
        Value target = resolve(value);
        if (!(target.expression() instanceof MethodCallExpr call)) return null;
        String scope = call.getScope().map(Object::toString).orElse("");
        if (scope.equals("Registry") && AstPattern.calls(call, "register", 3)) {
            Value registry = target.child(call.getArgument(0));
            String key = registryKey(registry);
            return new Registration(
                    key, identifier(target.child(call.getArgument(1))), target.child(call.getArgument(2)));
        }
        try {
            SourceIndex.Source source =
                    scope.isEmpty() ? target.source() : analyzer.index.source(scope, target.source());
            return registration(invokeMethod(
                    source,
                    call.getNameAsString(),
                    call.getArguments().stream().map(target::child).toList()));
        } catch (Unsupported unknown) {
            return null;
        }
    }

    String registryKey(Value value) {
        Expression expression = value.expression();
        if (expression instanceof NameExpr name && value.variables().containsKey(name.getNameAsString()))
            return registryKey(value.variables().get(name.getNameAsString()));
        if (expression instanceof FieldAccessExpr field
                && field.getScope().toString().endsWith("BuiltInRegistries")) return field.getNameAsString();
        throw new Unsupported("Registry is not a bound built-in registry: " + expression);
    }

    String identifier(Value value) {
        Expression expression = value.expression();
        if (expression instanceof StringLiteralExpr string)
            return string.asString().contains(":") ? string.asString() : "minecraft:" + string.asString();
        if (expression instanceof NameExpr name && value.variables().containsKey(name.getNameAsString()))
            return identifier(value.variables().get(name.getNameAsString()));
        if (expression instanceof MethodCallExpr call
                && call.getScope().map(Object::toString).orElse("").equals("Identifier")
                && Set.of("withDefaultNamespace", "parse").contains(call.getNameAsString())
                && call.getArguments().size() == 1) return identifier(value.child(call.getArgument(0)));
        throw new Unsupported("Registry entry name is not a static identifier: " + expression);
    }

    String integer(Expression expression, SourceIndex.Source source) {
        return integer(new Value(expression, source));
    }

    String integer(Value value) {
        var local = bound(value);
        if (local != null) return integer(local);
        return guarded("integer: " + value.source().name() + "." + value.expression(), () -> constants.integer(value));
    }

    Wire recursive(Expression expression, SourceIndex.Source source, String name, Wire self) {
        return codec(new Value(expression, source), Map.of(name, self));
    }

    Wire codec(Value value) {
        return codec(value, Map.of());
    }

    private Wire codec(Value value, Map<String, Wire> aliases) {
        var source = value.source();
        var expression = AstPattern.unwrapped(value.expression());
        if (expression != value.expression()) return codec(value.child(expression), aliases);
        if (expression instanceof NullLiteralExpr) throw new Rejected("Source codec requires a non-null payload codec");
        if (expression instanceof NameExpr name && aliases.containsKey(name.getNameAsString()))
            return aliases.get(name.getNameAsString());
        var local = bound(value);
        if (local != null) return codec(local);
        if (expression instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent())
            return analyzer.buffers.read(CodecMethods.of(anonymous).bufferRead(), "input", source);
        if (expression instanceof NameExpr || expression instanceof FieldAccessExpr) {
            var field = expression instanceof FieldAccessExpr access
                    ? access
                    : new FieldAccessExpr(
                            new NameExpr(source.declaration().getNameAsString()),
                            expression.asNameExpr().getNameAsString());
            try {
                return codecs.codecField(field, source);
            } catch (Unsupported missing) {
                if (value.locals().isEmpty() && value.variables().isEmpty()) throw missing;
                return codec(resolve(value));
            }
        }
        if (!(expression instanceof MethodCallExpr call))
            throw new Unsupported("Unsupported stream codec: " + Analyzer.shortText(expression));
        String scope = call.getScope().map(Object::toString).orElse(""), method = call.getNameAsString();
        var context = CONTEXT_FACTORY.match(call);
        if (context.isPresent()) {
            var factory = value.variables().get(context.get().name("factory"));
            if (factory != null && factory.expression() instanceof MethodReferenceExpr)
                return codec(value.child(call.getArgument(0)));
        }
        if (scope.equals("Objects")
                && method.equals("requireNonNull")
                && call.getArguments().size() == 1) return codec(value.child(call.getArgument(0)));
        if (method.equals("apply")
                && call.getScope().isPresent()
                && call.getScope().get() instanceof NameExpr variable
                && value.variables().containsKey(variable.getNameAsString())) {
            Value receiver = value.variables().get(variable.getNameAsString());
            try {
                receiver = resolve(receiver);
            } catch (Unsupported nativeCodec) {
            }
            if (receiver.expression() instanceof LambdaExpr || receiver.expression() instanceof MethodReferenceExpr)
                return codec(invoke(
                        receiver, call.getArguments().stream().map(value::child).toList()));
        }
        if (call.getScope().orElse(null) instanceof NameExpr variable
                && call.getArguments().isEmpty()
                && value.variables().containsKey(variable.getNameAsString()))
            return codec(accessor(value.variables().get(variable.getNameAsString()), method));
        if (scope.equals("net.minecraft.network.codec.ByteBufCodecs")
                || scope.isEmpty() && source.name().equals("net.minecraft.network.codec.ByteBufCodecs"))
            call = call.clone().setScope(new NameExpr("ByteBufCodecs"));
        if (call.getScope().isPresent()) {
            var wire = codecs.codecCall(
                    call,
                    source,
                    new CodecRules.Scope(
                            e -> codec(value.child(e), aliases),
                            e -> scalar(value.child(e)),
                            e -> integer(value.child(e))));
            if (wire != null) return wire;
        }
        try {
            return factory(call, value);
        } catch (Unsupported problem) {
            throw new Unsupported(
                    "Unsupported stream codec: " + Analyzer.shortText(call) + "; factory: " + problem.getMessage());
        }
    }

    private Expression scalar(Value value) {
        if (value.expression() instanceof NameExpr name && value.variables().containsKey(name.getNameAsString()))
            return scalar(value.variables().get(name.getNameAsString()));
        if (value.expression() instanceof MethodCallExpr key
                && AstPattern.calls(key, "key", 0)
                && key.getScope().isPresent())
            return new FieldAccessExpr(
                    new NameExpr("net.minecraft.core.registries.Registries"),
                    registryKey(value.child(key.getScope().get())));
        return value.expression();
    }
}
