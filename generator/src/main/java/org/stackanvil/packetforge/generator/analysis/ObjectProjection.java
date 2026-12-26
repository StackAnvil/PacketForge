package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.function.Function;
import org.stackanvil.packetforge.generator.analysis.ExpressionEvaluator.Value;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Source;

/** Follow constructor delegation once, preserving either source environments or projected Java expressions. */
record ObjectProjection<T>(SourceIndex index, Resolver<T> resolver, Function<T, String> typeOf, boolean capture) {
    interface Resolver<T> {
        T resolve(Expression expression, Source owner, Map<String, T> arguments);
    }

    private static final AstPattern ASSIGN = AstPattern.statement("this.$field = $$value;");

    static void capture(SourceIndex index, Source owner, List<Value> arguments, Map<String, Value> fields) {
        var projection = new ObjectProjection<Value>(
                index,
                (expr, source, variables) -> new Value(expr, source, variables, List.of()),
                ignored -> null,
                true);
        projection.bind(owner, arguments, fields, new HashSet<>());
    }

    static Map<String, Expression> fields(
            SourceIndex index, ImperativeTypes types, Source owner, List<Expression> arguments) {
        var projection = new ObjectProjection<Expression>(
                index, (expr, source, variables) -> substitute(expr, variables), types::expressionType, false);
        Map<String, Expression> fields = new HashMap<>();
        projection.bind(owner, arguments, fields, new HashSet<>());
        return fields;
    }

    private void bind(Source owner, List<T> arguments, Map<String, T> fields, Set<String> visited) {
        if (!visited.add(owner.name() + "#" + arguments.size()))
            throw new Unsupported("Recursive constructor delegation");

        String prefix = capture ? "$field:" : "";
        if (owner.declaration() instanceof RecordDeclaration record
                && (capture || record.getParameters().size() == arguments.size())) {
            if (record.getParameters().size() != arguments.size())
                throw new Unsupported("Codec record constructor arity differs");
            for (int i = 0; i < arguments.size(); i++)
                fields.put(prefix + record.getParameter(i).getNameAsString(), arguments.get(i));
            return;
        }
        var candidates = owner.declaration().getConstructors().stream()
                .filter(c -> c.getParameters().size() == arguments.size())
                .filter(c -> capture || parametersMatch(c, arguments))
                .toList();
        if (capture && candidates.isEmpty() && arguments.isEmpty()) return;
        if (candidates.size() != 1) throw new Unsupported("Ambiguous value constructor: " + owner.name());
        var constructor = candidates.getFirst();
        Map<String, T> variables = capture ? new HashMap<>(fields) : new HashMap<>();
        parameters(constructor, arguments, variables);
        for (var statement : constructor.getBody().getStatements()) {
            if (statement instanceof ExplicitConstructorInvocationStmt call) {
                var target = owner;
                if (!call.isThis()) {
                    if (!(owner.declaration() instanceof ClassOrInterfaceDeclaration clazz)
                            || clazz.getExtendedTypes().size() != 1)
                        throw new Unsupported("Unknown superclass constructor");
                    target = index.source(
                            clazz.getExtendedTypes().getFirst().orElseThrow().getNameWithScope(), owner);
                }
                bind(
                        target,
                        call.getArguments().stream()
                                .map(e -> resolver.resolve(e, owner, variables))
                                .toList(),
                        fields,
                        visited);
            } else {
                var assignment = ASSIGN.match(statement);
                if (assignment.isPresent()) {
                    var m = assignment.get();
                    fields.put(prefix + m.name("field"), resolver.resolve(m.expression("value"), owner, variables));
                } else if (!capture) throw new Unsupported("Constructor contains non-assignment behavior");
            }
        }
    }

    private static <T> void parameters(
            ConstructorDeclaration constructor, List<T> arguments, Map<String, T> variables) {
        for (int i = 0; i < arguments.size(); i++)
            variables.put(constructor.getParameter(i).getNameAsString(), arguments.get(i));
    }

    private boolean parametersMatch(ConstructorDeclaration constructor, List<T> arguments) {
        for (int i = 0; i < arguments.size(); i++) {
            String actual = typeOf.apply(arguments.get(i));
            if (actual != null
                    && !simple(actual).equals(simple(constructor.getParameter(i).getTypeAsString()))) return false;
        }
        return true;
    }

    /** Overloads are safe only when every candidate yields the same discriminator. */
    static Expression enumField(EnumDeclaration owner, EnumConstantDeclaration entry, String field) {
        return enumField(owner.getConstructors(), entry.getArguments(), field, new HashSet<>());
    }

    private static Expression enumField(
            List<ConstructorDeclaration> constructors,
            List<Expression> arguments,
            String field,
            Set<ConstructorDeclaration> visited) {
        Set<Expression> values = new HashSet<>();
        for (var constructor : constructors) {
            if (constructor.getParameters().size() != arguments.size() || !visited.add(constructor)) continue;
            Map<String, Expression> variables = new HashMap<>();
            parameters(constructor, arguments, variables);
            for (var statement : constructor.getBody().getStatements()) {
                if (statement instanceof ExplicitConstructorInvocationStmt call && call.isThis()) {
                    var forwarded = call.getArguments().stream()
                            .map(e -> substitute(e, variables))
                            .toList();
                    values.add(enumField(constructors, forwarded, field, visited));
                }
                ASSIGN.match(statement, AstPattern.bindings().withName("field", field))
                        .ifPresent(m -> values.add(substitute(m.expression("value"), variables)));
            }
            visited.remove(constructor);
        }
        if (values.size() != 1) throw new Unsupported("Ambiguous enum constructor ID: " + field);
        return values.iterator().next();
    }

    private static Expression substitute(Expression expression, Map<String, Expression> parameters) {
        if (expression instanceof NameExpr name)
            return parameters.getOrDefault(name.getNameAsString(), expression).clone();
        var copy = expression.clone();
        for (var name : copy.findAll(NameExpr.class)) {
            var argument = parameters.get(name.getNameAsString());
            if (argument != null) name.replace(argument.clone());
        }
        return copy;
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
