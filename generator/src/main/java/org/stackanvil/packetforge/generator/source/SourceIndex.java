package org.stackanvil.packetforge.generator.source;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves explicit imports and nested classes without loading classes. */
public final class SourceIndex {
    public record Source(String name, CompilationUnit unit, TypeDeclaration<?> declaration) {
        public List<ClassOrInterfaceType> parents() {
            List<ClassOrInterfaceType> parents = new ArrayList<>();
            if (declaration instanceof RecordDeclaration record) parents.addAll(record.getImplementedTypes());
            if (declaration instanceof ClassOrInterfaceDeclaration type) {
                parents.addAll(type.getImplementedTypes());
                parents.addAll(type.getExtendedTypes());
            }
            return parents;
        }

        public RecordDeclaration wireRecord(String reason) {
            if (!(declaration instanceof RecordDeclaration record)
                    || record.getMembers().stream()
                            .anyMatch(member -> member.isCompactConstructorDeclaration()
                                    || member instanceof com.github.javaparser.ast.body.ConstructorDeclaration c
                                            && c.getParameters().size()
                                                    == record.getParameters().size()))
                throw new Unsupported(reason + ": " + name);
            return record;
        }

        public Expression initializer(String field) {
            return findInitializer(field)
                    .orElseThrow(() -> new Unsupported("Missing initializer for " + name + "." + field));
        }

        public Optional<Expression> findInitializer(String field) {
            return declaration
                    .getFieldByName(field)
                    .flatMap(f -> f.getVariables().stream()
                            .filter(v -> v.getNameAsString().equals(field))
                            .findFirst())
                    .flatMap(v -> v.getInitializer());
        }

        /** Name and arity must identify one implementation. Never guess which overload is on the wire. */
        public MethodDeclaration method(String method, int arity) {
            var matches = declaration.getMethodsByName(method).stream()
                    .filter(m -> m.getParameters().size() == arity)
                    .toList();
            if (matches.size() != 1 || matches.getFirst().getBody().isEmpty())
                throw new Unsupported(
                        "Expected one implementation of " + name + "." + method + " with " + arity + " parameters");
            return matches.getFirst();
        }
    }

    private final Path root;
    private final JavaParser parser =
            new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
    private final Map<Path, CompilationUnit> units = new HashMap<>();

    public SourceIndex(Path root) {
        this.root = root;
    }

    public Source source(String name, Source context) {
        return source(resolve(name, context));
    }

    public Source source(String name) {
        String top = name;
        Path file = root.resolve(top.replace('.', '/') + ".java");
        while (!Files.exists(file) && top.contains(".")) {
            top = top.substring(0, top.lastIndexOf('.'));
            file = root.resolve(top.replace('.', '/') + ".java");
        }
        if (!Files.exists(file)) throw new Unsupported("Missing source: " + name);
        Path sourceFile = file;
        CompilationUnit unit = units.computeIfAbsent(file, ignored -> {
            try {
                var result = parser.parse(sourceFile);
                if (!result.isSuccessful())
                    throw new Unsupported("Cannot parse "
                            + sourceFile.getFileName()
                            + ": "
                            + result.getProblems().getFirst().getMessage());
                return result.getResult().orElseThrow();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        String relative = name.substring(top.lastIndexOf('.') + 1);
        TypeDeclaration<?> declaration = null;
        for (String part : relative.split("\\.")) {
            var members = declaration == null ? unit.getTypes() : declaration.getMembers();
            declaration = members.stream()
                    .filter(x -> x instanceof TypeDeclaration<?> t
                            && t.getNameAsString().equals(part))
                    .map(x -> (TypeDeclaration<?>) x)
                    .findFirst()
                    .orElseThrow(() -> new Unsupported("Missing declaration: " + name));
        }
        return new Source(name, unit, declaration);
    }

    public String resolve(String name, Source context) {
        String first = name.split("\\.")[0];
        for (var imported : context.unit().getImports()) {
            if (!imported.isStatic()
                    && !imported.isAsterisk()
                    && imported.getName().getIdentifier().equals(first))
                return imported.getNameAsString() + name.substring(first.length());
        }
        if (first.equals(context.declaration().getNameAsString())) {
            return context.name().substring(0, context.name().length() - first.length()) + name;
        }
        // An unqualified nested type can refer to a member of the current class.
        if (context.declaration().getMembers().stream()
                .anyMatch(x ->
                        x instanceof TypeDeclaration<?> t && t.getNameAsString().equals(first)))
            return context.name() + "." + name;
        // Imports and nested declarations take precedence over package-name conventions.
        if (name.contains(".") && Character.isLowerCase(name.charAt(0))) return name;
        return context.unit().getPackageDeclaration().orElseThrow().getNameAsString() + "." + name;
    }

    public static final class InvalidLayout extends Unsupported {
        public InvalidLayout(String reason) {
            super(reason);
        }

        public InvalidLayout(RuntimeException cause) {
            super(cause);
        }
    }

    public static class Unsupported extends RuntimeException {
        public Unsupported(RuntimeException failure) {
            super(failure.getMessage(), failure);
        }

        public Unsupported(String message) {
            super(message);
        }
    }
}
