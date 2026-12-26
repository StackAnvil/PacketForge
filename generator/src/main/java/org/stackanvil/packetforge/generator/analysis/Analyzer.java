package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.SchemaGraph;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Lowers a deliberately bounded AST language to independent wire codecs. */
public final class Analyzer {
    public record Result(
            List<Registration> registrations,
            SchemaGraph.Selection selection,
            Map<String, List<RegistryGap>> registryGaps,
            Map<String, Integer> ruleCounts) {}

    public static Result analyze(Path sources) throws IOException {
        return new Analyzer(sources).analyze();
    }

    final Map<String, Integer> ruleCounts = new TreeMap<>();

    <T> T counted(String rule, T value) {
        ruleCounts.merge(rule, 1, Integer::sum);
        return value;
    }

    final SourceIndex index;
    private final Path root;
    final Map<String, Model> models = new TreeMap<>();
    final Map<String, Dispatch> dispatches = new TreeMap<>();
    final Set<String> activeDispatches = new HashSet<>();
    final Map<String, List<RegistryGap>> registryGaps = new TreeMap<>();
    final Map<String, String> codecVariants = new HashMap<>();
    final Set<String> active = new HashSet<>();

    Analyzer(Path sources) {
        root = sources;
        CodecRules.initializeCounts(ruleCounts);
        for (String layout : List.of("specialized", "declarative", "composite", "enum", "program", "projection"))
            ruleCounts.put("layout." + layout, 0);
        for (String rule : List.of("special.command", "special.actions", "special.loginQuery")) ruleCounts.put(rule, 0);
        index = new SourceIndex(sources);
        buffers = new BufferOperations(this);
        constructors = new ConstructorAnalyzer(this);
        modelResolver = new ModelResolver(this);
        evaluator = new ExpressionEvaluator(this);
        composites = new CompositeAnalyzer(this);
    }

    Result analyze() throws IOException {
        var entries = new ProtocolRegistrations(this).collect(root);
        var graph = new SchemaGraph(models, List.copyOf(dispatches.values()));
        var registrations = entries.stream()
                .map(entry -> entry.supported() ? entry.resolve(entry.generatedClass(), graph.missing(entry)) : entry)
                .toList();
        return new Result(
                registrations,
                graph.select(registrations),
                Map.copyOf(registryGaps),
                Collections.unmodifiableMap(new TreeMap<>(ruleCounts)));
    }

    final BufferOperations buffers;

    final ConstructorAnalyzer constructors;
    private final ModelResolver modelResolver;
    final ExpressionEvaluator evaluator;
    final CompositeAnalyzer composites;

    /** Synthetic layouts can be reached through multiple codec aliases. Keep a single source identity. */
    Wire projection(String key, String generated, ModelLayout layout, String factory, String codecField) {
        var model = new Model(
                key,
                generated,
                layout.fields(),
                List.of(),
                false,
                layout.validations(),
                layout.program(),
                factory,
                codecField,
                layout.decodeFailure());
        var previous = models.putIfAbsent(key, model);
        if (previous != null && !previous.fields().equals(model.fields()))
            throw new Unsupported("Conflicting wire projections for " + key);
        return org.stackanvil.packetforge.generator.schema.Wires.modelWire(previous == null ? model : previous);
    }

    /** Every discriminator table uses the same lazy reference, including recursive tables. */
    Wire dispatch(
            String name,
            Wire key,
            List<DispatchCase> cases,
            String owner,
            String origin,
            String registry,
            String field,
            Wire fallback) {
        var reference = dispatchReference(name, key);
        var implementation = new Wire(reference.type(), CodecAst.dispatch(key, cases, fallback), reference.kind());
        dispatches.put(
                name,
                new Dispatch(name, key, List.copyOf(cases), owner, origin, implementation, registry, field, fallback));
        return reference;
    }

    Wire dispatchReference(String name, Wire key) {
        return new Wire(
                "org.stackanvil.packetforge.commons.Variant<" + key.javaType().boxed() + ">",
                CodecAst.table(name),
                new WireShape.Reference(WireShape.Kind.DISPATCH, name));
    }

    void requireComplete(String registry, List<RegistryGap> gaps) {
        if (gaps.isEmpty()) {
            registryGaps.remove(registry);
            return;
        }
        registryGaps.put(registry, List.copyOf(gaps));
        var first = gaps.getFirst();
        throw new Unsupported("Registry " + registry + " has " + gaps.size() + " unresolved payload codecs; first: "
                + first.name() + ": " + first.reason());
    }

    Model model(String name) {
        return modelResolver.model(name);
    }

    Model model(String name, String field) {
        return modelResolver.model(name, field);
    }

    Wire codec(Expression expression, SourceIndex.Source source) {
        return evaluator.codec(new ExpressionEvaluator.Value(expression, source));
    }

    Wire compositeWire(MethodCallExpr call, SourceIndex.Source source) {
        return composites.compositeWire(call, source, operand -> codec(operand, source));
    }

    String integer(Expression expression, SourceIndex.Source source) {
        return evaluator.integer(expression, source);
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
        return JavaAst.shortText(node);
    }
}
