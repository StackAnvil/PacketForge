package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.SchemaGraph;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Registration order determines the packet ID. Reject unknown operations before assigning later IDs. */
final class ProtocolRegistrations {
    private final Analyzer analyzer;
    private final SourceIndex index;
    private final List<Registration> registrations = new ArrayList<>();

    ProtocolRegistrations(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }

    List<Registration> collect(Path root) throws IOException {
        try (var files = Files.walk(root.resolve("net/minecraft/network/protocol"))) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith("Protocols.java"))
                    .sorted()
                    .toList()) {
                String fqn = root.relativize(file)
                        .toString()
                        .replace(java.io.File.separatorChar, '.')
                        .replaceAll("\\.java$", "");

                collect(index.source(fqn));
            }
        }
        return validate();
    }

    private void collect(SourceIndex.Source source) {
        for (var field : source.declaration().getFields())
            for (var variable : field.getVariables()) {
                if (!(variable.getInitializer().orElse(null) instanceof MethodCallExpr call)) continue;
                String flow = switch (call.getNameAsString()) {
                    case "serverboundProtocol", "contextServerboundProtocol" -> "SERVERBOUND";
                    case "clientboundProtocol", "contextClientboundProtocol" -> "CLIENTBOUND";
                    default -> null;
                };
                if (flow != null) collectBuilder(source, call, flow);
            }
    }

    private void collectBuilder(SourceIndex.Source source, MethodCallExpr call, String flow) {
        if (call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof FieldAccessExpr state)
                || !(call.getArgument(1) instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1)
            throw new Unsupported("Unknown protocol builder: " + shortText(call));
        String builder = lambda.getParameter(0).getNameAsString();
        if (!(lambda.getBody() instanceof ExpressionStmt expression))
            throw new Unsupported("Protocol builder is not a fluent expression");
        var chain = new ArrayList<MethodCallExpr>();
        collectChain(expression.getExpression(), builder, chain);
        for (int id = 0; id < chain.size(); id++) {
            var registration = chain.get(id);
            switch (registration.getNameAsString()) {
                case "withBundlePacket" -> delimiter(source, state.getNameAsString(), flow, id, registration);
                case "addPacket" -> packet(source, state.getNameAsString(), flow, id, registration);
                default -> throw new Unsupported("Unknown registration operation: " + registration.getNameAsString());
            }
        }
    }

    private void delimiter(SourceIndex.Source source, String state, String flow, int id, MethodCallExpr registration) {
        if (registration.getArguments().size() != 3
                || !(registration.getArgument(2) instanceof ObjectCreationExpr delimiter))
            throw new Unsupported("Unknown bundle delimiter: " + shortText(registration));
        String name = index.resolve(delimiter.getType().asString(), source);
        var delimiterSource = index.source(name);
        String packetName = packetName(delimiterSource);
        Model model = new Model(name, MinecraftNames.generated(index.source(name)), List.of(), List.of(), true);
        analyzer.models.put(name, model);
        registrations.add(new Registration(
                state,
                flow,
                id,
                packetName,
                name,
                "bundle delimiter",
                source.name(),
                registration.getBegin().orElseThrow().line,
                true,
                "",
                model.generatedName()));
    }

    private void packet(SourceIndex.Source source, String state, String flow, int id, MethodCallExpr registration) {
        if (registration.getArguments().size() < 2
                || registration.getArguments().size() > 3) throw new Unsupported("Unknown packet registration arity");
        Expression key = registration.getArgument(0);
        Expression codec = registration.getArgument(1);
        if (!(codec instanceof FieldAccessExpr access))
            throw new Unsupported("Registration codec is not a field: " + codec);
        String className = index.resolve(access.getScope().toString(), source);
        String packetName = packetName(key, source);
        String reason = "";
        Model model = null;
        ContextRule contextRule = null;
        try {
            model = analyzer.model(className, access.getNameAsString());
            if (!model.packet()) throw new Unsupported("Registered type does not directly implement Packet");
            if (registration.getArguments().size() == 3)
                contextRule = new ContextModifierAnalyzer(analyzer).lower(registration.getArgument(2), source, model);
        } catch (Unsupported e) {
            reason = className + "." + access.getNameAsString() + ". " + e.getMessage();
        }
        registrations.add(new Registration(
                state,
                flow,
                id,
                packetName,
                className,
                codec.toString(),
                source.name(),
                registration.getBegin().orElseThrow().line,
                reason.isEmpty(),
                reason,
                reason.isEmpty() ? model.generatedName() : "",
                reason.isEmpty() ? contextRule : null));
    }

    private List<Registration> validate() {
        if (registrations.isEmpty()) throw new Unsupported("No protocol registrations found");
        Set<String> keys = new HashSet<>();
        for (var registration : registrations)
            if (!keys.add(registration.state() + ":" + registration.flow() + ":" + registration.id()))
                throw new Unsupported("Duplicate protocol registration");
        var schemaGraph = new SchemaGraph(analyzer.models, List.copyOf(analyzer.dispatches.values()));
        List<Registration> checked = new ArrayList<>();
        for (var entry : registrations) {
            String missing = entry.supported() ? schemaGraph.missing(entry) : "";
            checked.add(
                    missing.isEmpty()
                            ? entry
                            : new Registration(
                                    entry.state(),
                                    entry.flow(),
                                    entry.id(),
                                    entry.name(),
                                    entry.originalClass(),
                                    entry.codecExpression(),
                                    entry.source(),
                                    entry.line(),
                                    false,
                                    missing,
                                    ""));
        }
        return List.copyOf(checked);
    }

    private void collectChain(Expression expression, String builder, List<MethodCallExpr> chain) {
        if (expression instanceof NameExpr name && name.getNameAsString().equals(builder)) return;
        if (!(expression instanceof MethodCallExpr call) || call.getScope().isEmpty())
            throw new Unsupported("Unknown builder expression: " + expression);
        collectChain(call.getScope().get(), builder, chain);
        chain.add(call);
    }

    private String packetName(SourceIndex.Source source) {
        var body = source.method("type", 0).getBody().orElseThrow();
        var result = DELIMITER_TYPE.require(
                body, AstPattern.bindings(), "Unknown bundle delimiter type in " + source.name());
        return packetName(result.expression("key"), source);
    }

    private static final AstPattern DELIMITER_TYPE = AstPattern.statement("return $$key;");

    private String packetName(Expression key, SourceIndex.Source context) {
        if (!(key instanceof FieldAccessExpr access))
            throw new Unsupported("Expected packet type field in " + context.name() + ", found " + shortText(key));
        var source = index.source(index.resolve(access.getScope().toString(), context));
        Expression initializer = source.initializer(access.getNameAsString());
        if (!(initializer instanceof MethodCallExpr call)
                || call.getArguments().size() != 1
                || !(call.getArgument(0) instanceof StringLiteralExpr id))
            throw new Unsupported("Unknown packet type declaration: " + key);
        return "minecraft:" + id.asString();
    }
}
