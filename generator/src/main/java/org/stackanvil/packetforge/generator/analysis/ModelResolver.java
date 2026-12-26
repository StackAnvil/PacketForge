package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves model variants and caches successful and failed layouts. */
final class ModelResolver {
    private final Map<String, Unsupported> failures = new HashMap<>();
    private final Analyzer analyzer;
    private final SourceIndex index;

    ModelResolver(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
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
        String previousVariant = analyzer.codecVariants.put(name, key);
        try {
            return lowerModel(name, codecField, key, generated);
        } finally {
            if (previousVariant == null) analyzer.codecVariants.remove(name);
            else analyzer.codecVariants.put(name, previousVariant);
        }
    }

    private Model lowerModel(String name, String codecField, String key, String generated) {
        if (analyzer.models.containsKey(key)) return analyzer.models.get(key);
        if (failures.containsKey(key)) throw failures.get(key);
        if (!analyzer.active.add(key)) throw new Unsupported("Recursive codec dependency: " + name);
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
                analyzer.models.put(key, model);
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
            ModelLayout layout = new ModelExtractor(analyzer).extract(codec, source, generated);
            List<Field> fields = layout.fields();
            List<Statement> guards = new ArrayList<>(analyzer.validations.getOrDefault(name, List.of()));
            guards.addAll(layout.validations());
            guards.addAll(analyzer.constructors.recordGuards(source, fields));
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
            analyzer.models.put(key, model);
            return model;
        } catch (Unsupported e) {
            failures.put(key, e);
            throw e;
        } finally {
            analyzer.active.remove(key);
        }
    }
}
