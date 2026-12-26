package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Separates a shared header from enum-selected subclass constructor payloads. */
final class PolymorphicConstructorAnalyzer {
    private final Analyzer analyzer;

    PolymorphicConstructorAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    private record Entry(
            List<Statement> decoded, List<Statement> encoded, String input, String output, String rawOutput) {}

    private record Structure(
            EnumDiscriminator enumerator,
            String typeField,
            String constructorField,
            String contents,
            MethodCallExpr factory) {}

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        var entry = entry(codec, source);
        int discriminator = entry.decoded().size() - 2;
        var structure = structure(entry, discriminator, source);
        String enumName = structure.enumerator().name();
        var enumSource = structure.enumerator().source();
        var enumeration = structure.enumerator().declaration();
        var header = CodecHeader.verify(
                analyzer,
                entry.decoded().subList(1, discriminator),
                entry.encoded().subList(1, discriminator),
                entry.input(),
                entry.output(),
                source);
        var headerNames = header.stream().map(Field::name).toList();
        verifyFactoryArguments(structure.factory(), headerNames, entry.input());
        EnumDispatch.captures(enumeration, structure.constructorField());
        var baseFields = verifyBaseConstructor(source, headerNames, structure.typeField());
        var cases = payloadCases(entry, structure, header, baseFields, source);
        String name = "dispatch_" + Integer.toUnsignedString((enumName + "#constructors").hashCode());
        Wire wire = EnumDispatch.register(
                analyzer,
                name,
                structure.enumerator().wire(),
                cases,
                enumName,
                "enum-constructor:" + structure.constructorField() + ":" + structure.contents());
        var fields = new ArrayList<>(header);
        fields.add(new Field("contents", source.name(), wire, wire));
        return List.copyOf(fields);
    }

    private Entry entry(Expression codec, SourceIndex.Source source) {
        if (!(codec instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("ofMember")
                || call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof MethodReferenceExpr writer)
                || !(call.getArgument(1) instanceof MethodReferenceExpr reader)
                || !analyzer.index.resolve(writer.getScope().toString(), source).equals(source.name())
                || !analyzer.index.resolve(reader.getScope().toString(), source).equals(source.name()))
            throw new Unsupported("Not a polymorphic constructor codec");
        var read = method(source, reader.getIdentifier());
        var write = method(source, writer.getIdentifier());
        if (!read.isStatic()
                || write.isStatic()
                || read.getBody().isEmpty()
                || write.getBody().isEmpty()) throw new Unsupported("Unknown polymorphic entry points");
        var decoded = read.getBody().get().getStatements();
        var encoded = write.getBody().get().getStatements();
        if (decoded.size() < 3 || decoded.size() != encoded.size())
            throw new Unsupported("Polymorphic header operation counts differ");
        return new Entry(
                decoded,
                encoded,
                alias(decoded.get(0), read.getParameter(0).getNameAsString()),
                alias(encoded.get(0), write.getParameter(0).getNameAsString()),
                write.getParameter(0).getNameAsString());
    }

    private Structure structure(Entry entry, int discriminator, SourceIndex.Source source) {
        var decoded = entry.decoded();
        var encoded = entry.encoded();
        var type = CodecHeader.declarator(decoded.get(discriminator), "Expected a polymorphic discriminator local");
        if (!(type.getInitializer().orElse(null) instanceof MethodCallExpr keyRead))
            throw new Unsupported("Polymorphic discriminator is not read from an enum");
        var enumerator = EnumDiscriminator.read(analyzer, keyRead, entry.input(), source);
        if (!(decoded.get(decoded.size() - 1) instanceof ReturnStmt returned))
            throw new Unsupported("Missing polymorphic constructor result");
        Expression result = returned.getExpression().orElseThrow(() -> new Unsupported("Empty polymorphic result"));
        if (result instanceof CastExpr cast
                && analyzer.index.resolve(cast.getTypeAsString(), source).equals(source.name()))
            result = cast.getExpression();
        if (!(result instanceof MethodCallExpr factory)
                || !factory.getNameAsString().equals("apply")
                || !(factory.getScope().orElse(null) instanceof FieldAccessExpr constructorField)
                || !constructorField.getScope().toString().equals(type.getNameAsString()))
            throw new Unsupported("Unknown polymorphic enum constructor invocation");
        var keyWrite = invocation(encoded.get(discriminator));
        if (!keyWrite.getScope().map(Object::toString).orElse("").equals(entry.output())
                || !keyWrite.getNameAsString().equals("writeEnum")
                || keyWrite.getArguments().size() != 1
                || !(keyWrite.getArgument(0) instanceof FieldAccessExpr typeField)
                || !(typeField.getScope() instanceof ThisExpr))
            throw new Unsupported("Polymorphic writer has a different discriminator");
        var contents = invocation(encoded.get(encoded.size() - 1));
        if (!contents.getScope().map(Object::toString).orElse("").equals("this")
                || contents.getArguments().size() != 1
                || !contents.getArgument(0).toString().equals(entry.rawOutput()))
            throw new Unsupported("Unknown polymorphic contents writer");
        var abstractWriter = method(source, contents.getNameAsString());
        if (!abstractWriter.isAbstract() || abstractWriter.getBody().isPresent())
            throw new Unsupported("Polymorphic contents writer has additional behavior");
        return new Structure(
                enumerator,
                typeField.getNameAsString(),
                constructorField.getNameAsString(),
                contents.getNameAsString(),
                factory);
    }

    private void verifyFactoryArguments(MethodCallExpr factory, List<String> header, String input) {
        var arguments = new ArrayList<>(header);
        arguments.add(input);
        if (!factory.getArguments().stream().map(Object::toString).toList().equals(arguments))
            throw new Unsupported("Polymorphic factory transforms its header arguments");
    }

    private List<String> verifyBaseConstructor(SourceIndex.Source source, List<String> header, String typeField) {
        var constructors = source.declaration().getMembers().stream()
                .filter(m -> m instanceof ConstructorDeclaration c
                        && c.getParameters().size() == header.size() + 1)
                .map(m -> (ConstructorDeclaration) m)
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Ambiguous polymorphic base constructor");
        List<String> fields = new ArrayList<>(header);
        fields.add(typeField);
        EnumDispatch.captures(constructors.getFirst(), fields);
        return List.copyOf(fields);
    }

    private List<DispatchCase> payloadCases(
            Entry entry, Structure structure, List<Field> header, List<String> baseFields, SourceIndex.Source source) {
        var cases = new ArrayList<DispatchCase>();
        for (var constant : structure.enumerator().declaration().getEntries())
            cases.add(payloadCase(entry, structure, header, baseFields, source, constant));
        return cases;
    }

    private DispatchCase payloadCase(
            Entry entry,
            Structure structure,
            List<Field> header,
            List<String> baseFields,
            SourceIndex.Source source,
            EnumConstantDeclaration constant) {
        if (constant.getArguments().size() != 1
                || !(constant.getArgument(0) instanceof MethodReferenceExpr reference)
                || !reference.getIdentifier().equals("new"))
            throw new Unsupported("Unknown polymorphic enum constructor");
        var enumSource = structure.enumerator().source();
        String owner = analyzer.index.resolve(reference.getScope().toString(), enumSource);
        var subtype = analyzer.index.source(owner);
        if (!(subtype.declaration() instanceof ClassOrInterfaceDeclaration subclass)
                || subclass.getExtendedTypes().size() != 1
                || !analyzer.index
                        .resolve(subclass.getExtendedTypes().get(0).getNameWithScope(), subtype)
                        .equals(source.name()))
            throw new Unsupported("Enum constructor does not extend its base value");
        var candidates = subclass.getConstructors().stream()
                .filter(c -> c.getParameters().size() == header.size() + 1
                        && c.getParameter(header.size()).getTypeAsString().endsWith("ByteBuf"))
                .toList();
        if (candidates.size() != 1) throw new Unsupported("Ambiguous polymorphic buffer constructor");
        var constructor = candidates.getFirst();
        var body = verifySuperConstructor(constructor, header, baseFields, structure, constant, subtype);
        var payloadWriter = method(subtype, structure.contents());
        if (payloadWriter.getBody().isEmpty()) throw new Unsupported("Subclass has no contents writer");
        Wire payload;
        if (body.isEmpty() && payloadWriter.getBody().get().isEmpty())
            payload = new Wire("org.stackanvil.packetforge.commons.Unit", JavaAst.qualified("WireCodecs.UNIT"), "UNIT");
        else {
            String modelKey = owner + "#contents", generated = analyzer.index.generated(owner) + "_Contents";
            var lowered = new ProgramLowerer(analyzer, subtype, generated)
                    .lowerBodies(
                            body,
                            payloadWriter.getBody().get(),
                            constructor.getParameter(header.size()).getNameAsString(),
                            payloadWriter.getParameter(0).getNameAsString(),
                            true);
            Model model = new Model(
                    modelKey,
                    generated,
                    lowered.fields(),
                    List.of(),
                    false,
                    List.of(),
                    lowered.program(),
                    reference.toString(),
                    "");
            analyzer.models.put(modelKey, model);
            payload = modelWire(model);
        }
        return new DispatchCase(constant.getNameAsString(), payload, owner);
    }

    private BlockStmt verifySuperConstructor(
            ConstructorDeclaration constructor,
            List<Field> header,
            List<String> baseFields,
            Structure structure,
            EnumConstantDeclaration constant,
            SourceIndex.Source subtype) {
        var body = constructor.getBody().clone();
        if (body.isEmpty()
                || !(body.getStatement(0) instanceof ExplicitConstructorInvocationStmt parent)
                || parent.isThis()
                || parent.getArguments().size() != baseFields.size())
            throw new Unsupported("Missing polymorphic superclass initialization");
        for (int i = 0; i < header.size(); i++)
            if (!parent.getArgument(i)
                    .toString()
                    .equals(constructor.getParameter(i).getNameAsString()))
                throw new Unsupported("Subclass transforms its shared header");
        if (!(parent.getArgument(header.size()) instanceof FieldAccessExpr tag)
                || !tag.getNameAsString().equals(constant.getNameAsString())
                || !analyzer.index
                        .resolve(tag.getScope().toString(), subtype)
                        .equals(structure.enumerator().name()))
            throw new Unsupported("Subclass discriminator differs from its constructor table entry");
        body.getStatements().remove(0);
        for (int i = 0; i < header.size(); i++) {
            String parameter = constructor.getParameter(i).getNameAsString();
            if (body.findAll(NameExpr.class).stream()
                    .anyMatch(n -> n.getNameAsString().equals(parameter)))
                throw new Unsupported("Subclass payload depends on shared header values");
        }
        return body;
    }

    private MethodDeclaration method(SourceIndex.Source source, String name) {
        var methods = source.declaration().getMethodsByName(name).stream()
                .filter(m -> m.getParameters().size() == 1
                        && m.getParameter(0).getTypeAsString().endsWith("ByteBuf"))
                .toList();
        if (methods.size() != 1) throw new Unsupported("Ambiguous polymorphic method: " + name);
        return methods.getFirst();
    }

    private MethodCallExpr invocation(Statement statement) {
        if (!(statement instanceof ExpressionStmt e) || !(e.getExpression() instanceof MethodCallExpr call))
            throw new Unsupported("Expected a polymorphic writer call");
        return call;
    }

    private String alias(Statement statement, String buffer) {
        var variable = CodecHeader.declarator(statement, "Expected a polymorphic buffer wrapper");
        if (!variable.getTypeAsString().equals("FriendlyByteBuf")
                || !(variable.getInitializer().orElse(null) instanceof ObjectCreationExpr created)
                || !created.getTypeAsString().equals("FriendlyByteBuf")
                || created.getArguments().size() != 1
                || !AstPattern.named(created.getArgument(0), buffer))
            throw new Unsupported("Unknown buffer wrapper in polymorphic codec");
        return variable.getNameAsString();
    }
}
