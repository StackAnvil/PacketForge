package org.stackanvil.packetforge.generator.schema;

import static org.stackanvil.packetforge.generator.source.JavaAst.*;

import com.github.javaparser.ast.ArrayCreationLevel;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.List;
import org.stackanvil.packetforge.generator.schema.Schema.DispatchCase;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Composes codec expressions without printing or reparsing nested codecs. */
public final class CodecAst {
    private static final String TABLES = "org.stackanvil.packetforge.protocol.GeneratedWireCodecs";

    private CodecAst() {}

    public static MethodCallExpr factory(String method, Expression... operands) {
        return staticCall("WireCodecs", method, operands);
    }

    public static ExpressionStmt readLocal(String type, String local, Expression codec) {
        return localStatement(type, local, call(codec, "decode", name("input")));
    }

    public static ExpressionStmt write(Expression codec, Expression value) {
        return expressionStatement(call(codec, "encode", name("output"), value));
    }

    public static Expression model(String type) {
        return field(qualified(type), "CODEC");
    }

    public static Expression lazy(Expression codec) {
        return expression("WireCodecs.lazy(() -> $0)", codec);
    }

    public static Expression table(String name) {
        return field(qualified(TABLES), name);
    }

    public static Expression tableMethod(String name, String suffix) {
        return staticCall(TABLES, name + suffix);
    }

    public static Expression unbounded() {
        return qualified("Integer.MAX_VALUE");
    }

    public static Expression number(String value) {
        if (value.equals("Integer.MAX_VALUE")) return unbounded();
        int n = Integer.parseInt(value);
        return n < 0 ? new UnaryExpr(new IntegerLiteralExpr(value.substring(1)), UnaryExpr.Operator.MINUS) : integer(n);
    }

    public static Expression container(String kind, Expression inner, String max) {
        return switch (kind) {
            case "list", "set" -> factory(kind, inner, number(max));
            case "optional", "nullable" -> factory(kind, inner);
            default -> throw new SourceIndex.Unsupported("Unknown container: " + kind);
        };
    }

    public static Expression values(String type) {
        return staticCall(type, "values");
    }

    public static Expression enumFallback(String policy) {
        return field(qualified("WireCodecs.EnumFallback"), policy.substring(policy.lastIndexOf('.') + 1));
    }

    public static Expression ids(List<String> values) {
        return array("int", values.stream().map(CodecAst::number).toList());
    }

    public static Expression array(String element, List<Expression> values) {
        var items = new NodeList<Expression>();
        values.forEach(value -> items.add(value.clone()));
        return new ArrayCreationExpr(
                type(element), new NodeList<>(new ArrayCreationLevel()), new ArrayInitializerExpr(items));
    }

    public static MethodCallExpr entries(String key, String value) {
        return expression("java.util.Map.<$0,$1>ofEntries()", type(key), type(value))
                .asMethodCallExpr();
    }

    public static Expression dispatch(Wire key, List<DispatchCase> cases, Wire fallback) {
        var entries = entries(key.javaType().boxed(), "PacketCodec<?>");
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

    public static Expression key(Wire key, DispatchCase branch) {
        if (key.type().equals("net.kyori.adventure.key.Key"))
            return staticCall("net.kyori.adventure.key.Key", "key", JavaAst.string(branch.key()));
        if (key.kind().is(WireShape.Kind.ENUM)) return field(qualified(key.type()), branch.key());
        if (branch.key().startsWith("left:") || branch.key().startsWith("right:")) {
            String[] parts = branch.key().split(":", 2);
            var either = expression(
                    "org.stackanvil.packetforge.commons.Either.<Integer,Integer>left($0)",
                    integer(Integer.parseInt(parts[1])));
            return either.asMethodCallExpr().setName(parts[0]);
        }
        return integer(Integer.parseInt(branch.key()));
    }
}
