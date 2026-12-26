package org.stackanvil.packetforge.generator.source;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/**
 * Matches Java syntax. In {@code $$codec.decode($input)}, {@code $input} binds one name and
 * {@code $$codec} captures a whole expression for the caller to analyze. Repeated bindings must agree.
 * A labeled block such as {@code $$body: {}} captures all statements for a nested rule.
 * Keep calls, argument order and statement counts explicit. Never ignore a captured wire operation.
 *
 * <p>Comments, parentheses, final local modifiers, and single-statement braces do not affect matches.
 */
public final class AstPattern {
    private final Node pattern;

    private AstPattern(Node pattern) {
        this.pattern = pattern;
    }

    public static AstPattern expression(String source) {
        return parsed(parser().parseExpression(source), "expression", source);
    }

    public static AstPattern statement(String source) {
        return parsed(parser().parseStatement(source), "statement", source);
    }

    private static AstPattern parsed(ParseResult<? extends Node> result, String kind, String source) {
        if (!result.isSuccessful()) throw new IllegalArgumentException("Invalid " + kind + " pattern: " + source);
        return new AstPattern(result.getResult().orElseThrow());
    }

    public static Bindings bindings() {
        return new Bindings();
    }

    /** Bind parameters by position, then compare the body. A single return is an expression lambda. */
    public Optional<Bindings> matchLambda(Node actual, String... roles) {
        if (!(actual instanceof LambdaExpr lambda) || lambda.getParameters().size() != roles.length)
            return Optional.empty();
        var known = bindings();
        for (int i = 0; i < roles.length; i++)
            known = known.withName(roles[i], lambda.getParameter(i).getNameAsString());
        if (pattern instanceof Expression) {
            if (unwrap(lambda.getBody()) instanceof ReturnStmt returned)
                return match(returned.getExpression().orElse(null), known);
            return match(lambda.getExpressionBody().orElse(null), known);
        }
        return match(lambda.getBody(), known);
    }

    public static Bindings parameters(MethodDeclaration method, String... roles) {
        if (method.getParameters().size() != roles.length)
            throw new Unsupported("Wrong parameter count for " + method.getNameAsString());
        var names = bindings();
        for (int i = 0; i < roles.length; i++)
            names = names.withName(roles[i], method.getParameter(i).getNameAsString());
        return names;
    }

    /** Parameter names vary between decompilers. Bind roles by position before checking the whole body. */
    public Bindings requireMethod(MethodDeclaration method, String reason, String... roles) {
        return require(method.getBody().orElseThrow(() -> new Unsupported(reason)), parameters(method, roles), reason);
    }

    /** A getter or forwarding factory cannot perform any other work. */
    public static <T extends Expression> T returned(MethodDeclaration method, Class<T> type) {
        var body =
                method.getBody().orElseThrow(() -> new Unsupported("Missing method body: " + method.getNameAsString()));
        if (body.getStatements().size() == 1
                && body.getStatement(0) instanceof ReturnStmt result
                && type.isInstance(result.getExpression().orElse(null)))
            return type.cast(result.getExpression().get());
        throw new Unsupported(
                "Expected a single return of " + type.getSimpleName() + " in " + method.getNameAsString());
    }

    public static boolean calls(MethodCallExpr call, String method, int arity) {
        return call.getNameAsString().equals(method) && call.getArguments().size() == arity;
    }

    public static Expression unwrapped(Expression expression) {
        while (expression instanceof CastExpr || expression instanceof EnclosedExpr)
            expression = expression instanceof CastExpr cast
                    ? cast.getExpression()
                    : expression.asEnclosedExpr().getInner();
        return expression;
    }

    public static boolean named(Expression expression, String name) {
        if (expression instanceof com.github.javaparser.ast.expr.TypeExpr type)
            return type.getType().asString().equals(name);
        return unwrap(expression) instanceof NameExpr identifier
                && identifier.getNameAsString().equals(name);
    }

    public static Optional<Bindings> first(Node actual, Bindings known, AstPattern... patterns) {
        for (var pattern : patterns) {
            var match = pattern.match(actual, known);
            if (match.isPresent()) return match;
        }
        return Optional.empty();
    }

    public record Suffix(int start, Bindings bindings) {}

    public Optional<Suffix> suffix(BlockStmt block, Bindings known) {
        if (!(pattern instanceof BlockStmt expected)) throw new IllegalArgumentException("Expected block pattern");
        int start = block.getStatements().size() - expected.getStatements().size();
        if (start < 0) return Optional.empty();
        var captures = new Bindings(known);
        for (int i = 0; i < expected.getStatements().size(); i++)
            if (!matches(expected.getStatement(i), block.getStatement(start + i), captures)) return Optional.empty();
        return Optional.of(new Suffix(start, captures));
    }

    public Optional<Bindings> match(Node actual) {
        return match(actual, bindings());
    }

    public Optional<Bindings> match(Node actual, Bindings known) {
        if (actual == null) return Optional.empty();
        var bindings = new Bindings(known);
        return matches(pattern, actual, bindings) ? Optional.of(bindings) : Optional.empty();
    }

    /** Each element starts from the same outer bindings. No element may be skipped. */
    public List<Bindings> requireEach(List<? extends Node> nodes, Bindings known, String reason) {
        return nodes.stream().map(node -> require(node, known, reason)).toList();
    }

    public Bindings require(Node actual, Bindings known, String reason) {
        return match(actual, known).orElseThrow(() -> new Unsupported(reason + mismatch(actual, known)));
    }

    /** Replay a failed block only for diagnostics, retaining captures from preceding statements. */
    private String mismatch(Node actual, Bindings known) {
        if (pattern instanceof BlockStmt expected && actual instanceof BlockStmt found) {
            var captures = new Bindings(known);
            int shared = Math.min(
                    expected.getStatements().size(), found.getStatements().size());
            for (int i = 0; i < shared; i++) {
                if (!matches(expected.getStatement(i), found.getStatement(i), captures))
                    return difference(expected.getStatement(i), found.getStatement(i));
            }
            if (expected.getStatements().size() != found.getStatements().size())
                return location(found) + " expected " + expected.getStatements().size() + " statements, found "
                        + found.getStatements().size();
        }
        return difference(pattern, actual);
    }

    private static String difference(Node expected, Node actual) {
        return location(actual) + " expected " + JavaAst.shortText(expected) + ", found "
                + (actual == null ? "no expression" : JavaAst.shortText(actual));
    }

    private static String location(Node actual) {
        return actual == null
                ? "."
                : actual.getBegin().map(p -> " at line " + p.line + ",").orElse(".");
    }

    public String describe() {
        return JavaAst.shortText(pattern);
    }

    private static JavaParser parser() {
        return new JavaParser(
                new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
    }

    private static boolean matches(Object expected, Object actual, Bindings bindings) {
        if (expected instanceof Node expectedNode && actual instanceof Node actualNode) {
            // A labeled empty block captures a complete statement sequence for a nested rule.
            if (expectedNode instanceof LabeledStmt label
                    && label.getLabel().asString().startsWith("$$")
                    && label.getStatement() instanceof BlockStmt empty
                    && empty.isEmpty()) {
                if (!(actualNode instanceof com.github.javaparser.ast.stmt.Statement statement)) return false;
                var body = statement instanceof BlockStmt block ? block : JavaAst.block(statement);
                var previous =
                        bindings.blocks.putIfAbsent(label.getLabel().asString().substring(2), body);
                return previous == null || previous.equals(body);
            }
            return matchesNode(unwrap(expectedNode), unwrap(actualNode), bindings);
        }
        if (expected instanceof Optional<?> left && actual instanceof Optional<?> right) {
            return matches(left.orElse(null), right.orElse(null), bindings);
        }
        if (expected instanceof List<?> left && actual instanceof List<?> right) {
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); i++) if (!matches(left.get(i), right.get(i), bindings)) return false;
            return true;
        }
        return Objects.equals(expected, actual);
    }

    private static boolean matchesNode(Node expected, Node actual, Bindings bindings) {
        if (expected instanceof ClassOrInterfaceType type
                && type.getNameAsString().startsWith("$")
                && type.getScope().isEmpty()
                && type.getTypeArguments().isEmpty()) {
            return actual instanceof Type actualType
                    && bindings.bindType(type.getNameAsString().substring(1), actualType);
        }
        if (expected instanceof NameExpr capture && capture.getNameAsString().startsWith("$$")) {
            return actual instanceof Expression expression
                    && bindings.bindExpression(capture.getNameAsString().substring(2), expression);
        }
        if (expected instanceof NameExpr name && name.getNameAsString().startsWith("$")) {
            return actual instanceof NameExpr value
                    && bindings.bindName(name.getNameAsString().substring(1), value.getNameAsString());
        }
        if (expected instanceof SimpleName name && name.getIdentifier().startsWith("$")) {
            return actual instanceof SimpleName value
                    && bindings.bindName(name.getIdentifier().substring(1), value.getIdentifier());
        }
        if (expected.getClass() != actual.getClass()) return false;
        if (expected instanceof IntegerLiteralExpr left && actual instanceof IntegerLiteralExpr right) {
            return left.asNumber().longValue() == right.asNumber().longValue();
        }
        if (expected instanceof LongLiteralExpr left && actual instanceof LongLiteralExpr right) {
            return left.asNumber().longValue() == right.asNumber().longValue();
        }
        if (expected instanceof StringLiteralExpr left && actual instanceof StringLiteralExpr right) {
            return left.asString().equals(right.asString());
        }
        for (var property : expected.getMetaModel().getAllPropertyMetaModels()) {
            if (property.getName().equals("comment")) continue;
            Object left = property.getValue(expected), right = property.getValue(actual);
            if (expected instanceof MethodReferenceExpr
                    && property.getName().equals("identifier")
                    && left instanceof String identifier
                    && identifier.startsWith("$")) {
                if (!(right instanceof String value) || !bindings.bindName(identifier.substring(1), value))
                    return false;
                continue;
            }
            if (property.getName().equals("modifiers")
                    && (expected instanceof VariableDeclarationExpr || expected instanceof Parameter)) {
                left = withoutFinal(left);
                right = withoutFinal(right);
            }
            if (!matches(left, right, bindings)) return false;
        }
        return true;
    }

    private static Object withoutFinal(Object value) {
        if (!(value instanceof List<?> modifiers)) return value;
        return modifiers.stream()
                .filter(item -> !(item instanceof Modifier modifier) || modifier.getKeyword() != Modifier.Keyword.FINAL)
                .toList();
    }

    private static Node unwrap(Node node) {
        while (true) {
            if (node instanceof EnclosedExpr enclosed) node = enclosed.getInner();
            else if (node instanceof BlockStmt block && block.getStatements().size() == 1) node = block.getStatement(0);
            else return node;
        }
    }

    public static final class Bindings {
        private final Map<String, String> names = new HashMap<>();
        private final Map<String, Expression> expressions = new HashMap<>();
        private final Map<String, Type> types = new HashMap<>();

        private final Map<String, BlockStmt> blocks = new HashMap<>();

        public BlockStmt block(String key) {
            return Objects.requireNonNull(blocks.get(key), key).clone();
        }

        private Bindings() {}

        private Bindings(Bindings source) {
            names.putAll(source.names);
            blocks.putAll(source.blocks);
            types.putAll(source.types);
            expressions.putAll(source.expressions);
        }

        public Bindings withName(String key, String value) {
            var result = new Bindings(this);
            if (!result.bindName(key, value)) throw new IllegalArgumentException("Conflicting name binding: " + key);
            return result;
        }

        public String name(String key) {
            return Optional.ofNullable(names.get(key))
                    .orElseThrow(() -> new IllegalArgumentException("Unbound name: " + key));
        }

        public Expression expression(String key) {
            return Optional.ofNullable(expressions.get(key))
                    .orElseThrow(() -> new IllegalArgumentException("Unbound expression: " + key))
                    .clone();
        }

        private boolean bindExpression(String key, Expression value) {
            Expression normalized = value.clone();
            normalized.walk(Node::removeComment);
            Expression previous = expressions.putIfAbsent(key, normalized);
            return previous == null || previous.equals(normalized);
        }

        public <T extends Expression> Optional<T> expression(String key, Class<T> type) {
            return Optional.of(expression(key)).filter(type::isInstance).map(type::cast);
        }

        public Optional<Bindings> refine(String key, AstPattern pattern) {
            return pattern.match(expression(key), this);
        }

        public <T> T capture(String key, Function<Expression, T> resolve) {
            return resolve.apply(expression(key));
        }

        public String resolvedType(String key, SourceIndex index, SourceIndex.Source source) {
            var captured = type(key);
            if (!(captured instanceof ClassOrInterfaceType named))
                throw new Unsupported("Expected named type for " + key);
            return index.resolve(named.getNameWithScope(), source);
        }

        public boolean resolvesTo(String key, String expected, SourceIndex index, SourceIndex.Source source) {
            return resolvedType(key, index, source).equals(expected);
        }

        public Type type(String key) {
            return Optional.ofNullable(types.get(key))
                    .orElseThrow(() -> new IllegalArgumentException("Unbound type: " + key))
                    .clone();
        }

        private boolean bindName(String key, String value) {
            String previous = names.putIfAbsent(key, value);
            return previous == null || previous.equals(value);
        }

        private boolean bindType(String key, Type value) {
            Type normalized = value.clone();
            normalized.walk(Node::removeComment);
            Type previous = types.putIfAbsent(key, normalized);
            return previous == null || previous.equals(normalized);
        }
    }
}
