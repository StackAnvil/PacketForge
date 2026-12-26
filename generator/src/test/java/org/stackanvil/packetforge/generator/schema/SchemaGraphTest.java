package org.stackanvil.packetforge.generator.schema;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.schema.Schema.ContextRule;
import org.stackanvil.packetforge.generator.schema.Schema.Dispatch;
import org.stackanvil.packetforge.generator.schema.Schema.DispatchCase;
import org.stackanvil.packetforge.generator.schema.Schema.Field;
import org.stackanvil.packetforge.generator.schema.Schema.Model;
import org.stackanvil.packetforge.generator.schema.Schema.Program;
import org.stackanvil.packetforge.generator.schema.Schema.Registration;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

class SchemaGraphTest {
    private static final String TYPES = "org.stackanvil.packetforge.protocol.type.fixture.";
    private static final Wire INT = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "VAR_INT");

    @Test
    void incompleteClosuresCannotMakeAnotherRootAppearValid() {
        var a = model("A", field("b", wire("B")));
        var b = model("B", field("a", wire("A")), field("broken", tableWire("missing")));
        var graph = new SchemaGraph(Map.of("A", a, "B", b), List.of());
        for (var name : List.of("A", "B", "A"))
            assertEquals("Unresolved recursive codec table: missing", graph.missing(registration(name, null)));
    }

    @Test
    void nestedModelReferencesKeepTheirSourceIdentityWithoutJavaSymbols() {
        var value = new Wire("java.util.List<Object>", null, "list<model:Child>");
        var root = model("Root", field("entries", value));
        var request = registration("Root", null);
        assertEquals(
                "Unresolved source model: Child", new SchemaGraph(Map.of("Root", root), List.of()).missing(request));
        var child = model("Child");
        var graph = new SchemaGraph(Map.of("Root", root, "Child", child), List.of());
        assertEquals(List.of(child, root), graph.select(List.of(request)).models());
    }

    @Test
    void nestedDispatchLinksDoNotDependOnAnEmittedCodecExpression() {
        var value = new Wire("java.util.List<Object>", null, "list<dispatch:actions>");
        var root = model("Root", field("entries", value));
        var request = registration("Root", null);
        var models = Map.of("Root", root);
        assertEquals("Unresolved recursive codec table: actions", new SchemaGraph(models, List.of()).missing(request));
        var actions = table("actions", INT, null);
        assertEquals(
                List.of(actions),
                new SchemaGraph(models, List.of(actions))
                        .select(List.of(request))
                        .dispatches());
    }

    @Test
    void componentReferencesRequireTheCompleteRegistryAndItsPayloadDependencies() {
        var reference =
                new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "REGISTRY:Registries.DATA_COMPONENT_TYPE");
        var root = model("Root", field("component", reference));
        var missing = new SchemaGraph(Map.of("Root", root), List.of());
        assertEquals("Unresolved data-component registry types", missing.missing(registration("Root", null)));
        var leaf = model("Leaf");
        var components = new Dispatch(
                "component",
                INT,
                List.of(new DispatchCase("0", wire("Leaf"), "test:leaf")),
                "fixture.Components",
                "fixture",
                new Wire(
                        "org.stackanvil.packetforge.commons.Variant<Integer>",
                        JavaAst.qualified("WireCodecs.UNIT"),
                        "dispatch:component"),
                "DATA_COMPONENT_TYPE",
                "STREAM_CODEC",
                null);
        var graph = new SchemaGraph(Map.of("Root", root, "Leaf", leaf), List.of(components));
        var selection = graph.select(List.of(registration("Root", null)));
        assertEquals(List.of(leaf, root), selection.models());
        assertEquals(List.of(components), selection.dispatches());
    }

    @Test
    void followsRecursiveModelsTablesAndFallbacksInStableOrder() {
        Model root = model("Root", field("nested", wire("Nested")), field("union", tableWire("outer")));
        Model nested = model("Nested", field("parent", wire("Root")));
        Model fallback = model("Fallback");
        Model leaf = model("Leaf");
        Dispatch inner = table("inner", wire("Leaf"), null);
        Dispatch outer = table("outer", tableWire("inner"), wire("Fallback"));
        var graph = new SchemaGraph(
                Map.of("Root", root, "Nested", nested, "Leaf", leaf, "Fallback", fallback), List.of(outer, inner));

        assertEquals("", graph.missing(registration("Root", null)));
        var selection = graph.select(List.of(registration("Root", null)));
        assertEquals(List.of(fallback, leaf, nested, root), selection.models());
        assertEquals(List.of(outer, inner), selection.dispatches());
    }

    @Test
    void retainsWriteTypesProgramHelpersAndConstructorGuards() {
        var program = new Program(
                StaticJavaParser.parseBlock("{return new " + TYPES + "Decode();}"),
                StaticJavaParser.parseBlock("{" + TYPES + "Encode.CODEC.encode(output, value);}"),
                List.of("diagnostic-only: " + TYPES + "Unused"),
                List.of(StaticJavaParser.parseMethodDeclaration(
                        "private static " + TYPES + "Helper helper() { return null; }")));
        Model root = new Model(
                "Root",
                TYPES + "Root",
                List.of(new Field("value", "ignored", INT, wire("Write"))),
                List.of(),
                true,
                List.of(StaticJavaParser.parseStatement("if (value == null) throw new " + TYPES + "Guard();")),
                program,
                "",
                "STREAM_CODEC",
                "");
        var graph = new SchemaGraph(
                Map.of(
                        "Root",
                        root,
                        "Decode",
                        model("Decode"),
                        "Encode",
                        model("Encode"),
                        "Helper",
                        model("Helper"),
                        "Write",
                        model("Write"),
                        "Guard",
                        model("Guard")),
                List.of());

        assertEquals(
                List.of("Decode", "Encode", "Guard", "Helper", "Root", "Write"),
                graph.select(List.of(registration("Root", null))).models().stream()
                        .map(Model::originalName)
                        .toList());
    }

    @Test
    void retainsBothContextBranchesAndSkipsUnsupportedRegistrations() {
        Model root = model("Root");
        Model allowed = model("Allowed");
        Model fallback = model("Fallback");
        var graph = new SchemaGraph(Map.of("Root", root, "Allowed", allowed, "Fallback", fallback), List.of());
        var rule = new ContextRule("enabled", "Allowed", "Fallback", "rejected");
        assertEquals(
                List.of(allowed, fallback, root),
                graph.select(List.of(registration("Root", rule))).models());
        var unsupported = new Registration(
                "GAME",
                "CLIENTBOUND",
                1,
                "missing",
                "Missing",
                "",
                "",
                1,
                false,
                "unsupported",
                TYPES + "Missing",
                null);
        assertEquals(List.of(), graph.select(List.of(unsupported)).models());
        assertEquals(
                "Unresolved context codec model: Missing",
                graph.missing(registration("Root", new ContextRule("enabled", "Missing", "", ""))));
    }

    @Test
    void prunesDeadSchemasAndIgnoresDiagnosticText() {
        String diagnostic = TYPES + "Missing GeneratedWireCodecs.absent";
        Wire text = new Wire(
                "String",
                StaticJavaParser.parseExpression("WireCodecs.unit(\"" + diagnostic + "\")"),
                diagnostic,
                diagnostic);
        Model root = model("Root", field("text", text));
        Model dead = model("Dead", field("broken", new Wire("?", JavaAst.qualified("WireCodecs.INT"), "")));
        var graph = new SchemaGraph(Map.of("Root", root, "Dead", dead), List.of(table("dead", wire("Missing"), null)));
        assertEquals("", graph.missing(registration("Root", null)));
        var selection = graph.select(List.of(registration("Root", null)));
        assertEquals(List.of(root), selection.models());
        assertEquals(List.of(), selection.dispatches());
    }

    @Test
    void rejectsReachableMissingTablesModelsAndConflictingDefinitions() {
        Model root = model("Root", field("missing", tableWire("absent")));
        assertEquals(
                "Unresolved recursive codec table: absent",
                new SchemaGraph(Map.of("Root", root), List.of()).missing(registration("Root", null)));
        root = model("Root", field("missing", wire("Missing")));
        var graph = new SchemaGraph(Map.of("Root", root), List.of());
        assertEquals("Unresolved source model: Missing", graph.missing(registration("Root", null)));
        assertThrows(SourceIndex.Unsupported.class, () -> graph.select(List.of(registration("Root", null))));
        Model conflict = new Model("Other", TYPES + "Root", List.of(), List.of(), true);
        assertEquals(
                "Conflicting generated models: " + TYPES + "Root",
                new SchemaGraph(Map.of("Root", root, "Other", conflict), List.of())
                        .missing(registration("Root", null)));
    }

    private static Model model(String name, Field... fields) {
        return new Model(name, TYPES + name, List.of(fields), List.of(), name.equals("Root"));
    }

    private static Field field(String name, Wire wire) {
        return new Field(name, "ignored", wire, wire);
    }

    private static Wire wire(String name) {
        return new Wire(TYPES + name, StaticJavaParser.parseExpression(TYPES + name + ".CODEC"), "model:" + name);
    }

    private static Wire tableWire(String name) {
        return new Wire(
                "Object",
                StaticJavaParser.parseExpression("org.stackanvil.packetforge.protocol.GeneratedWireCodecs." + name),
                "dispatch:" + name);
    }

    private static Dispatch table(String name, Wire value, Wire fallback) {
        return new Dispatch(
                name, INT, List.of(new DispatchCase("0", value)), "", "", INT, "", "STREAM_CODEC", fallback);
    }

    private static Registration registration(String name, ContextRule rule) {
        return new Registration("GAME", "CLIENTBOUND", 0, name, name, "", "", 1, true, "", TYPES + name, rule);
    }
}
