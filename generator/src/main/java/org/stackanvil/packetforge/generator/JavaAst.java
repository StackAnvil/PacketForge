package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnknownType;
import java.util.Arrays;
import java.util.List;

/** Builds Java syntax trees. Clone operands so each use has its own parent and can be renamed independently. */
final class JavaAst {
    private static final JavaParser PARSER =
            new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));

    private JavaAst() {}

    static Type type(String source) {
        return parsed(PARSER.parseType(source));
    }

    static ClassOrInterfaceType classType(String source) {
        try {
            return type(source).asClassOrInterfaceType();
        } catch (IllegalStateException notClass) {
            throw new Unsupported("Expected a class or interface type: " + source);
        }
    }

    /** Parses an existing codec or discriminator fragment that is still stored as IR text. */
    static Expression expression(String source) {
        return parsed(PARSER.parseExpression(source));
    }

    static NameExpr name(String name) {
        return new NameExpr(name);
    }

    static Expression qualified(String dotted) {
        String[] parts = dotted.split("\\.");
        Expression result = name(parts[0]);
        for (int i = 1; i < parts.length; i++) result = field(result, parts[i]);
        return result;
    }

    static FieldAccessExpr field(Expression scope, String name) {
        return new FieldAccessExpr(copy(scope), name);
    }

    static MethodCallExpr call(Expression scope, String method, Expression... arguments) {
        var call = new MethodCallExpr(copy(scope), method);
        for (Expression argument : arguments) call.addArgument(copy(argument));
        return call;
    }

    static MethodCallExpr staticCall(String owner, String method, Expression... arguments) {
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

    static MethodCallExpr staticCallWithTypeArguments(
            String owner, String method, List<String> typeArguments, Expression... arguments) {
        return callWithTypeArguments(qualified(owner), method, typeArguments, arguments);
    }

    static ObjectCreationExpr object(String type, Expression... arguments) {
        return object(classType(type), arguments);
    }

    static ObjectCreationExpr object(ClassOrInterfaceType type, Expression... arguments) {
        var argumentsList = new NodeList<Expression>();
        for (Expression argument : arguments) argumentsList.add(copy(argument));
        return new ObjectCreationExpr(null, type.clone(), argumentsList);
    }

    static ClassExpr classLiteral(String type) {
        return new ClassExpr(type(type));
    }

    static CastExpr cast(String type, Expression value) {
        return new CastExpr(type(type), copy(value));
    }

    static CastExpr castEnclosed(String type, Expression value) {
        return cast(type, enclosed(value));
    }

    static EnclosedExpr enclosed(Expression value) {
        return new EnclosedExpr(copy(value));
    }

    static BinaryExpr binary(BinaryExpr.Operator operator, Expression left, Expression right) {
        return new BinaryExpr(copy(left), copy(right), operator);
    }

    static ArrayAccessExpr arrayAccess(Expression array, Expression index) {
        return new ArrayAccessExpr(copy(array), copy(index));
    }

    static MethodReferenceExpr methodReference(String scope, String identifier) {
        var reference = new MethodReferenceExpr();
        reference.setScope(new TypeExpr(type(scope)));
        reference.setIdentifier(identifier);
        return reference;
    }

    static LambdaExpr lambda(String parameter, Expression body) {
        return lambda(List.of(parameter), body);
    }

    static LambdaExpr lambda(List<String> parameters, Expression body) {
        var values = new NodeList<Parameter>();
        for (String parameter : parameters) values.add(new Parameter(new UnknownType(), parameter));
        return new LambdaExpr(values, copy(body)).setEnclosingParameters(parameters.size() != 1);
    }

    static StringLiteralExpr string(String value) {
        return new StringLiteralExpr().setString(value);
    }

    static IntegerLiteralExpr integer(int value) {
        return new IntegerLiteralExpr(Integer.toString(value));
    }

    static LongLiteralExpr longValue(long value) {
        return new LongLiteralExpr(Long.toString(value) + "L");
    }

    static BooleanLiteralExpr bool(boolean value) {
        return new BooleanLiteralExpr(value);
    }

    static NullLiteralExpr nullValue() {
        return new NullLiteralExpr();
    }

    static ThisExpr thisValue() {
        return new ThisExpr();
    }

    static TypePatternExpr pattern(String type, String name) {
        var pattern = new TypePatternExpr();
        pattern.setType(type(type));
        pattern.setName(name);
        return pattern;
    }

    static VariableDeclarationExpr local(Type type, String name, Expression initializer) {
        return new VariableDeclarationExpr(new VariableDeclarator(type.clone(), name, copy(initializer)));
    }

    static VariableDeclarationExpr local(String type, String name, Expression initializer) {
        return local(type(type), name, initializer);
    }

    static ExpressionStmt localStatement(String type, String name, Expression initializer) {
        return new ExpressionStmt(local(type, name, initializer));
    }

    static ExpressionStmt expressionStatement(Expression expression) {
        return new ExpressionStmt(copy(expression));
    }

    static ReturnStmt returnValue(Expression value) {
        return new ReturnStmt(copy(value));
    }

    static IfStmt ifStatement(Expression condition, Statement thenStatement) {
        return new IfStmt(copy(condition), copy(thenStatement), null);
    }

    static ThrowStmt throwValue(Expression value) {
        return new ThrowStmt(copy(value));
    }

    static ExplicitConstructorInvocationStmt thisInvocation(Expression... arguments) {
        var values = new NodeList<Expression>();
        for (Expression argument : arguments) values.add(copy(argument));
        return new ExplicitConstructorInvocationStmt(true, null, values);
    }

    static SwitchStmt switchStatement(Expression selector, List<SwitchEntry> entries) {
        var values = new NodeList<SwitchEntry>();
        for (SwitchEntry entry : entries) values.add(entry.clone());
        return new SwitchStmt(copy(selector), values);
    }

    static SwitchEntry patternEntry(String type, String name, Statement... statements) {
        var entry = new SwitchEntry();
        entry.setType(SwitchEntry.Type.EXPRESSION);
        entry.setLabels(new NodeList<>(pattern(type, name)));
        for (Statement statement : statements) entry.addStatement(copy(statement));
        return entry;
    }

    static BlockStmt block(Statement... statements) {
        return block(Arrays.asList(statements));
    }

    static BlockStmt block(List<? extends Statement> statements) {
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
}
