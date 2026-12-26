package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Lowers a deliberately bounded AST language to independent wire codecs. */
public final class Analyzer {
    public record Result(
            List<Registration> registrations,
            Map<String, Model> models,
            List<Dispatch> dispatches,
            Map<String, List<RegistryGap>> registryGaps) {}

    public static Result analyze(Path sources) throws IOException {
        var analyzer = new Analyzer(sources);
        var registrations = analyzer.analyze();
        return new Result(
                registrations,
                Map.copyOf(analyzer.models),
                List.copyOf(analyzer.dispatches.values()),
                new TreeMap<>(analyzer.registryGaps));
    }

    final SourceIndex index;
    private final Path root;
    final Map<String, Model> models = new TreeMap<>();
    final Map<String, Dispatch> dispatches = new TreeMap<>();
    final Set<String> activeDispatches = new HashSet<>();
    final Map<String, List<RegistryGap>> registryGaps = new TreeMap<>();
    final Map<String, String> codecVariants = new HashMap<>();
    final Map<String, Wire> bindings = new HashMap<>();

    NameExpr bind(Wire wire) {
        String name = "$wire_" + bindings.size();
        bindings.put(name, wire);
        return new NameExpr(name);
    }

    final Set<String> active = new HashSet<>();
    final Map<String, List<Statement>> validations = new HashMap<>();

    Analyzer(Path sources) {
        root = sources;
        index = new SourceIndex(sources);
        buffers = new BufferOperations(this);
        constructors = new ConstructorAnalyzer(this);
        modelResolver = new ModelResolver(this);
        codecs = new CodecResolver(this);
        composites = new CompositeAnalyzer(this);
        constants = new ConstantEvaluator(this);
    }

    List<Registration> analyze() throws IOException {
        return new ProtocolRegistrations(this).collect(root);
    }

    private final BufferOperations buffers;

    Wire read(Expression expression, String buffer, SourceIndex.Source source) {
        return buffers.read(expression, buffer, source);
    }

    Wire write(MethodCallExpr call, String buffer, String field, Wire read, SourceIndex.Source source) {
        return buffers.write(call, buffer, field, read, source);
    }

    final ConstructorAnalyzer constructors;
    private final ModelResolver modelResolver;
    private final CodecResolver codecs;
    private final CompositeAnalyzer composites;
    private final ConstantEvaluator constants;

    Model model(String name) {
        return modelResolver.model(name);
    }

    Model model(String name, String field) {
        return modelResolver.model(name, field);
    }

    Wire codec(Expression expression, SourceIndex.Source source) {
        return codecs.codec(expression, source);
    }

    List<Field> composite(MethodCallExpr call, SourceIndex.Source source) {
        return composites.composite(call, source);
    }

    Wire compositeWire(MethodCallExpr call, SourceIndex.Source source) {
        return composites.compositeWire(call, source);
    }

    List<Field> memberCodec(MethodCallExpr call, SourceIndex.Source source) {
        return constructors.memberCodec(call, source);
    }

    String getterField(Expression expression, SourceIndex.Source source) {
        return constructors.getterField(expression, source);
    }

    String integer(Expression expression, SourceIndex.Source source) {
        return constants.integer(expression, source);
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
