package org.stackanvil.packetforge.generator.schema;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.stackanvil.packetforge.generator.schema.Schema.Dispatch;
import org.stackanvil.packetforge.generator.schema.Schema.Model;
import org.stackanvil.packetforge.generator.schema.Schema.Registration;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Shared typed dependency graph for schema completeness and emission reachability. */
public final class SchemaGraph {
    public record Selection(List<Model> models, List<Dispatch> dispatches) {}

    private static final Comparator<SchemaReference> ORDER = Comparator.comparingInt(
                    (SchemaReference reference) -> reference instanceof SchemaReference.Dispatch ? 0 : 1)
            .thenComparing(reference -> switch (reference) {
                case SchemaReference.Dispatch dispatch -> dispatch.name();
                case SchemaReference.Model model -> model.javaName();
            });
    private final Map<String, Model> modelsById;
    private final Map<String, List<Model>> modelsByJavaName = new HashMap<>();
    private final Map<String, Dispatch> tablesByName = new HashMap<>();
    private final List<Dispatch> tableOrder;
    private final JavaReferences javaReferences;
    private final Map<SchemaReference, Set<SchemaReference>> edges = new HashMap<>();
    // Only complete transitive closures can be reused by later packet roots.
    private final Set<SchemaReference> verified = new HashSet<>();

    public SchemaGraph(Map<String, Model> models, List<Dispatch> dispatches) {
        modelsById = Map.copyOf(models);
        for (var model : models.values()) {
            var candidates = modelsByJavaName.computeIfAbsent(model.generatedName(), ignored -> new ArrayList<>());
            if (!candidates.contains(model)) candidates.add(model);
        }
        for (var dispatch : dispatches) {
            if (tablesByName.putIfAbsent(dispatch.name(), dispatch) != null) {
                throw new Unsupported("Duplicate dispatch table: " + dispatch.name());
            }
        }
        tableOrder = List.copyOf(dispatches);
        javaReferences = new JavaReferences(modelsByJavaName.keySet());
    }

    public String missing(Registration registration) {
        try {
            verified.addAll(walk(roots(registration), verified));
            return "";
        } catch (Unsupported failure) {
            return failure.getMessage();
        }
    }

    public Selection select(List<Registration> registrations) {
        Set<SchemaReference> roots = new LinkedHashSet<>();
        for (var registration : registrations) if (registration.supported()) roots.addAll(roots(registration));
        Set<SchemaReference> selected = walk(roots, Set.of());
        Map<String, Model> models = new TreeMap<>();
        for (var reference : selected)
            if (reference instanceof SchemaReference.Model type) {
                var model = model(type);
                models.put(model.originalName(), model);
            }
        List<Dispatch> dispatches = tableOrder.stream()
                .filter(table -> selected.contains(new SchemaReference.Dispatch(table.name())))
                .toList();
        return new Selection(List.copyOf(models.values()), dispatches);
    }

    Set<SchemaReference> dependencies(SchemaReference reference) {
        return edges.computeIfAbsent(reference, this::collect);
    }

    private Set<SchemaReference> walk(Set<SchemaReference> roots, Set<SchemaReference> known) {
        Set<SchemaReference> visited = new HashSet<>();
        var pending = new ArrayDeque<>(roots);
        while (!pending.isEmpty()) {
            var reference = pending.removeFirst();
            if (known.contains(reference) || !visited.add(reference)) continue;
            dependencies(reference).stream().sorted(ORDER).forEach(pending::addLast);
        }
        return Set.copyOf(visited);
    }

    private Set<SchemaReference> roots(Registration registration) {
        Set<SchemaReference> roots = new LinkedHashSet<>();
        roots.add(new SchemaReference.Model(registration.generatedClass()));
        if (registration.contextRule() != null) {
            addContextRoot(roots, registration.contextRule().allowedModel());
            addContextRoot(roots, registration.contextRule().fallbackModel());
        }
        return roots;
    }

    private void addContextRoot(Set<SchemaReference> roots, String id) {
        if (id.isEmpty()) return;
        Model model = modelsById.get(id);
        if (model == null) throw new Unsupported("Unresolved context codec model: " + id);
        roots.add(new SchemaReference.Model(model.generatedName()));
    }

    private Set<SchemaReference> collect(SchemaReference reference) {
        Set<SchemaReference> references = new HashSet<>();
        switch (reference) {
            case SchemaReference.Model type -> {
                Model model = model(type);
                for (var field : model.fields()) {
                    add(references, field.read());
                    if (field.write() != field.read()) add(references, field.write());
                }
                if (model.program() != null) {
                    references.addAll(javaReferences.collect(model.program().decode()));
                    references.addAll(javaReferences.collect(model.program().encode()));
                    for (var helper : model.program().helpers()) references.addAll(javaReferences.collect(helper));
                }
                for (var validation : model.validations()) references.addAll(javaReferences.collect(validation));
            }
            case SchemaReference.Dispatch referenceTable -> {
                Dispatch table = tablesByName.get(referenceTable.name());
                if (table == null) throw new Unsupported("Unresolved recursive codec table: " + referenceTable.name());
                add(references, table.key());
                add(references, table.implementation());
                for (var branch : table.cases()) add(references, branch.value());
                if (table.fallback() != null) add(references, table.fallback());
            }
        }
        return Set.copyOf(references);
    }

    private Model model(SchemaReference.Model reference) {
        List<Model> candidates = modelsByJavaName.get(reference.javaName());
        if (candidates == null) throw new Unsupported("Unresolved generated model: " + reference.javaName());
        if (candidates.size() != 1) throw new Unsupported("Conflicting generated models: " + reference.javaName());
        return candidates.getFirst();
    }

    private void add(Set<SchemaReference> references, Wire wire) {
        if (ComponentReferences.uses(wire.kind())) {
            var component = tableOrder.stream()
                    .filter(table -> table.registry().equals("DATA_COMPONENT_TYPE"))
                    .findFirst()
                    .orElseThrow(() -> new Unsupported("Unresolved data-component registry types"));
            references.add(new SchemaReference.Dispatch(component.name()));
        }
        wire.kind()
                .references(WireShape.Kind.DISPATCH)
                .forEach(ref -> references.add(new SchemaReference.Dispatch(ref.name())));
        wire.kind().references(WireShape.Kind.MODEL).forEach(ref -> {
            var model = modelsById.get(ref.name());
            if (model != null) references.add(new SchemaReference.Model(model.generatedName()));
            else throw new Unsupported("Unresolved source model: " + ref.name());
        });
        references.addAll(javaReferences.type(wire.type()));
        references.addAll(javaReferences.collect(wire.codec()));
    }
}
