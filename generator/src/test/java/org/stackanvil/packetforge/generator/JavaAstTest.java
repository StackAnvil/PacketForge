package org.stackanvil.packetforge.generator;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import org.junit.jupiter.api.Test;

class JavaAstTest {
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
    void diagnosticLiteralsRoundTripThroughJavaSource() {
        String message = "Unknown \"channel\"\nC:\\data\t";
        String source = JavaAst.string(message).toString();
        assertEquals(
                message,
                StaticJavaParser.parseExpression(source).asStringLiteralExpr().asString());
    }
}
