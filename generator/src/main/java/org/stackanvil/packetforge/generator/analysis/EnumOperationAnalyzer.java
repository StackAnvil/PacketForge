package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.Wires;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers enum-held constructor decoders paired with an operation's virtual writer. */
record EnumOperationAnalyzer(Analyzer analyzer) {

    boolean accepts(Expression codec, SourceIndex.Source source) {
        return codec instanceof MethodCallExpr call
                && CodecMethods.accepts(call)
                && call.getArgument(1).asMethodReferenceExpr().getIdentifier().equals("new")
                && source.declaration().getConstructors().stream()
                        .filter(c -> c.getParameters().size() == 1
                                && CodecMethods.buffer(c.getParameter(0).getTypeAsString()))
                        .anyMatch(c -> READ.match(
                                        c.getBody().getStatements().getLast().orElse(null))
                                .isPresent());
    }

    private static final AstPattern READ = AstPattern.statement("this.$field = $tag.$decoder.decode($input);");
    private static final AstPattern WRITE_TAG = AstPattern.statement("$output.writeEnum(this.$field.$getter());");
    private static final AstPattern WRITE = AstPattern.statement("this.$field.$writer($output);");

    List<Field> lower(Expression codec, SourceIndex.Source source) {
        var methods = CodecMethods.member(codec, source, analyzer.index);
        if (!methods.constructor()) throw new Unsupported("Expected a packet buffer constructor");
        String input = methods.input(), output = methods.output();

        var statements = methods.read().getStatements();
        var encoded = methods.write().getStatements();
        int prefix = statements.size() - 2;
        if (prefix < 0 || encoded.size() != statements.size())
            throw new Unsupported("Unknown enum operation reader structure");
        var discriminator = EnumDiscriminator.tag(analyzer, statements.get(prefix), input, source);
        var tag = AstPattern.bindings().withName("input", input).withName("tag", discriminator.variable());
        var read = READ.require(statements.getLast().orElseThrow(), tag, "Unknown enum decoder invocation");
        var write =
                WRITE_TAG.require(encoded.get(prefix), read.withName("output", output), "Unknown discriminator writer");
        var layout = WRITE.require(encoded.getLast().orElseThrow(), write, "Unknown virtual operation writer");
        String field = layout.name("field"), decoder = layout.name("decoder"), writer = layout.name("writer");
        var enumerator = discriminator.discriminator();
        EnumDispatch.captures(enumerator.declaration(), decoder);
        String enumName = enumerator.name();
        var enumSource = enumerator.source();
        var enumeration = enumerator.declaration();
        List<Field> fields = new ArrayList<>(CodecHeader.verify(
                analyzer, statements.subList(0, prefix), encoded.subList(0, prefix), input, output, source));
        var cases = payloads(enumeration, enumSource, layout.name("getter"), writer);
        String name = "dispatch_" + Integer.toUnsignedString((enumName + "#operations").hashCode());

        Wire wire = EnumDispatch.register(
                analyzer, name, enumerator.wire(), cases, enumName, "enum-decoder:" + decoder + ":" + writer);
        fields.add(new Field(field, Analyzer.declaredType(field, source), wire, wire));
        return List.copyOf(fields);
    }

    private List<DispatchCase> payloads(
            EnumDeclaration enumeration, SourceIndex.Source enumSource, String getter, String writer) {
        String enumName = enumSource.name();
        List<DispatchCase> cases = new ArrayList<>();
        for (var constant : enumeration.getEntries()) {
            if (constant.getArguments().size() != 1) throw new Unsupported("Unknown operation decoder arguments");
            Expression argument = constant.getArgument(0);
            Wire payload;
            if (argument instanceof MethodReferenceExpr reference
                    && reference.getIdentifier().equals("new")) {
                String owner = analyzer.index.resolve(reference.getScope().toString(), enumSource);
                var operation = analyzer.index.source(owner);
                verifyTypeGetter(operation.declaration(), getter, enumName, constant.getNameAsString(), operation);
                payload = Wires.modelWire(analyzer.model(owner));
                if (!writer.equals("write")) throw new Unsupported("Operation model has a different writer");
            } else if (argument instanceof LambdaExpr lambda
                    && lambda.getParameters().size() == 1
                    && lambda.getBody() instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof FieldAccessExpr singleton) {
                var owner = analyzer.index.source(singleton.getScope().toString(), enumSource);
                if (!(owner.initializer(singleton.getNameAsString()) instanceof ObjectCreationExpr anonymous))
                    throw new Unsupported("Operation singleton is not an anonymous value");
                verifyReturn(CodecMethods.operation(anonymous, getter, 0), enumName, constant.getNameAsString(), owner);
                if (!CodecMethods.operation(anonymous, writer, 1)
                        .getBody()
                        .map(BlockStmt::isEmpty)
                        .orElse(false)) throw new Unsupported("Singleton operation has a payload");
                payload = Wires.UNIT;
            } else throw new Unsupported("Unknown enum operation constructor decoder");
            cases.add(new DispatchCase(constant.getNameAsString(), payload));
        }
        return cases;
    }

    private void verifyTypeGetter(
            TypeDeclaration<?> declaration,
            String getter,
            String enumName,
            String constant,
            SourceIndex.Source source) {
        var methods = declaration.getMethodsByName(getter);
        if (methods.size() != 1) throw new Unsupported("Missing operation type getter");
        verifyReturn(methods.getFirst(), enumName, constant, source);
    }

    private void verifyReturn(MethodDeclaration method, String enumName, String constant, SourceIndex.Source source) {
        if (!method.getParameters().isEmpty()
                || method.getBody().isEmpty()
                || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof FieldAccessExpr value)
                || !value.getNameAsString().equals(constant)
                || !analyzer.index.resolve(value.getScope().toString(), source).equals(enumName))
            throw new Unsupported("Operation type getter differs from its decoder enum entry");
    }
}
