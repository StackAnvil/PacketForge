package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers the explicit serializer registration sequence and terminated data-value lists. */
final class EntityMetadataAnalyzer {
    private static final AstPattern READ_ENTRIES = AstPattern.statement("""
        while (($index = $buffer.readUnsignedByte()) != 255) {
            $entries.add($$owner.read($buffer, $index));
        }
        """);
    private static final AstPattern WRITE_ENTRY = AstPattern.statement("$item.write($buffer);");
    private static final AstPattern END_ENTRIES = AstPattern.statement("$buffer.writeByte(255);");
    private static final AstPattern FIELD = AstPattern.expression("this.$field");

    private final Analyzer analyzer;

    EntityMetadataAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    Wire table() {
        var source = analyzer.index.source("net.minecraft.network.syncher.EntityDataSerializers");
        String name = "dispatch_" + Integer.toUnsignedString((source.name() + "#SERIALIZERS").hashCode());
        if (analyzer.dispatches.containsKey(name)) return reference(analyzer.dispatches.get(name));
        List<DispatchCase> cases = new ArrayList<>();
        List<RegistryGap> gaps = new ArrayList<>();
        var resolver = new StaticCodecResolver(analyzer);
        for (var member : source.declaration().getMembers())
            if (member instanceof InitializerDeclaration initializer && initializer.isStatic()) {
                for (var statement : initializer.getBody().getStatements()) {
                    if (!(statement instanceof ExpressionStmt expression)
                            || !(expression.getExpression() instanceof MethodCallExpr call)
                            || call.getScope().isPresent()
                            || !call.getNameAsString().equals("registerSerializer")
                            || call.getArguments().size() != 1
                            || !(call.getArgument(0) instanceof NameExpr field))
                        throw new Unsupported("Unknown entity serializer registration operation");
                    String fieldName = field.getNameAsString();
                    int id = cases.size() + gaps.size();
                    var value = source.declaration()
                            .getFieldByName(fieldName)
                            .flatMap(f -> f.getVariable(0).getInitializer())
                            .orElseThrow(() -> new Unsupported("Missing entity serializer declaration: " + fieldName));
                    try {
                        Wire codec;
                        if (value instanceof MethodCallExpr factory
                                && factory.getScope()
                                        .map(Object::toString)
                                        .orElse("")
                                        .equals("EntityDataSerializer")
                                && factory.getNameAsString().equals("forValueType")
                                && factory.getArguments().size() == 1) {
                            var type = analyzer.index.source(analyzer.index.resolve("EntityDataSerializer", source));
                            var methods = type.declaration().getMethodsByName("forValueType");
                            if (methods.size() != 1
                                    || methods.getFirst().getParameters().size() != 1
                                    || methods.getFirst().getBody().isEmpty())
                                throw new Unsupported("Unknown value-type serializer factory");
                            var body = methods.getFirst().getBody().get();
                            if (body.getStatements().size() != 1
                                    || !(body.getStatement(0) instanceof ReturnStmt returned)
                                    || !(returned.getExpression().orElse(null) instanceof LambdaExpr lambda)
                                    || !lambda.getParameters().isEmpty()
                                    || !(lambda.getBody() instanceof ExpressionStmt payload)
                                    || !payload.getExpression()
                                            .toString()
                                            .equals(methods.getFirst()
                                                    .getParameter(0)
                                                    .getNameAsString()))
                                throw new Unsupported("Value-type serializer factory changes its payload codec");
                            codec = analyzer.codec(factory.getArgument(0), source);
                        } else
                            codec = resolver.codec(
                                    resolver.accessor(new StaticCodecResolver.Value(value, source), "codec"));
                        cases.add(new DispatchCase(Integer.toString(id), codec, fieldName));
                    } catch (Unsupported missing) {
                        gaps.add(new RegistryGap(id, fieldName, missing.getMessage()));
                    }
                }
            }
        if (cases.isEmpty() && gaps.isEmpty()) throw new Unsupported("No entity serializers were registered");
        if (!gaps.isEmpty()) {
            analyzer.registryGaps.put("ENTITY_DATA_SERIALIZERS", List.copyOf(gaps));
            throw new Unsupported("Entity serializer table has "
                    + gaps.size()
                    + " unresolved payloads; first: "
                    + gaps.getFirst().reason());
        }
        analyzer.registryGaps.remove("ENTITY_DATA_SERIALIZERS");
        Wire key = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "ENTITY_DATA_SERIALIZER_ID");
        Wire implementation = new Wire(
                "org.stackanvil.packetforge.commons.Variant<Integer>",
                CodecAst.dispatch(key, cases, null),
                new WireShape.Reference(WireShape.Kind.DISPATCH, name));
        Dispatch definition = new Dispatch(
                name,
                key,
                List.copyOf(cases),
                source.name(),
                "registerSerializer",
                implementation,
                "ENTITY_DATA_SERIALIZERS",
                "");
        analyzer.dispatches.put(name, definition);
        return reference(definition);
    }

    private Wire reference(Dispatch definition) {
        return new Wire(
                definition.implementation().type(),
                CodecAst.table(definition.name()),
                new WireShape.Reference(WireShape.Kind.DISPATCH, definition.name()));
    }

    Wire read(MethodCallExpr call, String input, SourceIndex.Source source) {
        var methods = source.declaration().getMethodsByName(call.getNameAsString());
        if (methods.size() != 1
                || methods.getFirst().getParameters().size() != 1
                || methods.getFirst().getBody().isEmpty()) throw new Unsupported("Not a terminated metadata reader");
        var method = methods.getFirst();
        String buffer = method.getParameter(0).getNameAsString();
        var body = method.getBody().get();
        if (body.getStatements().size() != 4
                || !(body.getStatement(0) instanceof ExpressionStmt declaration)
                || !(declaration.getExpression() instanceof VariableDeclarationExpr variables)
                || variables.getVariables().size() != 1
                || !(variables.getVariable(0).getInitializer().orElse(null) instanceof ObjectCreationExpr created)
                || !created.getType().getNameAsString().equals("ArrayList")
                || !created.getArguments().isEmpty()
                || !(body.getStatement(1) instanceof ExpressionStmt indexDeclaration)
                || !(indexDeclaration.getExpression() instanceof VariableDeclarationExpr indexVariables)
                || indexVariables.getVariables().size() != 1
                || indexVariables.getVariable(0).getInitializer().isPresent()
                || !(body.getStatement(2) instanceof WhileStmt)
                || !(body.getStatement(3) instanceof ReturnStmt returned)
                || !returned.getExpression()
                        .map(Object::toString)
                        .orElse("")
                        .equals(variables.getVariable(0).getNameAsString()))
            throw new Unsupported("Metadata reader has extra control flow or transforms");
        var names = AstPattern.bindings()
                .withName("buffer", buffer)
                .withName("index", indexVariables.getVariable(0).getNameAsString())
                .withName("entries", variables.getVariable(0).getNameAsString());
        var loop = READ_ENTRIES.require(body.getStatement(2), names, "Not a metadata sentinel loop");
        if (!analyzer.index
                        .resolve(loop.expression("owner").toString(), source)
                        .equals("net.minecraft.network.syncher.SynchedEntityData.DataValue")
                || body.findAll(MethodCallExpr.class).size() != 3)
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
        String values = method.getParameter(0).getNameAsString(),
                buffer = method.getParameter(1).getNameAsString();
        var body = method.getBody().get();
        if (body.getStatements().size() != 2
                || !(body.getStatement(0) instanceof ForEachStmt loop)
                || !AstPattern.named(loop.getIterable(), values)
                || END_ENTRIES
                        .match(body.getStatement(1), AstPattern.bindings().withName("buffer", buffer))
                        .isEmpty()) return false;
        String item = loop.getVariable().getVariable(0).getNameAsString();
        return WRITE_ENTRY
                .match(
                        loop.getBody(),
                        AstPattern.bindings().withName("item", item).withName("buffer", buffer))
                .isPresent();
    }
}
