package org.stackanvil.packetforge.generator.emit;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.TypeParameter;
import java.util.*;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.JavaTypeNames;

/** Resolves imports once the entire generated file, including its nested types, is known. */
final class ImportResolver {
    private static final Set<String> COMMONS = runtimeTypes();

    private static Set<String> runtimeTypes() {
        try (var stream = Objects.requireNonNull(ImportResolver.class.getResourceAsStream("/commons-types.txt"))) {
            return Set.copyOf(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .lines()
                    .toList());
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private final String packageName;
    private final Set<String> topLevel = new HashSet<>();
    private final Set<String> declared = new HashSet<>();
    private final Set<String> simpleUses = new HashSet<>();
    private final Map<String, String> imports = new HashMap<>();
    private final Map<String, Set<String>> candidates = new HashMap<>();
    private final List<Use> uses = new ArrayList<>();

    private record Use(String qualified, String simple, Runnable shorten) {}

    private ImportResolver(CompilationUnit unit) {
        packageName = unit.getPackageDeclaration().orElseThrow().getNameAsString();
        for (var entry : unit.getImports()) {
            if (entry.isStatic() || entry.isAsterisk())
                throw new IllegalArgumentException("Expected explicit type import: " + entry);
            imports.put(entry.getName().getIdentifier(), entry.getNameAsString());
        }
    }

    static CompilationUnit resolve(CompilationUnit unit) {
        var resolver = new ImportResolver(unit);
        resolver.collect(unit);
        resolver.apply(unit);
        return unit;
    }

    private void collect(CompilationUnit unit) {
        // Use file-wide reservations. A short name must be safe in every nested scope.
        unit.findAll(TypeDeclaration.class).forEach(n -> {
            if (n.isTopLevelType()) topLevel.add(n.getNameAsString());
            else declared.add(n.getNameAsString());
        });
        unit.findAll(TypeParameter.class).forEach(n -> declared.add(n.getNameAsString()));
        unit.findAll(Parameter.class).forEach(n -> declared.add(n.getNameAsString()));
        unit.findAll(VariableDeclarator.class).forEach(n -> declared.add(n.getNameAsString()));
        unit.findAll(EnumConstantDeclaration.class).forEach(n -> declared.add(n.getNameAsString()));
        unit.findAll(TypePatternExpr.class).forEach(n -> declared.add(n.getNameAsString()));

        for (var type : unit.findAll(ClassOrInterfaceType.class)) {
            if (type.getScope().isEmpty()) simpleUses.add(type.getNameAsString());
            else candidate(type.getNameWithScope(), type::removeScope);
        }
        for (var name : unit.findAll(NameExpr.class)) {
            var id = name.getNameAsString();
            if (!id.contains(".")) simpleUses.add(id);
            else candidate(id, () -> name.setName(simple(id)));
        }
        for (var field : unit.findAll(FieldAccessExpr.class)) {
            var parent = field.getParentNode().orElse(null);
            if (!(parent instanceof FieldAccessExpr
                    || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == field
                    || parent instanceof MethodReferenceExpr)) continue;
            String qualified = JavaTypeNames.qualified(field);
            if (qualified == null || declared.contains(qualified.substring(0, qualified.indexOf('.')))) continue;
            candidate(qualified, () -> field.replace(JavaAst.name(field.getNameAsString())));
        }
    }

    // Only shorten the top-level type. Map.Entry and Type.CONSTANT keep their owner.
    private void candidate(String qualified, Runnable shorten) {
        String name = simple(qualified);
        if (!Character.isUpperCase(name.charAt(0))) return;
        String owner = qualified.substring(0, qualified.lastIndexOf('.'));
        for (String part : owner.split("\\.")) if (!Character.isLowerCase(part.charAt(0))) return;
        candidates.computeIfAbsent(name, k -> new HashSet<>()).add(qualified);
        uses.add(new Use(qualified, name, shorten));
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private void apply(CompilationUnit unit) {
        var needed = new TreeSet<String>();
        for (String name : simpleUses) {
            if (topLevel.contains(name)) continue;
            if (!declared.contains(name) && COMMONS.contains(name))
                imports.putIfAbsent(name, "org.stackanvil.packetforge.commons." + name);
            if (imports.containsKey(name)) needed.add(imports.get(name));
        }
        for (var use : uses) {
            String name = use.simple();
            if (declared.contains(name) || candidates.get(name).size() != 1) continue;
            String owner = use.qualified().substring(0, use.qualified().lastIndexOf('.'));
            if (topLevel.contains(name) && !owner.equals(packageName)) continue;
            boolean implicit = owner.equals(packageName) || owner.equals("java.lang");
            String existing = imports.get(name);
            if (existing != null && !existing.equals(use.qualified())) continue;
            if (simpleUses.contains(name) && existing == null && !implicit) continue;
            use.shorten().run();
            if (!implicit) needed.add(use.qualified());
        }
        unit.getImports().clear();
        for (var name : needed) unit.getImports().add(new ImportDeclaration(name, false, false));
    }
}
