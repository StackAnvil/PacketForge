package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers boolean context gates and context-selected codec fields. */
record ContextModifierAnalyzer(Analyzer analyzer) {
    private static final AstPattern SELECTOR = AstPattern.expression("$getter.apply($context)");

    private static final AstPattern READ = AstPattern.statement("""
        if (!$context.$flag()) throw new SkipPacketDecoderException($$message);
        else $$accepted: {}
        """);
    private static final AstPattern WRITE = AstPattern.statement("""
        {
            if (!$context.$flag()) throw new SkipPacketEncoderException($$message);
            $original.encode($output, $value);
        }
        """);
    private static final AstPattern FLAG = AstPattern.expression("$context.$flag()");

    ContextRule lower(Expression modifier, SourceIndex.Source source, Model root) {
        if (modifier instanceof NameExpr name) {
            Expression initializer = source.initializer(name.getNameAsString());
            if (!(initializer instanceof LambdaExpr lambda)
                    || lambda.getParameters().size() != 2
                    || !(lambda.getBody() instanceof ExpressionStmt expression)
                    || !(expression.getExpression() instanceof ObjectCreationExpr created)
                    || created.getAnonymousClassBody().isEmpty())
                throw new Unsupported("Unknown codec modifier initializer");
            String original = lambda.getParameter(0).getNameAsString(),
                    context = lambda.getParameter(1).getNameAsString();
            var methods = CodecMethods.of(created);
            var gate = READ.require(
                    methods.read(), AstPattern.bindings().withName("context", context), "Unknown codec read gate");
            WRITE.require(
                    methods.write(),
                    gate.withName("original", original)
                            .withName("output", methods.output())
                            .withName("value", methods.value()),
                    "Codec write gate differs from reader");
            if (!AstPattern.named(methods.decoder(gate.block("accepted")), original))
                throw new Unsupported("Codec gate changes the accepted wire layout");
            var rejection = gate.expression("message", StringLiteralExpr.class)
                    .orElseThrow(() -> new Unsupported("Expected literal rejection"))
                    .asString();
            String predicate = gate.name("flag");
            declaredFlag(source, predicate);
            return new ContextRule(predicate, root.originalName(), "", rejection);
        }
        if (modifier instanceof MethodCallExpr call
                && call.getScope().isEmpty()
                && call.getArguments().size() == 1
                && call.getArgument(0) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 1
                && lambda.getBody() instanceof ExpressionStmt expression
                && expression.getExpression() instanceof ConditionalExpr selection) {
            var helper = source.method(call.getNameAsString(), 1);
            if (!helper.isStatic()) throw new Unsupported("Expected a static codec selection helper");
            var returned = helper.getBody().orElseThrow();
            if (returned.getStatements().size() != 1
                    || !(returned.getStatement(0) instanceof ReturnStmt result)
                    || !(result.getExpression().orElse(null) instanceof LambdaExpr factory)
                    || factory.getParameters().size() != 2
                    || !(factory.getBody() instanceof ExpressionStmt body)
                    || !(body.getExpression() instanceof ObjectCreationExpr created)
                    || created.getAnonymousClassBody().isEmpty())
                throw new Unsupported("Codec selection helper has extra operations");
            var methods = CodecMethods.of(created);
            String getter = helper.getParameter(0).getNameAsString(),
                    context = factory.getParameter(1).getNameAsString();
            var expected = AstPattern.bindings().withName("getter", getter).withName("context", context);
            for (var target : List.of(methods.decoder(methods.read()), methods.encoder(methods.write()))) {
                SELECTOR.require(
                        AstPattern.unwrapped(target), expected, "Codec selector does not use the captured context");
            }
            String predicate = FLAG.require(
                            selection.getCondition(),
                            AstPattern.bindings()
                                    .withName("context", lambda.getParameter(0).getNameAsString()),
                            "Expected context flag")
                    .name("flag");
            Model allowed = selected(selection.getThenExpr(), source),
                    fallback = selected(selection.getElseExpr(), source);
            if (!allowed.originalName().equals(root.originalName())
                    || allowed.fields().size() != fallback.fields().size())
                throw new Unsupported("Context selector does not preserve its packet layout");
            for (int i = 0; i < allowed.fields().size(); i++) {
                var left = allowed.fields().get(i);
                var right = fallback.fields().get(i);
                if (!left.name().equals(right.name())
                        || !left.read().type().equals(right.read().type()))
                    throw new Unsupported("Context-selected packet fields have different types");
            }
            declaredFlag(source, predicate);
            return new ContextRule(predicate, allowed.originalName(), fallback.originalName(), "");
        }
        throw new Unsupported("Unknown context-dependent codec modifier");
    }

    private void declaredFlag(SourceIndex.Source source, String predicate) {
        var contexts = source.declaration().getMembers().stream()
                .filter(m -> m instanceof ClassOrInterfaceDeclaration c
                        && c.getNameAsString().equals("Context")
                        && c.isInterface())
                .map(m -> (ClassOrInterfaceDeclaration) m)
                .toList();
        if (contexts.size() != 1) throw new Unsupported("Codec context has no declared flag interface");
        var methods = contexts.getFirst().getMethodsByName(predicate);
        if (methods.size() != 1
                || !methods.getFirst().getTypeAsString().equals("boolean")
                || !methods.getFirst().getParameters().isEmpty()
                || methods.getFirst().getBody().isPresent())
            throw new Unsupported("Codec predicate is not a declared boolean context flag");
    }

    private Model selected(Expression expression, SourceIndex.Source source) {
        if (!(expression instanceof FieldAccessExpr field))
            throw new Unsupported("Selected packet codec is not a field");
        return analyzer.model(analyzer.index.resolve(field.getScope().toString(), source), field.getNameAsString());
    }
}
