package org.stackanvil.packetforge.generator.emit;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.stackanvil.packetforge.generator.source.JavaAst;

class ImportResolverTest {
    private static CompilationUnit resolve(String source) {
        return ImportResolver.resolve(StaticJavaParser.parse("package example; " + source));
    }

    private static List<String> imports(CompilationUnit unit) {
        return unit.getImports().stream().map(i -> i.getNameAsString()).toList();
    }

    @Test
    void shortensNestedGenericsStaticCallsMethodReferencesAndClassLiterals() {
        var unit = resolve("""
            import java.util.Set;
            class Sample {
                java.util.Map.Entry<java.lang.String, java.util.List<example.Local[]>> pair;
                example.Sample self;
                Object list = java.util.List.of();
                Object value = java.time.Month.MAY;
                Class<?> type = java.time.Month.class;
                java.util.function.Supplier<java.time.Month[]> months = java.time.Month::values;
                String literal = "java.time.Month.MAY";
            }
            """);
        assertEquals(
                List.of("java.time.Month", "java.util.List", "java.util.Map", "java.util.function.Supplier"),
                imports(unit));
        var fields = unit.getType(0).getFields();
        assertEquals(
                JavaAst.type("Map.Entry<String, List<Local[]>>"),
                fields.get(0).getVariable(0).getType());
        assertEquals("Sample", fields.get(1).getVariable(0).getTypeAsString());
        assertEquals(
                "List.of()",
                fields.get(2).getVariable(0).getInitializer().orElseThrow().toString());
        assertEquals(
                "Month.MAY",
                fields.get(3).getVariable(0).getInitializer().orElseThrow().toString());
        assertEquals(
                "Month.class",
                fields.get(4).getVariable(0).getInitializer().orElseThrow().toString());
        assertEquals(
                "Month::values",
                fields.get(5).getVariable(0).getInitializer().orElseThrow().toString());
        assertEquals(
                "java.time.Month.MAY",
                unit.findFirst(StringLiteralExpr.class).orElseThrow().asString());
        var first = unit.toString();
        assertEquals(first, ImportResolver.resolve(unit).toString());
    }

    @Test
    void leavesConflictingOwnersQualifiedAcrossTypeAndExpressionUses() {
        var unit = resolve("""
            class Sample {
                java.util.Date time;
                Object date = java.sql.Date.valueOf("2000-01-01");
                foreign.Sample other;
                class Quaternion {
                    org.stackanvil.packetforge.commons.Quaternion rotation;
                }
            }
            """);
        assertTrue(imports(unit).isEmpty());
        var text = unit.toString();
        for (String reference : List.of(
                "java.util.Date",
                "java.sql.Date.valueOf",
                "foreign.Sample",
                "org.stackanvil.packetforge.commons.Quaternion")) assertTrue(text.contains(reference), reference);
    }

    @Test
    void protectsTypeParametersVariableNamesAndExistingImports() {
        var unit = resolve("""
            import java.util.List;
            class Sample<Key> {
                List<Key> keys;
                java.awt.List view;
                net.kyori.adventure.key.Key key;
                void check(int Objects) {
                    java.util.Objects.requireNonNull(keys);
                }
            }
            """);
        assertEquals(List.of("java.util.List"), imports(unit));
        assertTrue(unit.toString().contains("java.util.Objects.requireNonNull"));
        assertTrue(unit.toString().contains("net.kyori.adventure.key.Key"));
        assertTrue(unit.toString().contains("java.awt.List"));
    }

    @Test
    void resolvesRuntimeSymbolsInAnonymousCodecBodies() {
        var unit = resolve("""
            import io.netty.buffer.ByteBuf;
            class Sample {
                PacketCodec<String> codec = new PacketCodec<String>() {
                    public String decode(ByteBuf input) {
                        return WireCodecs.string(32).decode(input);
                    }
                };
            }
            """);
        assertEquals(
                List.of(
                        "io.netty.buffer.ByteBuf",
                        "org.stackanvil.packetforge.commons.PacketCodec",
                        "org.stackanvil.packetforge.commons.WireCodecs"),
                imports(unit));
        assertFalse(unit.getImports().stream().anyMatch(i -> i.isAsterisk()));
    }
}
