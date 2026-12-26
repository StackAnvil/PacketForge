package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.JavaAst.*;

import com.github.javaparser.ast.ArrayCreationLevel;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.List;
import org.stackanvil.packetforge.generator.Analyzer.DispatchCase;
import org.stackanvil.packetforge.generator.Analyzer.Wire;

/** Composes codec expressions without printing or reparsing nested codecs. */
final class CodecAst {
    private static final String TABLES = "org.stackanvil.packetforge.protocol.GeneratedWireCodecs";

    private CodecAst() {}

    static MethodCallExpr factory(String method, Expression... operands) {
        return staticCall("WireCodecs", method, operands);
    }

    static ExpressionStmt readLocal(String type, String local, Expression codec) {
        return localStatement(type, local, call(codec, "decode", name("input")));
    }

    static ExpressionStmt write(Expression codec, Expression value) {
        return expressionStatement(call(codec, "encode", name("output"), value));
    }

    static Expression model(String type) {
        return field(qualified(type), "CODEC");
    }

    static Expression lazy(Expression codec) {
        return factory("lazy", lambda(List.of(), codec));
    }

    static Expression table(String name) {
        return field(qualified(TABLES), name);
    }

    static Expression tableMethod(String name, String suffix) {
        return staticCall(TABLES, name + suffix);
    }

    static Expression unbounded() {
        return qualified("Integer.MAX_VALUE");
    }

    static Expression number(String value) {
        if (value.equals("Integer.MAX_VALUE")) return unbounded();
        int n = Integer.parseInt(value);
        return n < 0 ? new UnaryExpr(new IntegerLiteralExpr(value.substring(1)), UnaryExpr.Operator.MINUS) : integer(n);
    }

    static Expression container(String kind, Expression inner, String max) {
        return switch (kind) {
            case "list", "set" -> factory(kind, inner, number(max));
            case "optional", "nullable" -> factory(kind, inner);
            default -> throw new SourceIndex.Unsupported("Unknown container: " + kind);
        };
    }

    static Expression values(String type) {
        return staticCall(type, "values");
    }

    static Expression enumFallback(String policy) {
        return field(qualified("WireCodecs.EnumFallback"), policy.substring(policy.lastIndexOf('.') + 1));
    }

    static Expression ids(List<String> values) {
        return array("int", values.stream().map(CodecAst::number).toList());
    }

    static Expression array(String element, List<Expression> values) {
        var items = new NodeList<Expression>();
        values.forEach(value -> items.add(value.clone()));
        return new ArrayCreationExpr(
                type(element), new NodeList<>(new ArrayCreationLevel()), new ArrayInitializerExpr(items));
    }

    static Expression dispatch(Wire key, List<DispatchCase> cases, Wire fallback) {
        var entries = staticCallWithTypeArguments(
                "java.util.Map", "ofEntries", List.of(Analyzer.boxed(key.type()), "PacketCodec<?>"));
        for (var branch : cases)
            entries.addArgument(staticCall(
                    "java.util.Map",
                    "entry",
                    key(key, branch),
                    cast("PacketCodec<?>", branch.value().codec())));
        return fallback == null
                ? factory("dispatch", key.codec(), entries)
                : factory("dispatchWithFallback", key.codec(), entries, fallback.codec());
    }

    static Expression key(Wire key, DispatchCase branch) {
        if (key.type().equals("net.kyori.adventure.key.Key"))
            return staticCall("net.kyori.adventure.key.Key", "key", JavaAst.string(branch.key()));
        if (key.shape().startsWith("enum:")) return field(qualified(key.type()), branch.key());
        if (branch.key().startsWith("left:") || branch.key().startsWith("right:")) {
            String[] parts = branch.key().split(":", 2);
            return staticCallWithTypeArguments(
                    "org.stackanvil.packetforge.commons.Either",
                    parts[0],
                    List.of("Integer", "Integer"),
                    integer(Integer.parseInt(parts[1])));
        }
        return integer(Integer.parseInt(branch.key()));
    }
}
