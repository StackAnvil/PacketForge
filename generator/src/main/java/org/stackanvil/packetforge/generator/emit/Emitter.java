package org.stackanvil.packetforge.generator.emit;

import static com.github.javaparser.ast.Modifier.Keyword.*;
import static org.stackanvil.packetforge.generator.source.JavaAst.*;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.Type;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.stackanvil.packetforge.generator.Artifacts;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.ComponentReferences;
import org.stackanvil.packetforge.generator.schema.Schema;
import org.stackanvil.packetforge.generator.schema.SchemaGraph;
import org.stackanvil.packetforge.generator.schema.Wires;

public final class Emitter {
    private static final String PACKAGE = "org.stackanvil.packetforge.protocol";
    private static final Gson JSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            // Keep the report readable without serializing JavaParser metadata or parent links.
            .registerTypeHierarchyAdapter(Node.class, (JsonSerializer<Node>) (node, type, context) -> new JsonPrimitive(
                    node instanceof BlockStmt body
                            ? String.join(
                                    "\n",
                                    body.getStatements().stream()
                                            .map(Object::toString)
                                            .toList())
                            : node.toString()))
            .registerTypeAdapter(Schema.Wire.class, (JsonSerializer<Schema.Wire>) (wire, type, context) -> {
                var result = new JsonObject();
                result.addProperty("type", wire.type());
                result.addProperty("codec", Objects.toString(wire.codec(), ""));
                result.addProperty("shape", wire.shape());
                result.addProperty("projection", wire.projection());
                return result;
            })
            .create();

    public record Report(
            Map<String, String> provenance,
            int totalRegistrations,
            int generatedRegistrations,
            int generatedModels,
            List<Schema.Registration> registrations,
            List<Schema.Model> models,
            List<Schema.Dispatch> dispatches,
            Map<String, List<Schema.RegistryGap>> registryGaps,
            Map<String, PayloadApi.PayloadType> payloadTypes,
            Map<String, String> modelNames) {}

    public Report emit(
            Path output,
            Map<String, String> provenance,
            int protocol,
            List<Schema.Registration> registrations,
            Map<String, Schema.Model> allModels)
            throws IOException {
        return emit(output, provenance, protocol, registrations, allModels, List.of());
    }

    public Report emit(
            Path output,
            Map<String, String> provenance,
            int protocol,
            List<Schema.Registration> registrations,
            Map<String, Schema.Model> allModels,
            List<Schema.Dispatch> dispatches)
            throws IOException {
        return emit(output, provenance, protocol, registrations, allModels, dispatches, Map.of());
    }

    public Report emit(
            Path output,
            Map<String, String> provenance,
            int protocol,
            List<Schema.Registration> registrations,
            Map<String, Schema.Model> allModels,
            List<Schema.Dispatch> dispatches,
            Map<String, List<Schema.RegistryGap>> registryGaps)
            throws IOException {
        var selection = new SchemaGraph(allModels, dispatches).select(registrations);
        var payloadApi = new PayloadApi(selection.dispatches());
        List<Schema.Model> models = payloadApi.models(selection.models());
        var references = new ComponentReferences(payloadApi.dispatches());
        models = references.models(models);
        var modelNames = new ModelNames(models);
        models = modelNames.models(models);
        List<Schema.Dispatch> selectedDispatches =
                modelNames.dispatches(references.dispatches(payloadApi.dispatches()));
        registrations = modelNames.registrations(registrations);
        var publicModels = new TreeMap<>(allModels);
        for (var model : models) publicModels.put(model.originalName(), model);
        if (Files.exists(output) && !Files.exists(output.resolve(".packetforge-output"))) {
            try (var contents = Files.list(output)) {
                if (contents.findAny().isPresent())
                    throw new IOException(
                            "Refusing to overwrite a nonempty directory that PacketForge does not own: " + output);
            }
        }
        Artifacts.deleteTree(output);
        Files.createDirectories(output);
        Files.writeString(output.resolve(".packetforge-output"), "Generated by PacketForge\n");
        var modelEmitter = new ModelJavaEmitter();
        for (var model : models) writeJava(output, model.generatedName(), modelEmitter.emit(model));
        emitDispatches(output, selectedDispatches, payloadApi);
        var payloadEmitter = new PayloadJavaEmitter(models);
        for (var table : selectedDispatches)
            if (!table.registry().equals("DATA_COMPONENT_TYPE"))
                writeJava(output, payloadApi.type(table.name()), payloadEmitter.emit(table, payloadApi));
        for (var table : selectedDispatches)
            if (table.registry().equals("DATA_COMPONENT_TYPE"))
                writeJava(output, ComponentTypesEmitter.NAME, new ComponentTypesEmitter().emit(table));
        emitRegistry(output, provenance.get("version"), protocol, registrations, publicModels);
        int count = (int)
                registrations.stream().filter(Schema.Registration::supported).count();
        Report report = new Report(
                new TreeMap<>(provenance),
                registrations.size(),
                count,
                models.size(),
                registrations,
                models,
                selectedDispatches,
                new TreeMap<>(registryGaps),
                payloadApi.types(),
                modelNames.names());
        Path reportFile = output.resolve("resources/packetforge/protocol.json");
        Files.createDirectories(reportFile.getParent());
        Files.writeString(reportFile, JSON.toJson(report) + "\n");
        System.out.println("Generated "
                + count
                + "/"
                + registrations.size()
                + " packet registrations and "
                + models.size()
                + " models. Report: "
                + reportFile);
        return report;
    }

    static CompilationUnit unit(String packageName) {
        var unit = new CompilationUnit(packageName);
        unit.setLineComment(" Generated by PacketForge. Regenerate instead of editing.");
        return unit;
    }

    static Type codecType(String local) {
        return classType("PacketCodec").setTypeArguments(type(local));
    }

    static Expression codec(String simple, BlockStmt decode, BlockStmt encode) {
        var codec = object(classType("PacketCodec").setDiamondOperator()).setAnonymousClassBody(new NodeList<>());
        codec.addAnonymousClassBody(new MethodDeclaration()
                .setPublic(true)
                .setName("decode")
                .setType(type(simple))
                .addParameter(type("ByteBuf"), "input")
                .setBody(decode));
        codec.addAnonymousClassBody(new MethodDeclaration()
                .setPublic(true)
                .setName("encode")
                .setType("void")
                .addParameter(type("ByteBuf"), "output")
                .addParameter(type(simple), "value")
                .setBody(encode));
        return codec;
    }

    private static CompilationUnit utilityClass(String className) {
        var unit = Emitter.unit(PACKAGE);
        unit.addImport("io.netty.buffer.ByteBuf");
        unit.addClass(className, PUBLIC, FINAL).addConstructor(PRIVATE).setBody(block());
        return unit;
    }

    private void emitDispatches(Path output, List<Schema.Dispatch> dispatches, PayloadApi payloadApi)
            throws IOException {
        var unit = utilityClass("GeneratedWireCodecs");
        var codecs = unit.getType(0).asClassOrInterfaceDeclaration();
        for (var dispatch : dispatches) {
            var wire = dispatch.implementation();
            codecs.addFieldWithInitializer(
                    type("PacketCodec<" + Wires.boxed(wire.type()) + ">"),
                    dispatch.name(),
                    CodecAst.lazy(wire.codec()),
                    PUBLIC,
                    STATIC,
                    FINAL);
        }
        for (var dispatch : dispatches)
            if (dispatch.registry().equals("DATA_COMPONENT_TYPE"))
                codecs.addMethod(dispatch.name() + "_types", PUBLIC, STATIC)
                        .setType(type("java.util.List<DataComponentType<?>>"))
                        .setBody(block(returnValue(staticCall("DataComponentTypes", "values"))));
        for (var dispatch : dispatches)
            if (dispatch.registry().equals("DATA_COMPONENT_TYPE")
                    || dispatch.registry().equals("COMMAND_ARGUMENT_TYPE")
                    || dispatch.originalExpression().startsWith("enum-actions:"))
                payloadTable(codecs, dispatch, payloadApi);
        writeJava(output, PACKAGE + ".GeneratedWireCodecs", unit);
    }

    private static void payloadTable(ClassOrInterfaceDeclaration codecs, Schema.Dispatch dispatch, PayloadApi api) {
        boolean actions = dispatch.originalExpression().startsWith("enum-actions:");
        boolean components = dispatch.registry().equals("DATA_COMPONENT_TYPE");
        String payload = components ? "?" : api.type(dispatch.name());
        String codec = "PacketCodec<" + payload + ">";
        String key = actions ? dispatch.key().type() : "Integer";
        var entries = staticCallWithTypeArguments("java.util.Map", "ofEntries", List.of(key, codec));
        for (var branch : dispatch.cases()) {
            Expression id = actions ? field(qualified(key), branch.key()) : integer(Integer.parseInt(branch.key()));
            Expression value;
            if (components) value = cast(codec, branch.value().codec());
            else {
                String subtype = api.caseType(dispatch.name(), branch.key());
                value = staticCallWithTypeArguments(
                        "WireCodecs",
                        "mapped",
                        List.of(subtype, payload),
                        field(qualified(subtype), "CODEC"),
                        lambda("value", name("value")),
                        lambda("value", cast(subtype, name("value"))));
            }
            entries.addArgument(staticCall("java.util.Map", "entry", id, value));
        }
        codecs.addMethod(dispatch.name() + "_payloads", PUBLIC, STATIC)
                .setType(type("java.util.Map<" + key + ", " + codec + ">"))
                .setBody(block(returnValue(entries)));
    }

    private void emitRegistry(
            Path output,
            String version,
            int protocol,
            List<Schema.Registration> registrations,
            Map<String, Schema.Model> models)
            throws IOException {
        var unit = utilityClass("GeneratedProtocol");
        unit.addImport("java.util.List");
        for (String member : List.of("Entry", "Flow", "Key", "State"))
            unit.addImport("org.stackanvil.packetforge.commons.PacketRegistry." + member);
        var declaration = unit.getType(0).asClassOrInterfaceDeclaration();
        declaration.addFieldWithInitializer(type("int"), "PROTOCOL_VERSION", integer(protocol), PUBLIC, STATIC, FINAL);
        declaration.addFieldWithInitializer(
                type("String"), "MINECRAFT_VERSION", literal(version), PUBLIC, STATIC, FINAL);
        List<String> flags = registrations.stream()
                .filter(Schema.Registration::supported)
                .map(Schema.Registration::contextRule)
                .filter(Objects::nonNull)
                .map(Schema.ContextRule::predicate)
                .distinct()
                .sorted()
                .toList();
        if (!flags.isEmpty()) contextTypes(declaration, flags);
        var descriptor = new RecordDeclaration().setName("Descriptor").setPublic(true);
        descriptor.addParameter(type("Key"), "key");
        descriptor.addParameter(type("String"), "name");
        descriptor.addParameter(type("String"), "originalClass");
        descriptor.addParameter(type("boolean"), "supported");
        descriptor.addParameter(type("String"), "reason");
        declaration.addMember(descriptor);
        var descriptors = staticCall("List", "of");
        var entries = staticCall("List", "of");
        for (var registration : registrations) {
            var key = object(
                    "Key",
                    field(name("State"), registration.state()),
                    field(name("Flow"), registration.flow()),
                    integer(registration.id()));
            descriptors.addArgument(object(
                    "Descriptor",
                    key,
                    literal(registration.name()),
                    literal(registration.originalClass()),
                    bool(registration.supported()),
                    literal(registration.reason())));
            if (registration.supported())
                entries.addArgument(object(
                        classType("Entry").setDiamondOperator(),
                        key,
                        literal(registration.name()),
                        classLiteral(registration.generatedClass()),
                        registrationCodec(registration, models)));
        }
        declaration.addFieldWithInitializer(
                type("List<Descriptor>"), "DESCRIPTORS", descriptors, PUBLIC, STATIC, FINAL);
        if (!flags.isEmpty())
            declaration
                    .addMethod("registry", PUBLIC, STATIC)
                    .setType(type("PacketRegistry"))
                    .setBody(block(returnValue(
                            new MethodCallExpr("registry").addArgument(qualified("Context.UNRESTRICTED")))));
        var registry = declaration.addMethod("registry", PUBLIC, STATIC).setType(type("PacketRegistry"));
        var body = registry.createBody();
        if (!flags.isEmpty()) {
            registry.addParameter(type("Context"), "context");
            body.addStatement(staticCall("java.util.Objects", "requireNonNull", name("context")));
        }
        body.addStatement(returnValue(object("PacketRegistry", entries)));
        writeJava(output, PACKAGE + ".GeneratedProtocol", unit);
    }

    private static Expression literal(String value) {
        return value == null ? nullValue() : string(value);
    }

    private static void contextTypes(ClassOrInterfaceDeclaration declaration, List<String> flags) {
        var context = new ClassOrInterfaceDeclaration()
                .setInterface(true)
                .setName("Context")
                .setPublic(true);
        var fixed = new RecordDeclaration().setName("FixedContext").setPublic(true);
        fixed.addImplementedType(classType("Context"));
        var unrestricted = new MethodCallExpr("of");
        var constructor = object("FixedContext");
        for (String flag : flags) {
            context.addMethod(flag).setType(type("boolean")).removeBody();
            unrestricted.addArgument(bool(true));
            fixed.addParameter(type("boolean"), flag);
            constructor.addArgument(name(flag));
        }
        context.addFieldWithInitializer(type("Context"), "UNRESTRICTED", unrestricted);
        var factory = context.addMethod("of", STATIC).setType(type("Context"));
        for (String flag : flags) factory.addParameter(type("boolean"), flag);
        factory.setBody(block(returnValue(constructor)));
        declaration.addMember(context);
        declaration.addMember(fixed);
    }

    private static Expression registrationCodec(Schema.Registration registration, Map<String, Schema.Model> models) {
        var codec = field(qualified(registration.generatedClass()), "CODEC");
        var rule = registration.contextRule();
        if (rule == null) return codec;
        var predicate = methodReference("context", rule.predicate());
        if (rule.fallbackModel().isEmpty())
            return staticCall("WireCodecs", "gated", predicate, codec, literal(rule.rejection()));
        var fallback = models.get(rule.fallbackModel());
        var root = models.get(rule.allowedModel());
        Expression[] values =
                root.fields().stream().map(f -> call(name("v"), f.name())).toArray(Expression[]::new);
        var adapter = staticCallWithTypeArguments(
                "WireCodecs",
                "mapped",
                List.of(fallback.generatedName(), root.generatedName()),
                field(qualified(fallback.generatedName()), "CODEC"),
                lambda("v", object(root.generatedName(), values)),
                lambda("v", object(fallback.generatedName(), values)));
        return staticCall("WireCodecs", "selected", predicate, codec, adapter);
    }

    private static void writeJava(Path output, String name, CompilationUnit unit) throws IOException {
        Path file = output.resolve("java").resolve(name.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(
                file,
                JavaSourceFormatter.format(name, ImportResolver.resolve(unit).toString()));
    }
}
