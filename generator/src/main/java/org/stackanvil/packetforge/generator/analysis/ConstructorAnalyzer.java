package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.directField;
import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Checks constructor order, direct getters and validation guards. */
final class ConstructorAnalyzer {
    private final Analyzer analyzer;
    private final SourceIndex index;

    ConstructorAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }

    ModelLayout memberCodec(MethodCallExpr call, SourceIndex.Source source) {
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                && !clazz.getExtendedTypes().isEmpty())
            throw new Unsupported("Inherited packet/value layout: " + source.name());
        var methods = CodecMethods.member(call, source, index);
        if (!methods.constructor()) throw new Unsupported("Codec reader is not its constructor");
        String input = methods.input(), output = methods.output();
        List<CodecHeader.Read> decoded = new ArrayList<>();
        var statements = new ArrayList<>(methods.read().getStatements());
        List<Statement> guards = new ArrayList<>();
        while (!statements.isEmpty()
                && statements.getLast() instanceof IfStmt guard
                && isRejection(guard)
                && guard.findFirst(MethodCallExpr.class).isEmpty()) {
            IfStmt copy = guard.clone();
            for (var access : new ArrayList<>(copy.findAll(FieldAccessExpr.class)))
                if (access.getScope() instanceof ThisExpr) access.replace(new NameExpr(access.getNameAsString()));
            guards.addFirst(copy);
            statements.removeLast();
        }

        if (statements.size() == 1
                && statements.get(0) instanceof ExplicitConstructorInvocationStmt invocation
                && invocation.isThis()
                && source.declaration() instanceof RecordDeclaration record) {
            if (invocation.getArguments().size() != record.getParameters().size())
                throw new Unsupported("Record constructor arity mismatch");
            for (int i = 0; i < record.getParameters().size(); i++)
                decoded.add(CodecHeader.Read.field(
                        record.getParameter(i).getNameAsString(), invocation.getArgument(i), source));
        } else {
            for (var statement : statements) decoded.add(CodecHeader.assignment(statement, source));
        }
        var fields = CodecHeader.pair(analyzer, decoded, methods.write().getStatements(), input, output, source);
        Set<String> names = new HashSet<>();
        for (Field field : fields) if (!names.add(field.name())) throw new Unsupported("Repeated field assignment");
        if (source.declaration() instanceof RecordDeclaration record
                && record.getParameters().size() != fields.size())
            throw new Unsupported("Record contains fields outside its wire layout");
        return ModelLayout.validated(fields, guards);
    }

    List<Statement> recordGuards(String name, List<Field> fields) {
        try {
            return recordGuards(index.source(name), fields);
        } catch (Unsupported externalDomainType) {
            return List.of();
        }
    }

    List<Statement> recordGuards(SourceIndex.Source source, List<Field> fields) {
        if (!(source.declaration() instanceof RecordDeclaration record)) return List.of();
        Set<String> names = new HashSet<>(), collections = new HashSet<>();
        for (var field : fields) {
            names.add(field.name());
            if (field.read().type().startsWith("java.util.")) collections.add(field.name());
        }
        List<Statement> guards = new ArrayList<>();
        for (var constructor : record.getCompactConstructors())
            for (var statement : constructor.getBody().getStatements()) {
                if (!(statement instanceof IfStmt guard) || !isRejection(guard)) continue;
                if (guard.findFirst(NameExpr.class, n -> !names.contains(n.getNameAsString()))
                        .isPresent()) continue;
                if (guard.findFirst(FieldAccessExpr.class, f -> !(f.getScope() instanceof ThisExpr))
                        .isPresent()) continue;
                if (guard.findAll(MethodCallExpr.class).stream()
                        .allMatch(call -> AstPattern.first(call, AstPattern.bindings(), SIZE, EMPTY)
                                .filter(m -> collections.contains(m.name("field")))
                                .isPresent())) guards.add(guard.clone());
            }
        return List.copyOf(guards);
    }

    private static final AstPattern REJECT = AstPattern.statement("if ($$condition) throw $$failure;");
    private static final AstPattern SIZE = AstPattern.expression("$field.size()");
    private static final AstPattern EMPTY = AstPattern.expression("$field.isEmpty()");

    private static boolean isRejection(IfStmt guard) {
        return REJECT.match(guard)
                .map(m -> m.expression("failure") instanceof ObjectCreationExpr error
                        && error.getTypeAsString().equals("IllegalArgumentException"))
                .orElse(false);
    }

    private static final AstPattern FIELD_GETTER = AstPattern.expression("$value.$field");

    String getterField(Expression expression, SourceIndex.Source source) {
        if (expression instanceof MethodReferenceExpr getter
                && index.resolve(getter.getScope().toString(), source).equals(source.name())) {
            String name = getter.getIdentifier();
            if (source.declaration() instanceof RecordDeclaration record
                    && source.declaration().getMethodsByName(name).isEmpty()
                    && record.getParameters().stream()
                            .anyMatch(p -> p.getNameAsString().equals(name))) return name;
            var methods = source.declaration().getMethodsByName(name);
            if (methods.size() == 1
                    && methods.getFirst().getBody().isEmpty()
                    && source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                    && clazz.isInterface()) return name;
            if (methods.size() == 1
                    && methods.getFirst().getParameters().isEmpty()
                    && methods.getFirst().getBody().isPresent()) {
                return directField(AstPattern.returned(methods.getFirst(), Expression.class));
            }
        }
        var accessor = FIELD_GETTER.matchLambda(expression, "value");
        if (accessor.isPresent()) return accessor.get().name("field");
        throw new Unsupported("Composite getter is not a direct field accessor: " + shortText(expression));
    }
}
