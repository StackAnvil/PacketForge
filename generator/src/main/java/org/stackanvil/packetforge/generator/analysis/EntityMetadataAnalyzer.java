package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers the explicit serializer registration sequence and terminated data-value lists. */
record EntityMetadataAnalyzer(Analyzer analyzer) {
    private static final AstPattern REGISTER = AstPattern.statement("registerSerializer($field);");
    private static final AstPattern FACTORY = AstPattern.expression("EntityDataSerializer.forValueType($$codec)");
    private static final AstPattern IDENTITY = AstPattern.statement("return () -> $codec;");
    private static final AstPattern READ_ENTRIES = AstPattern.statement("""
            {
                $List $entries = new ArrayList<>();
                int $index;
                while (($index = $buffer.readUnsignedByte()) != 255) {
                    $entries.add($$owner.read($buffer, $index));
                }
                return $entries;
            }
            """);
    private static final AstPattern WRITE_ENTRIES = AstPattern.statement("""
            {
                for ($Item $item : $entries) $item.write($buffer);
                $buffer.writeByte(255);
            }
            """);
    private static final AstPattern FIELD = AstPattern.expression("this.$field");

    Wire table() {
        var source = analyzer.index.source("net.minecraft.network.syncher.EntityDataSerializers");
        String name = "dispatch_" + Integer.toUnsignedString((source.name() + "#SERIALIZERS").hashCode());
        if (analyzer.dispatches.containsKey(name))
            return analyzer.dispatchReference(
                    name, analyzer.dispatches.get(name).key());
        var entries = new RegistrySchema.Cases();
        for (var member : source.declaration().getMembers()) {
            if (!(member instanceof InitializerDeclaration init) || !init.isStatic()) continue;
            for (var registration : REGISTER.requireEach(
                    init.getBody().getStatements(),
                    AstPattern.bindings(),
                    "Unknown entity serializer registration operation")) {
                String field = registration.name("field");
                var value = source.initializer(field);
                entries.add(field, () -> serializer(value, source));
            }
        }
        var cases = entries.complete(analyzer, "ENTITY_DATA_SERIALIZERS");
        Wire key = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "ENTITY_DATA_SERIALIZER_ID");
        return analyzer.dispatch(
                name, key, cases, source.name(), "registerSerializer", "ENTITY_DATA_SERIALIZERS", "", null);
    }

    private Wire serializer(Expression value, SourceIndex.Source source) {
        var factory = FACTORY.match(value);
        if (factory.isPresent()) {
            var method = analyzer.index.source("EntityDataSerializer", source).method("forValueType", 1);
            IDENTITY.requireMethod(method, "Value-type serializer factory changes its payload codec", "codec");
            return analyzer.codec(factory.get().expression("codec"), source);
        }
        var evaluator = analyzer.evaluator;
        return evaluator.codec(evaluator.accessor(new ExpressionEvaluator.Value(value, source), "codec"));
    }

    Wire read(MethodCallExpr call, SourceIndex.Source source) {
        var method = source.method(call.getNameAsString(), 1);
        var loop = READ_ENTRIES.requireMethod(method, "Not a metadata sentinel loop", "buffer");
        if (!analyzer.index
                        .resolve(loop.expression("owner").toString(), source)
                        .equals("net.minecraft.network.syncher.SynchedEntityData.DataValue")
                || method.getBody().orElseThrow().findAll(MethodCallExpr.class).size() != 3)
            throw new Unsupported("Metadata reader transforms its entries");
        Wire table = table();
        return new Wire(
                "java.util.List<org.stackanvil.packetforge.commons.MetadataEntry>",
                JavaAst.staticCall("MetadataCodecs", "entries", table.codec()),
                new WireShape.Container("metadata", List.of(table.kind())));
    }

    boolean writes(MethodCallExpr call, String output, String field, SourceIndex.Source source) {
        if (call.getArguments().size() != 2
                || !AstPattern.named(call.getArgument(1), output)
                || FIELD.match(call.getArgument(0), AstPattern.bindings().withName("field", field))
                        .isEmpty()) return false;
        var methods = source.declaration().getMethodsByName(call.getNameAsString());
        if (methods.size() != 1
                || methods.getFirst().getParameters().size() != 2
                || methods.getFirst().getBody().isEmpty()) return false;
        var method = methods.getFirst();
        return WRITE_ENTRIES
                .match(method.getBody().orElseThrow(), AstPattern.parameters(method, "entries", "buffer"))
                .isPresent();
    }
}
