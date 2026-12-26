package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.declaredType;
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

    private record Decoded(String name, Expression value) {}

    List<Field> memberCodec(MethodCallExpr call, SourceIndex.Source source) {
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz
                && !clazz.getExtendedTypes().isEmpty())
            throw new Unsupported("Inherited packet/value layout: " + source.name());
        if (call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof MethodReferenceExpr writer)
                || !(call.getArgument(1) instanceof MethodReferenceExpr reader))
            throw new Unsupported("Codec is not a writer/constructor pair");
        if (!reader.getIdentifier().equals("new")
                || !index.resolve(reader.getScope().toString(), source).equals(source.name())
                || !index.resolve(writer.getScope().toString(), source).equals(source.name()))
            throw new Unsupported("Codec reader is not its constructor");
        var constructors = source.declaration().getMembers().stream()
                .filter(x -> x instanceof ConstructorDeclaration c
                        && c.getParameters().size() == 1
                        && CodecMethods.buffer(c.getParameter(0).getTypeAsString()))
                .map(x -> (ConstructorDeclaration) x)
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Expected one buffer constructor");
        var constructor = constructors.getFirst();
        String input = constructor.getParameter(0).getNameAsString();
        List<Decoded> decoded = new ArrayList<>();
        var statements = new ArrayList<>(constructor.getBody().getStatements());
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
        analyzer.validations.put(source.name(), List.copyOf(guards));
        if (statements.size() == 1
                && statements.get(0) instanceof ExplicitConstructorInvocationStmt invocation
                && invocation.isThis()
                && source.declaration() instanceof RecordDeclaration record) {
            if (invocation.getArguments().size() != record.getParameters().size())
                throw new Unsupported("Record constructor arity mismatch");
            for (int i = 0; i < record.getParameters().size(); i++)
                decoded.add(new Decoded(record.getParameter(i).getNameAsString(), invocation.getArgument(i)));
        } else {
            for (Statement statement : statements) {
                if (!(statement instanceof ExpressionStmt expr)
                        || !(expr.getExpression() instanceof AssignExpr assignment)
                        || assignment.getOperator() != AssignExpr.Operator.ASSIGN)
                    throw new Unsupported(
                            "Reader has control flow or intermediate operations: " + shortText(statement));
                decoded.add(new Decoded(directField(assignment.getTarget()), assignment.getValue()));
            }
        }
        List<MethodDeclaration> writers = source.declaration().getMethodsByName(writer.getIdentifier()).stream()
                .filter(m -> m.getParameters().size() == 1
                        && CodecMethods.buffer(m.getParameter(0).getTypeAsString()))
                .toList();
        if (writers.size() != 1) throw new Unsupported("Expected one buffer writer");
        var method = writers.getFirst();
        String output = method.getParameter(0).getNameAsString();
        List<Field> fields = new ArrayList<>();
        var writes = method.getBody().orElseThrow().getStatements();
        if (writes.size() != decoded.size()) throw new Unsupported("Reader/writer operation counts differ");
        for (int i = 0; i < writes.size(); i++) {
            Decoded read = decoded.get(i);
            if (!(writes.get(i) instanceof ExpressionStmt expr)
                    || !(expr.getExpression() instanceof MethodCallExpr write))
                throw new Unsupported("Writer has control flow or intermediate operations");
            Wire readWire = analyzer.buffers.read(read.value(), input, source);
            Wire writeWire = analyzer.buffers.write(write, output, read.name(), readWire, source);
            if (!readWire.shape().equals(writeWire.shape()) || !readWire.type().equals(writeWire.type()))
                throw new Unsupported("Reader/writer wire types differ for " + read.name());
            fields.add(new Field(read.name(), declaredType(read.name(), source), readWire, writeWire));
        }
        Set<String> names = new HashSet<>();
        for (Field field : fields) if (!names.add(field.name())) throw new Unsupported("Repeated field assignment");
        if (source.declaration() instanceof RecordDeclaration record
                && record.getParameters().size() != fields.size())
            throw new Unsupported("Record contains fields outside its wire layout");
        return fields;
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
