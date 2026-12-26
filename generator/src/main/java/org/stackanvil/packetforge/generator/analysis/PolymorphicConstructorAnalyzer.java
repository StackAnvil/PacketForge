package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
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
        if (!(codec instanceof MethodCallExpr call) || !call.getNameAsString().equals("ofMember"))
            throw new Unsupported("Not a polymorphic constructor codec");
        var pair = CodecMethods.member(call, source, analyzer.index);
        if (pair.constructor()) throw new Unsupported("Expected a static polymorphic reader");
        var decoded = pair.read().getStatements();
        var encoded = pair.write().getStatements();
        if (decoded.size() < 3 || decoded.size() != encoded.size())
            throw new Unsupported("Polymorphic header operation counts differ");
        return new Entry(
                decoded,
                encoded,
                alias(decoded.get(0), pair.input()),
                alias(encoded.get(0), pair.output()),
                pair.output());
    }

    private Structure structure(Entry entry, int discriminator, SourceIndex.Source source) {
        var decoded = entry.decoded();
        var encoded = entry.encoded();
        var tag = EnumDiscriminator.tag(analyzer, decoded.get(discriminator), entry.input(), source);
        if (!(decoded.get(decoded.size() - 1) instanceof ReturnStmt returned))
            throw new Unsupported("Missing polymorphic constructor result");
        Expression result = returned.getExpression().orElseThrow(() -> new Unsupported("Empty polymorphic result"));
        if (result instanceof CastExpr cast
                && analyzer.index.resolve(cast.getTypeAsString(), source).equals(source.name()))
            result = cast.getExpression();
        if (!(result instanceof MethodCallExpr factory)
                || !factory.getNameAsString().equals("apply")
                || !(factory.getScope().orElse(null) instanceof FieldAccessExpr constructorField)
                || !constructorField.getScope().toString().equals(tag.variable()))
            throw new Unsupported("Unknown polymorphic enum constructor invocation");
        var key = AstPattern.statement("$output.writeEnum(this.$type);")
                .require(
                        encoded.get(discriminator),
                        AstPattern.bindings().withName("output", entry.output()),
                        "Polymorphic writer has a different discriminator");
        String contents = AstPattern.statement("this.$contents($raw);")
                .require(
                        encoded.getLast(),
                        AstPattern.bindings().withName("raw", entry.rawOutput()),
                        "Unknown polymorphic contents writer")
                .name("contents");
        var abstractWriter = method(source, contents);
        if (!abstractWriter.isAbstract() || abstractWriter.getBody().isPresent())
            throw new Unsupported("Polymorphic contents writer has additional behavior");
        return new Structure(
                tag.discriminator(), key.name("type"), constructorField.getNameAsString(), contents, factory);
    }

    private void verifyFactoryArguments(MethodCallExpr factory, List<String> header, String input) {
        var arguments = new ArrayList<>(header);
        arguments.add(input);
        if (!factory.getArguments().stream().map(Object::toString).toList().equals(arguments))
            throw new Unsupported("Polymorphic factory transforms its header arguments");
    }

    private List<String> verifyBaseConstructor(SourceIndex.Source source, List<String> header, String typeField) {
        var constructors = source.declaration().getConstructors().stream()
                .filter(c -> c.getParameters().size() == header.size() + 1)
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
        if (body.isEmpty() && payloadWriter.getBody().get().isEmpty()) payload = Wires.UNIT;
        else {
            String modelKey = owner + "#contents", generated = MinecraftNames.generated(subtype) + "_Contents";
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
        if (CodecMethods.bufferMethod(source, name, 1) instanceof MethodDeclaration method) return method;
        throw new Unsupported("Expected a polymorphic method");
    }

    private String alias(Statement statement, String buffer) {
        return AstPattern.statement("FriendlyByteBuf $alias = new FriendlyByteBuf($raw);")
                .require(
                        statement,
                        AstPattern.bindings().withName("raw", buffer),
                        "Unknown buffer wrapper in polymorphic codec")
                .name("alias");
    }
}
