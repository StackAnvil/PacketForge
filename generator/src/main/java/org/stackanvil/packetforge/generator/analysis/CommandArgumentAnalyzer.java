package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers command argument IDs and their network serializer programs. */
record CommandArgumentAnalyzer(Analyzer analyzer) {

    private static final AstPattern REGISTER = AstPattern.statement("""
        {
            BY_CLASS.put($type, $info);
            return Registry.register($registry, $id, $info);
        }
        """);
    private static final AstPattern TEMPLATE = AstPattern.statement("return this.template;");

    Wire table() {
        var source = analyzer.index.source("net.minecraft.commands.synchronization.ArgumentTypeInfos");
        var bootstrap = source.method("bootstrap", 1);
        var register = source.method("register", 4);
        REGISTER.require(
                register.getBody().orElseThrow(),
                AstPattern.parameters(register, "registry", "id", "type", "info"),
                "Command registry helper has unknown registration operations");
        var builtIns = analyzer.index.source("net.minecraft.core.registries.BuiltInRegistries");
        var initializer = builtIns.initializer("COMMAND_ARGUMENT_TYPE");
        if (initializer.findAll(MethodReferenceExpr.class).stream()
                .noneMatch(r -> r.getIdentifier().equals("bootstrap")
                        && analyzer.index
                                .resolve(r.getScope().toString(), builtIns)
                                .equals(source.name())))
            throw new Unsupported("Command registry has a different bootstrap");
        String parameter = bootstrap.getParameter(0).getNameAsString();
        List<DispatchCase> cases = new ArrayList<>();
        Set<String> names = new HashSet<>();
        List<RegistryGap> gaps = new ArrayList<>();
        for (var statement : bootstrap.getBody().orElseThrow().getStatements()) {
            Expression expression = statement instanceof ExpressionStmt e
                    ? e.getExpression()
                    : statement instanceof ReturnStmt r ? r.getExpression().orElse(null) : null;
            if (!(expression instanceof MethodCallExpr call)
                    || call.getScope().isPresent()
                    || !call.getNameAsString().equals("register")
                    || call.getArguments().size() != 4
                    || !AstPattern.named(call.getArgument(0), parameter)
                    || !(call.getArgument(1) instanceof StringLiteralExpr name))
                throw new Unsupported("Command registry has unknown or dynamic registration operations");
            String key = name.asString().contains(":") ? name.asString() : "minecraft:" + name.asString();
            if (!names.add(key)) throw new Unsupported("Duplicate command argument registration: " + key);
            int wireId = cases.size() + gaps.size();
            try {
                cases.add(new DispatchCase(Integer.toString(wireId), serializer(call.getArgument(3), source), key));
            } catch (Unsupported missing) {
                gaps.add(new RegistryGap(wireId, key, missing.getMessage()));
            }
        }
        if (cases.isEmpty() && gaps.isEmpty()) throw new Unsupported("Command registry has no registrations");
        if (!gaps.isEmpty()) {
            analyzer.registryGaps.put("COMMAND_ARGUMENT_TYPE", List.copyOf(gaps));
            throw new Unsupported("Unresolved command argument serializers: " + gaps);
        }
        analyzer.registryGaps.remove("COMMAND_ARGUMENT_TYPE");
        String name = "dispatch_" + Integer.toUnsignedString((source.name() + "#network").hashCode());
        Wire key = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "REGISTRY_COMMAND_ARGUMENT_TYPE");
        Wire implementation = new Wire(
                "org.stackanvil.packetforge.commons.Variant<Integer>",
                CodecAst.dispatch(key, cases, null),
                new WireShape.Reference(WireShape.Kind.DISPATCH, name));
        analyzer.dispatches.put(
                name,
                new Dispatch(
                        name,
                        key,
                        List.copyOf(cases),
                        source.name(),
                        "argument-network-serializers",
                        implementation,
                        "COMMAND_ARGUMENT_TYPE",
                        ""));
        return new Wire(implementation.type(), CodecAst.table(name), implementation.shape());
    }

    private Wire serializer(Expression expression, SourceIndex.Source source) {
        String owner;
        if (expression instanceof MethodCallExpr factory
                && factory.getScope().isPresent()
                && Set.of("contextFree", "contextAware").contains(factory.getNameAsString())
                && factory.getArguments().size() == 1
                && factory.getArgument(0) instanceof MethodReferenceExpr
                && analyzer.index
                        .resolve(factory.getScope().get().toString(), source)
                        .equals("net.minecraft.commands.synchronization.SingletonArgumentInfo")) {
            var singleton = analyzer.index.source("net.minecraft.commands.synchronization.SingletonArgumentInfo");
            var reader = singleton.method("deserializeFromNetwork", 1);
            var writer = singleton.method("serializeToNetwork", 2);
            if (TEMPLATE.match(reader.getBody().orElseThrow()).isEmpty()
                    || !writer.getBody().orElseThrow().isEmpty())
                throw new Unsupported("Singleton command argument has network data");
            return new Wire("org.stackanvil.packetforge.commons.Unit", JavaAst.qualified("WireCodecs.UNIT"), "UNIT");
        } else if (expression instanceof ObjectCreationExpr created
                && created.getArguments().isEmpty()
                && created.getAnonymousClassBody().isEmpty())
            owner = analyzer.index.resolve(created.getType().getNameWithScope(), source);
        else throw new Unsupported("Command argument serializer is not a static singleton or constructor");
        var serializer = analyzer.index.source(owner);
        var reader = serializer.method("deserializeFromNetwork", 1);
        var writer = serializer.method("serializeToNetwork", 2);
        String template =
                analyzer.index.resolve(reader.getType().asClassOrInterfaceType().getNameWithScope(), serializer);
        var templateSource = analyzer.index.source(template);
        if (!analyzer.index
                .resolve(
                        writer.getParameter(0)
                                .getType()
                                .asClassOrInterfaceType()
                                .getNameWithScope(),
                        serializer)
                .equals(template)) throw new Unsupported("Argument serializer reader/writer template types differ");
        String key = template + "#argument";
        var model = analyzer.models.get(key);
        if (model == null) {
            String generated = MinecraftNames.generated(analyzer.index.source(template)) + "_Argument";
            var lowered = new ProgramLowerer(analyzer, templateSource, generated).lowerSerializer(reader, writer);
            model = new Model(
                    key,
                    generated,
                    lowered.fields(),
                    List.of(),
                    false,
                    List.of(),
                    lowered.program(),
                    owner + "#network",
                    "");
            analyzer.models.put(key, model);
        }
        return modelWire(model);
    }
}
