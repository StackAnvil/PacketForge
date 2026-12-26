package org.stackanvil.packetforge.generator.schema;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class JavaReferencesTest {
    private static final String TYPE = "org.stackanvil.packetforge.protocol.type.fixture.Value";
    private final JavaReferences references = new JavaReferences(Set.of(TYPE, TYPE + "Longer"));

    @Test
    void resolvesGenericArrayTypesAndExactStaticOwners() {
        assertEquals(
                Set.of(model(TYPE), model(TYPE + "Longer")),
                references.type("java.util.Map<" + TYPE + "[], java.util.List<" + TYPE + "Longer>>"));
        assertEquals(
                Set.of(model(TYPE)),
                references.expression(StaticJavaParser.parseExpression(TYPE + ".CODEC.decode(input)")));
        assertEquals(Set.of(model(TYPE)), references.expression(StaticJavaParser.parseExpression(TYPE + ".FIRST")));
        assertEquals(
                Set.of(model(TYPE + "Longer")),
                references.expression(StaticJavaParser.parseExpression(TYPE + "Longer.CODEC")));
    }

    @Test
    void resolvesLambdasConstructorsClassLiteralsAndMethodReferences() {
        assertEquals(
                Set.of(model(TYPE)),
                references.expression(StaticJavaParser.parseExpression("() -> new " + TYPE + "()")));
        assertEquals(Set.of(model(TYPE)), references.expression(StaticJavaParser.parseExpression(TYPE + ".class")));
        assertEquals(Set.of(model(TYPE)), references.expression(StaticJavaParser.parseExpression(TYPE + "::new")));
        assertEquals(Set.of(model(TYPE)), references.expression(StaticJavaParser.parseExpression(TYPE + "::values")));
        assertEquals(
                Set.of(model(TYPE)), references.expression(StaticJavaParser.parseExpression(TYPE + ".CODEC::decode")));
    }

    @Test
    void resolvesDispatchFieldsAndPayloadAccessors() {
        var table = Set.<SchemaReference>of(new SchemaReference.Dispatch("items"));
        assertEquals(
                table,
                references.expression(StaticJavaParser.parseExpression(
                        "org.stackanvil.packetforge.protocol.GeneratedWireCodecs.items")));
        assertEquals(
                table, references.expression(StaticJavaParser.parseExpression("GeneratedWireCodecs.items_payloads()")));
        assertEquals(
                table, references.expression(StaticJavaParser.parseExpression("GeneratedWireCodecs::items_payloads")));
        assertEquals(
                table, references.expression(StaticJavaParser.parseExpression("GeneratedWireCodecs.items_types()")));
    }

    @Test
    void ignoresStringsCommentsAndUnrelatedOwners() {
        assertEquals(
                Set.of(),
                references.expression(
                        StaticJavaParser.parseExpression("\"" + TYPE + ".CODEC GeneratedWireCodecs.items\"")));
        assertEquals(
                Set.of(),
                references.statements(StaticJavaParser.parseBlock(
                        "{// " + TYPE + "\n System.out.println(\"GeneratedWireCodecs.items\");}")));
        assertEquals(Set.of(), references.expression(StaticJavaParser.parseExpression("some.Other.items_payloads()")));
    }

    @Test
    void discoversMethodSignaturesAndBodiesAndReportsMalformedFragments() {
        assertEquals(
                Set.of(model(TYPE)),
                references.member(StaticJavaParser.parseMethodDeclaration(
                        "private static " + TYPE + " helper() { return " + TYPE + ".FIRST; }")));
        assertThrows(SourceIndex.Unsupported.class, () -> references.type("broken<"));
        assertEquals(Set.of(model(TYPE + "Missing")), references.type(TYPE + "Missing"));
    }

    private static SchemaReference.Model model(String name) {
        return new SchemaReference.Model(name);
    }
}
