package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.Wires;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Separates a shared header from enum-selected subclass constructor payloads. */
record PolymorphicConstructorAnalyzer(Analyzer analyzer) {

    private static final AstPattern KEY = AstPattern.statement("$output.writeEnum(this.$type);");
    private static final AstPattern CONTENTS = AstPattern.statement("this.$contents($raw);");

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        if (!(codec instanceof MethodCallExpr call) || !call.getNameAsString().equals("ofMember"))
            throw new Unsupported("Not a polymorphic constructor codec");
        var pair = CodecMethods.member(call, source, analyzer.index);
        if (pair.constructor()) throw new Unsupported("Expected a static polymorphic reader");
        var layout = EnumDispatch.inspect(analyzer, pair, source, true);
        var key = KEY.require(layout.writeTag(), layout.names(), "Polymorphic writer has a different discriminator");
        String contents = CONTENTS.require(layout.write(), key, "Unknown polymorphic contents writer")
                .name("contents");
        var abstractWriter = method(source, contents);
        if (!abstractWriter.isAbstract() || abstractWriter.getBody().isPresent())
            throw new Unsupported("Polymorphic contents writer has additional behavior");
        var header = layout.header().stream().map(Field::name).toList();
        var constructor = verifyFactory(layout, source, header);
        EnumDispatch.captures(layout.type().declaration(), constructor);
        verifyBaseConstructor(source, header, key.name("type"));
        return layout.layout(
                "contents",
                source.name(),
                "constructors",
                "enum-constructor:" + constructor + ":" + contents,
                constant -> payloadCase(layout, contents, source, constant));
    }

    private String verifyFactory(EnumDispatch layout, SourceIndex.Source source, List<String> header) {
        if (!(layout.read() instanceof ReturnStmt returned))
            throw new Unsupported("Missing polymorphic constructor result");
        Expression result = returned.getExpression().orElseThrow(() -> new Unsupported("Empty polymorphic result"));
        if (result instanceof CastExpr cast
                && analyzer.index.resolve(cast.getTypeAsString(), source).equals(source.name()))
            result = cast.getExpression();
        if (!(result instanceof MethodCallExpr factory)
                || !factory.getNameAsString().equals("apply")
                || !(factory.getScope().orElse(null) instanceof FieldAccessExpr constructorField)
                || !AstPattern.named(constructorField.getScope(), layout.names().name("tag")))
            throw new Unsupported("Unknown polymorphic enum constructor invocation");
        var arguments = new ArrayList<>(header);
        arguments.add(layout.names().name("input"));
        if (!factory.getArguments().stream().map(Object::toString).toList().equals(arguments))
            throw new Unsupported("Polymorphic factory transforms its header arguments");
        return constructorField.getNameAsString();
    }

    private void verifyBaseConstructor(SourceIndex.Source source, List<String> header, String typeField) {
        var constructors = source.declaration().getConstructors().stream()
                .filter(c -> c.getParameters().size() == header.size() + 1)
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Ambiguous polymorphic base constructor");
        List<String> fields = new ArrayList<>(header);
        fields.add(typeField);
        EnumDispatch.captures(constructors.getFirst(), fields);
    }

    private DispatchCase payloadCase(
            EnumDispatch layout, String contents, SourceIndex.Source source, EnumConstantDeclaration constant) {
        int count = layout.header().size();
        if (constant.getArguments().size() != 1
                || !(constant.getArgument(0) instanceof MethodReferenceExpr reference)
                || !reference.getIdentifier().equals("new"))
            throw new Unsupported("Unknown polymorphic enum constructor");
        var enumSource = layout.type().source();
        String owner = analyzer.index.resolve(reference.getScope().toString(), enumSource);
        var subtype = analyzer.index.source(owner);
        if (!(subtype.declaration() instanceof ClassOrInterfaceDeclaration subclass)
                || subclass.getExtendedTypes().size() != 1
                || !analyzer.index
                        .resolve(subclass.getExtendedTypes().get(0).getNameWithScope(), subtype)
                        .equals(source.name()))
            throw new Unsupported("Enum constructor does not extend its base value");
        var candidates = subclass.getConstructors().stream()
                .filter(c -> c.getParameters().size() == count + 1
                        && c.getParameter(count).getTypeAsString().endsWith("ByteBuf"))
                .toList();
        if (candidates.size() != 1) throw new Unsupported("Ambiguous polymorphic buffer constructor");
        var constructor = candidates.getFirst();
        var body = verifySuperConstructor(constructor, layout, constant, subtype);
        var payloadWriter = method(subtype, contents);
        if (payloadWriter.getBody().isEmpty()) throw new Unsupported("Subclass has no contents writer");
        Wire payload;
        if (body.isEmpty() && payloadWriter.getBody().get().isEmpty()) payload = Wires.UNIT;
        else {
            String modelKey = owner + "#contents", generated = MinecraftNames.generated(subtype) + "_Contents";
            var lowered = new ProgramLowerer(analyzer, subtype, generated)
                    .lowerBodies(
                            body,
                            payloadWriter.getBody().get(),
                            constructor.getParameter(count).getNameAsString(),
                            payloadWriter.getParameter(0).getNameAsString(),
                            true);
            payload = analyzer.projection(modelKey, generated, lowered, reference.toString(), "");
        }
        return new DispatchCase(constant.getNameAsString(), payload, owner);
    }

    private BlockStmt verifySuperConstructor(
            ConstructorDeclaration constructor,
            EnumDispatch layout,
            EnumConstantDeclaration constant,
            SourceIndex.Source subtype) {
        int count = layout.header().size();
        var body = constructor.getBody().clone();
        if (body.isEmpty()
                || !(body.getStatement(0) instanceof ExplicitConstructorInvocationStmt parent)
                || parent.isThis()
                || parent.getArguments().size() != count + 1)
            throw new Unsupported("Missing polymorphic superclass initialization");
        for (int i = 0; i < count; i++)
            if (!parent.getArgument(i)
                    .toString()
                    .equals(constructor.getParameter(i).getNameAsString()))
                throw new Unsupported("Subclass transforms its shared header");
        if (!(parent.getArgument(count) instanceof FieldAccessExpr tag)
                || !tag.getNameAsString().equals(constant.getNameAsString())
                || !analyzer.index
                        .resolve(tag.getScope().toString(), subtype)
                        .equals(layout.type().name()))
            throw new Unsupported("Subclass discriminator differs from its constructor table entry");
        body.getStatements().remove(0);
        for (int i = 0; i < count; i++) {
            String parameter = constructor.getParameter(i).getNameAsString();
            if (body.findAll(NameExpr.class).stream()
                    .anyMatch(n -> n.getNameAsString().equals(parameter)))
                throw new Unsupported("Subclass payload depends on shared header values");
        }
        return body;
    }

    private MethodDeclaration method(SourceIndex.Source source, String name) {
        if (CodecMethods.bufferMethod(source, name, 1) instanceof MethodDeclaration method) return method;
        throw new Unsupported("Expected a polymorphic method");
    }
}
