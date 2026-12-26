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
                && guard.getElseStmt().isEmpty()) {
            var thrown = guard.getThenStmt().isBlockStmt()
                            && guard.getThenStmt().asBlockStmt().getStatements().size() == 1
                    ? guard.getThenStmt().asBlockStmt().getStatement(0)
                    : guard.getThenStmt();
            if (!(thrown instanceof ThrowStmt throwing)
                    || !(throwing.getExpression() instanceof ObjectCreationExpr creation)
                    || !creation.getTypeAsString().equals("IllegalArgumentException")
                    || !guard.findAll(MethodCallExpr.class).isEmpty()) break;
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
        Set<String> names = fields.stream().map(Field::name).collect(java.util.stream.Collectors.toSet());
        List<Statement> guards = new ArrayList<>();
        for (var member : record.getMembers())
            if (member instanceof CompactConstructorDeclaration constructor)
                for (var statement : constructor.getBody().getStatements()) {
                    if (!(statement instanceof IfStmt guard)
                            || guard.getElseStmt().isPresent()) continue;
                    Statement body = guard.getThenStmt();
                    if (body instanceof BlockStmt block && block.getStatements().size() == 1)
                        body = block.getStatement(0);
                    if (!(body instanceof ThrowStmt thrown)
                            || !(thrown.getExpression() instanceof ObjectCreationExpr exception)
                            || !exception.getTypeAsString().equals("IllegalArgumentException")) continue;
                    if (guard.findAll(NameExpr.class).stream().anyMatch(n -> !names.contains(n.getNameAsString())))
                        continue;
                    if (guard.findAll(FieldAccessExpr.class).stream()
                            .anyMatch(f -> !(f.getScope() instanceof ThisExpr))) continue;
                    boolean unsafe = false;
                    for (var call : guard.findAll(MethodCallExpr.class)) {
                        if (!Set.of("size", "isEmpty").contains(call.getNameAsString())
                                || !call.getArguments().isEmpty()
                                || !(call.getScope().orElse(null) instanceof NameExpr name)) {
                            unsafe = true;
                            break;
                        }
                        var field = fields.stream()
                                .filter(f -> f.name().equals(name.getNameAsString()))
                                .findFirst()
                                .orElse(null);
                        if (field == null || !field.read().type().startsWith("java.util.")) {
                            unsafe = true;
                            break;
                        }
                    }
                    if (!unsafe) guards.add(guard.clone());
                }
        return List.copyOf(guards);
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
                var body = methods.getFirst().getBody().orElseThrow();
                if (body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt returned)
                    return directField(returned.getExpression().orElseThrow());
            }
        }
        var accessor = FIELD_GETTER.matchLambda(expression, "value");
        if (accessor.isPresent()) return accessor.get().name("field");
        throw new Unsupported("Composite getter is not a direct field accessor: " + shortText(expression));
    }
}
