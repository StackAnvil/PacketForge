package org.stackanvil.packetforge.generator.source;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import org.junit.jupiter.api.Test;

class AstPatternTest {
    @Test
    void sequenceChecksEveryStatementAndKeepsLocalCapturesIndependent() {
        var read = AstPattern.statement("$Type $local = $input.readInt();");
        var known = AstPattern.bindings().withName("input", "in");
        var body = StaticJavaParser.parseBlock("{ int a=in.readInt(); int b=in.readInt(); }");
        var captures = read.requireEach(body.getStatements(), known, "bad read");
        assertEquals("a", captures.getFirst().name("local"));
        assertEquals("b", captures.getLast().name("local"));
        body.addStatement("int c=other.readInt();");
        assertThrows(SourceIndex.Unsupported.class, () -> read.requireEach(body.getStatements(), known, "bad read"));
    }

    @Test
    void capturesTheReceiverButChecksEveryUseAndArgument() {
        var pattern = AstPattern.expression("pair($$codec.decode($in), $$codec.decode($in))");
        var match = pattern.match(
                        StaticJavaParser.parseExpression("pair(select(ctx).decode(b), select(ctx).decode(b))"))
                .orElseThrow();
        assertEquals(StaticJavaParser.parseExpression("select(ctx)"), match.expression("codec"));
        for (String changed : java.util.List.of("other.decode(b)", "select(ctx).decode(c)", "select(ctx).decode(b, b)"))
            assertTrue(pattern.match(StaticJavaParser.parseExpression("pair(select(ctx).decode(b), " + changed + ")"))
                    .isEmpty());
    }

    @Test
    void bindsLambdaParametersByPositionWithoutSkippingStatements() {
        var pattern = AstPattern.expression("$input.readInt()");
        for (String valid : java.util.List.of("b -> b.readInt()", "(Buffer buf) -> { return (buf.readInt()); }"))
            assertTrue(pattern.matchLambda(StaticJavaParser.parseExpression(valid), "input")
                    .isPresent());
        for (String invalid : java.util.List.of(
                "b -> other.readInt()", "(b, c) -> b.readInt()", "b -> { b.readInt(); return b.readInt(); }"))
            assertTrue(pattern.matchLambda(StaticJavaParser.parseExpression(invalid), "input")
                    .isEmpty());
    }

    @Test
    void bindsRenamedLocalsAndRequiresTheirUsesToStayConsistent() {
        var pattern = AstPattern.statement("{ byte $flags = $input.readByte(); return $flags; }");
        var bindings = pattern.match(StaticJavaParser.parseStatement("{ byte mask = bytes.readByte(); return mask; }"))
                .orElseThrow();
        assertEquals("mask", bindings.name("flags"));
        assertEquals("bytes", bindings.name("input"));
        assertTrue(pattern.match(StaticJavaParser.parseStatement("{ byte mask = bytes.readByte(); return other; }"))
                .isEmpty());
    }

    @Test
    void ignoresCommentsParenthesesFinalLocalsAndSingleStatementBraces() {
        var pattern =
                AstPattern.statement("{ int $value = $input.readVarInt(); if (($value & 8) != 0) return $value; }");
        assertTrue(pattern.match(StaticJavaParser.parseStatement("""
                {
                    final int number = (buffer.readVarInt());
                    // Same operations and binding, with a hexadecimal mask.
                    if (((number & 0x08)) != (0)) { return (number); }
                }
                """)).isPresent());
    }

    @Test
    void rejectsChangedOperationsArgumentOrderAndExtraIo() {
        var call = AstPattern.expression("$output.write($first, $second)");
        var known = AstPattern.bindings().withName("first", "left").withName("second", "right");
        assertTrue(call.match(StaticJavaParser.parseExpression("out.write(right, left)"), known)
                .isEmpty());
        assertTrue(call.match(StaticJavaParser.parseExpression("out.other(left, right)"), known)
                .isEmpty());
        var body = AstPattern.statement("{ byte $value = $input.readByte(); return $value; }");
        assertTrue(body.match(StaticJavaParser.parseStatement("{ byte v = in.readByte(); in.readByte(); return v; }"))
                .isEmpty());
        assertTrue(body.match(StaticJavaParser.parseStatement("{ byte v = in.readByte(); return transform(v); }"))
                .isEmpty());
    }

    @Test
    void capturesTypesAndDoesNotMutateExistingBindingsWhenAMatchFails() {
        var pattern = AstPattern.statement("{ $Value $value = new $Value(); return $input.read($value); }");
        var known = AstPattern.bindings().withName("input", "buffer");
        assertTrue(pattern.match(
                        StaticJavaParser.parseStatement("{ Thing v = new Other(); return buffer.read(v); }"), known)
                .isEmpty());
        var matched = pattern.match(
                        StaticJavaParser.parseStatement("{ Thing v = new Thing(); return buffer.read(v); }"), known)
                .orElseThrow();
        assertEquals("Thing", matched.type("Value").asString());
        assertThrows(IllegalArgumentException.class, () -> known.name("value"));
    }

    @Test
    void capturedDollarPrefixedTypeNamesAreDataRatherThanNewPatternVariables() {
        var pattern = AstPattern.statement("{ $Value $value = new $Value(); }");
        assertTrue(pattern.match(StaticJavaParser.parseStatement("{ $Thing value = new Other(); }"))
                .isEmpty());
        assertTrue(pattern.match(StaticJavaParser.parseStatement("{ $Thing value = new $Thing(); }"))
                .isPresent());
    }

    @Test
    void methodReferenceIdentifiersBindToTheirSourceNames() {
        var pattern = AstPattern.expression("$Owner::$method");
        var binding = pattern.match(StaticJavaParser.parseExpression("Handler::apply"))
                .orElseThrow();
        assertEquals("Handler", binding.type("Owner").asString());
        assertEquals("apply", binding.name("method"));
    }

    @Test
    void commentsOnRepeatedTypesDoNotChangeTheirBinding() {
        var pattern = AstPattern.statement("{ $Value $value = new $Value(); }");
        assertTrue(pattern.match(StaticJavaParser.parseStatement("{ Thing /* declared type */ value = new Thing(); }"))
                .isPresent());
    }

    @Test
    void invalidPatternsFailAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> AstPattern.expression("input.read(;"));
        assertThrows(IllegalArgumentException.class, () -> AstPattern.statement("{ return ; else }"));
    }

    @Test
    void suffixBindsOnlyTheTrailingSequence() {
        var pattern = AstPattern.statement("{ $buf.writeInt($$value); $buf.flush(); }");
        var block = StaticJavaParser.parseBlock("{ setup(); out.writeInt(7); out.flush(); }");
        var suffix = pattern.suffix(block, AstPattern.bindings()).orElseThrow();
        assertEquals(1, suffix.start());
        assertTrue(suffix.bindings()
                .expression("value", com.github.javaparser.ast.expr.IntegerLiteralExpr.class)
                .isPresent());
        assertTrue(suffix.bindings()
                .expression("value", com.github.javaparser.ast.expr.NameExpr.class)
                .isEmpty());
        block.addStatement("extra();");
        assertTrue(pattern.suffix(block, AstPattern.bindings()).isEmpty());
    }

    @Test
    void capturesTheEntireBranchAndChecksItsSibling() {
        var pattern = AstPattern.statement("if ($flag) $$body: {} else return;");
        var branch = StaticJavaParser.parseStatement("if (ready) { one(); two(); } else return;");
        var captured = pattern.match(branch).orElseThrow().block("body");
        assertEquals(StaticJavaParser.parseBlock("{one();two();}"), captured);
        captured.getStatements().clear();
        assertEquals(
                2, branch.asIfStmt().getThenStmt().asBlockStmt().getStatements().size());
        assertTrue(pattern.match(StaticJavaParser.parseStatement("if (ready) one(); else other();"))
                .isEmpty());
    }
}
