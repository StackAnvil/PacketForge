package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.visitor.ModifierVisitor;
import com.github.javaparser.ast.visitor.Visitable;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Maps constructor arguments to declared fields without executing constructors. */
final class ObjectProjection {
    private final Analyzer analyzer;
    private final SourceIndex.Source source;
    private final ImperativeTypes types;

    ObjectProjection(Analyzer analyzer, SourceIndex.Source source, ImperativeTypes types) {
        this.analyzer = analyzer;
        this.source = source;
        this.types = types;
    }

    Map<String, Expression> fields(SourceIndex.Source target, NodeList<Expression> arguments, Set<String> visited) {
        if (!visited.add(target.name() + "#" + arguments.size()))
            throw new Unsupported("Recursive constructor delegation");
        if (target.declaration() instanceof RecordDeclaration record
                && record.getParameters().size() == arguments.size()) {
            Map<String, Expression> result = new HashMap<>();
            for (int i = 0; i < arguments.size(); i++)
                result.put(
                        record.getParameter(i).getNameAsString(),
                        arguments.get(i).clone());
            return result;
        }
        var constructor = constructor(target, arguments);
        Map<String, Expression> parameters = new HashMap<>(), result = new HashMap<>();
        for (int i = 0; i < arguments.size(); i++)
            parameters.put(constructor.getParameter(i).getNameAsString(), arguments.get(i));
        for (var statement : constructor.getBody().getStatements()) {
            if (statement instanceof ExplicitConstructorInvocationStmt invocation && invocation.isThis())
                result.putAll(fields(target, substituted(invocation.getArguments(), parameters), visited));
            else if (statement instanceof ExplicitConstructorInvocationStmt invocation
                    && !invocation.isThis()
                    && target.declaration() instanceof ClassOrInterfaceDeclaration clazz
                    && clazz.getExtendedTypes().size() == 1) {
                var parent = analyzer.index.source(
                        analyzer.index.resolve(clazz.getExtendedTypes().get(0).getNameWithScope(), target));
                result.putAll(fields(parent, substituted(invocation.getArguments(), parameters), visited));
            } else if (statement instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof AssignExpr assignment
                    && assignment.getTarget() instanceof FieldAccessExpr field
                    && field.getScope() instanceof ThisExpr
                    && assignment.getOperator() == AssignExpr.Operator.ASSIGN)
                result.put(field.getNameAsString(), substitute(assignment.getValue(), parameters));
            else throw new Unsupported("Constructor contains non-assignment behavior");
        }
        return result;
    }

    private ConstructorDeclaration constructor(SourceIndex.Source target, NodeList<Expression> arguments) {
        var constructors = target.declaration().getMembers().stream()
                .filter(m -> m instanceof ConstructorDeclaration c
                        && c.getParameters().size() == arguments.size())
                .map(m -> (ConstructorDeclaration) m)
                .filter(c -> parametersMatch(c, arguments))
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Ambiguous value constructor");
        return constructors.getFirst();
    }

    private boolean parametersMatch(ConstructorDeclaration constructor, NodeList<Expression> arguments) {
        for (int i = 0; i < arguments.size(); i++) {
            String actual = types.expressionType(arguments.get(i));
            if (actual != null
                    && !simple(actual).equals(simple(constructor.getParameter(i).getTypeAsString()))) return false;
        }
        return true;
    }

    private static NodeList<Expression> substituted(
            NodeList<Expression> arguments, Map<String, Expression> parameters) {
        NodeList<Expression> values = new NodeList<>();
        arguments.forEach(argument -> values.add(substitute(argument, parameters)));
        return values;
    }

    static Expression substitute(Expression expression, Map<String, Expression> parameters) {
        return (Expression) expression
                .clone()
                .accept(
                        new ModifierVisitor<Void>() {
                            @Override
                            public Visitable visit(NameExpr name, Void ignored) {
                                return parameters.containsKey(name.getNameAsString())
                                        ? parameters.get(name.getNameAsString()).clone()
                                        : name;
                            }
                        },
                        null);
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
