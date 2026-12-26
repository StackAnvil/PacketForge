package org.stackanvil.packetforge.generator.source;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnknownType;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Builds Java syntax trees. Clone operands so each use has its own parent and can be renamed independently. */
public final class JavaAst {
    private static final JavaParser PARSER =
            new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));

    private JavaAst() {}

    private static final Map<String, BodyDeclaration<?>> MEMBERS = new HashMap<>();
    private static final Map<String, Expression> EXPRESSIONS = new HashMap<>();

    public static BodyDeclaration<?> member(String pattern, Node... arguments) {
        return fill(
                MEMBERS.computeIfAbsent(pattern, k -> parsed(PARSER.parseBodyDeclaration(k)))
                        .clone(),
                arguments);
    }

    public static Expression expression(String pattern, Node... arguments) {
        return fill(
                EXPRESSIONS
                        .computeIfAbsent(pattern, k -> parsed(PARSER.parseExpression(k)))
                        .clone(),
                arguments);
    }

    /** Substitute typed slots on a fresh tree. Never interpret literals or inserted nodes as slots. */
    private static <T extends Node> T fill(T root, Node[] arguments) {
        var used = new java.util.BitSet();
        for (var node : root.findAll(Node.class, n -> n instanceof NameExpr || n instanceof ClassOrInterfaceType)) {
            String name =
                    node instanceof NameExpr n ? n.getNameAsString() : ((ClassOrInterfaceType) node).getNameAsString();
            if (!name.startsWith("$")
                    || name.length() == 1
                    || !name.substring(1).chars().allMatch(Character::isDigit)) continue;
            int index = Integer.parseInt(name.substring(1));
            if (index >= arguments.length
                    || !(node instanceof NameExpr
                            ? arguments[index] instanceof Expression
                            : arguments[index] instanceof Type)
                    || !node.replace(arguments[index].clone()))
                throw new IllegalArgumentException("Invalid template slot " + name);
            used.set(index);
        }
        if (used.cardinality() != arguments.length) throw new IllegalArgumentException("Unused Java template argument");
        return root;
    }

    public static Type type(String source) {
        return parsed(PARSER.parseType(source));
    }

    public static ClassOrInterfaceType classType(String source) {
        try {
            return type(source).asClassOrInterfaceType();
        } catch (IllegalStateException notClass) {
            throw new Unsupported("Expected a class or interface type: " + source);
        }
    }

    public static NameExpr name(String name) {
        return new NameExpr(name);
    }

    public static Expression qualified(String dotted) {
        String[] parts = dotted.split("\\.");
        Expression result = name(parts[0]);
        for (int i = 1; i < parts.length; i++) result = field(result, parts[i]);
        return result;
    }

    public static FieldAccessExpr field(Expression scope, String name) {
        return new FieldAccessExpr(copy(scope), name);
    }

    public static MethodCallExpr call(Expression scope, String method, Expression... arguments) {
        var call = new MethodCallExpr(copy(scope), method);
        for (Expression argument : arguments) call.addArgument(copy(argument));
        return call;
    }

    public static MethodCallExpr staticCall(String owner, String method, Expression... arguments) {
        return call(qualified(owner), method, arguments);
    }

    private static MethodCallExpr callWithTypeArguments(
            Expression scope, String method, List<String> typeArguments, Expression... arguments) {
        var call = call(scope, method, arguments);
        var types = new NodeList<Type>();
        for (String argument : typeArguments) types.add(type(argument));
        call.setTypeArguments(types);
        return call;
    }

    public static MethodCallExpr staticCallWithTypeArguments(
            String owner, String method, List<String> typeArguments, Expression... arguments) {
        return callWithTypeArguments(qualified(owner), method, typeArguments, arguments);
    }

    public static ObjectCreationExpr object(String type, Expression... arguments) {
        return object(classType(type), arguments);
    }

    public static ObjectCreationExpr object(ClassOrInterfaceType type, Expression... arguments) {
        var argumentsList = new NodeList<Expression>();
        for (Expression argument : arguments) argumentsList.add(copy(argument));
        return new ObjectCreationExpr(null, type.clone(), argumentsList);
    }

    public static ClassExpr classLiteral(String type) {
        return new ClassExpr(type(type));
    }

    public static CastExpr cast(String type, Expression value) {
        return new CastExpr(type(type), copy(value));
    }

    public static CastExpr castEnclosed(String type, Expression value) {
        return cast(type, enclosed(value));
    }

    public static EnclosedExpr enclosed(Expression value) {
        return new EnclosedExpr(copy(value));
    }

    public static ArrayAccessExpr arrayAccess(Expression array, Expression index) {
        return new ArrayAccessExpr(copy(array), copy(index));
    }

    public static MethodReferenceExpr methodReference(String scope, String identifier) {
        var reference = new MethodReferenceExpr();
        reference.setScope(new TypeExpr(type(scope)));
        reference.setIdentifier(identifier);
        return reference;
    }

    public static LambdaExpr lambda(String parameter, Expression body) {
        return lambda(List.of(parameter), body);
    }

    public static LambdaExpr lambda(List<String> parameters, Expression body) {
        var values = new NodeList<Parameter>();
        for (String parameter : parameters) values.add(new Parameter(new UnknownType(), parameter));
        return new LambdaExpr(values, copy(body)).setEnclosingParameters(parameters.size() != 1);
    }

    public static StringLiteralExpr string(String value) {
        return new StringLiteralExpr().setString(value);
    }

    public static IntegerLiteralExpr integer(int value) {
        return new IntegerLiteralExpr(Integer.toString(value));
    }

    public static LongLiteralExpr longValue(long value) {
        return new LongLiteralExpr(Long.toString(value) + "L");
    }

    public static BooleanLiteralExpr bool(boolean value) {
        return new BooleanLiteralExpr(value);
    }

    public static NullLiteralExpr nullValue() {
        return new NullLiteralExpr();
    }

    public static TypePatternExpr pattern(String type, String name) {
        var pattern = new TypePatternExpr();
        pattern.setType(type(type));
        pattern.setName(name);
        return pattern;
    }

    public static VariableDeclarationExpr local(Type type, String name, Expression initializer) {
        return new VariableDeclarationExpr(new VariableDeclarator(type.clone(), name, copy(initializer)));
    }

    public static VariableDeclarationExpr local(String type, String name, Expression initializer) {
        return local(type(type), name, initializer);
    }

    public static ExpressionStmt localStatement(String type, String name, Expression initializer) {
        return new ExpressionStmt(local(type, name, initializer));
    }

    public static ExpressionStmt expressionStatement(Expression expression) {
        return new ExpressionStmt(copy(expression));
    }

    public static ReturnStmt returnValue(Expression value) {
        return new ReturnStmt(copy(value));
    }

    public static IfStmt ifStatement(Expression condition, Statement thenStatement) {
        return new IfStmt(copy(condition), copy(thenStatement), null);
    }

    public static ThrowStmt throwValue(Expression value) {
        return new ThrowStmt(copy(value));
    }

    public static ExplicitConstructorInvocationStmt thisInvocation(Expression... arguments) {
        var values = new NodeList<Expression>();
        for (Expression argument : arguments) values.add(copy(argument));
        return new ExplicitConstructorInvocationStmt(true, null, values);
    }

    public static SwitchStmt switchStatement(Expression selector, List<SwitchEntry> entries) {
        var values = new NodeList<SwitchEntry>();
        for (SwitchEntry entry : entries) values.add(entry.clone());
        return new SwitchStmt(copy(selector), values);
    }

    public static SwitchEntry patternEntry(String type, String name, Statement... statements) {
        var entry = new SwitchEntry();
        entry.setType(SwitchEntry.Type.EXPRESSION);
        entry.setLabels(new NodeList<>(pattern(type, name)));
        for (Statement statement : statements) entry.addStatement(copy(statement));
        return entry;
    }

    public static BlockStmt block(Statement... statements) {
        return block(Arrays.asList(statements));
    }

    public static BlockStmt block(List<? extends Statement> statements) {
        var block = new BlockStmt();
        for (Statement statement : statements) block.addStatement(copy(statement));
        return block;
    }

    private static Expression copy(Expression node) {
        return node.clone();
    }

    private static Statement copy(Statement node) {
        return node.clone();
    }

    private static <T> T parsed(ParseResult<T> result) {
        if (!result.isSuccessful()) throw new ParseProblemException(result.getProblems());
        return result.getResult().orElseThrow();
    }

    public static String shortText(Node node) {
        String text = node.toString().replaceAll("\\s+", " ");
        return text.length() > 180 ? text.substring(0, 177) + "..." : text;
    }
}
