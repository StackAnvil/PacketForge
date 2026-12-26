package org.stackanvil.packetforge.generator.source;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema;

class JavaAstTest {
    @Test
    void templateSlotsAreTypedAndIsolatedFromInsertedSyntax() {
        assertEquals(
                "call($field, x)",
                JavaAst.expression("call($field, $0)", JavaAst.name("x")).toString());
        var expression = JavaAst.expression("new $0($1, $1, \"$0\")", JavaAst.type("Box"), JavaAst.name("$0"))
                .asObjectCreationExpr();
        expression.getArgument(0).asNameExpr().setName("changed");
        assertEquals("new Box(changed, $0, \"$0\")", expression.toString());
        assertThrows(IllegalArgumentException.class, () -> JavaAst.expression("new $0()", JavaAst.name("x")));
        assertThrows(IllegalArgumentException.class, () -> JavaAst.member("int n=$0;", JavaAst.type("int")));
    }

    @Test
    void reusedExpressionsHaveIndependentOwners() {
        var codec = JavaAst.qualified("Item.CODEC");
        var read = JavaAst.call(codec, "decode", JavaAst.name("input"));
        var write = JavaAst.call(codec, "encode", JavaAst.name("output"), JavaAst.name("value"));
        read.getScope().orElseThrow().asFieldAccessExpr().setName("READER");
        assertTrue(codec.getParentNode().isEmpty());
        assertEquals(codec, write.getScope().orElseThrow());
        assertSame(write, write.getScope().orElseThrow().getParentNode().orElseThrow());
    }

    @Test
    void wireOwnsItsCodecAcrossConstructionAndRenaming() {
        var original = CodecAst.model("fixture.Item");
        var wire = new Schema.Wire("fixture.Item", original, "model:fixture.Item");
        original.asFieldAccessExpr().setName("CHANGED");
        var names = new JavaTypeNames(java.util.Map.of("fixture.Item", "fixture.Renamed"));
        assertEquals(CodecAst.model("fixture.Renamed"), names.expression(wire.codec()));
        assertEquals(CodecAst.model("fixture.Item"), wire.codec());
    }

    @Test
    void diagnosticLiteralsRoundTripThroughJavaSource() {
        String message = "Unknown \"channel\"\nC:\\data\t";
        String source = JavaAst.string(message).toString();
        assertEquals(
                message,
                StaticJavaParser.parseExpression(source).asStringLiteralExpr().asString());
    }
}
