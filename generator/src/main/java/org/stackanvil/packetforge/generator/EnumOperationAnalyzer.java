package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Recovers enum-held constructor decoders paired with an operation's virtual writer. */
final class EnumOperationAnalyzer {
    private final Analyzer analyzer;

    EnumOperationAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    boolean accepts(Expression codec, SourceIndex.Source source) {
        if (!(codec instanceof MethodCallExpr call)
                || call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof MethodReferenceExpr)
                || !(call.getArgument(1) instanceof MethodReferenceExpr reader)
                || !reader.getIdentifier().equals("new")) {
            return false;
        }
        return source.declaration().getMembers().stream()
                .filter(member -> member instanceof ConstructorDeclaration constructor
                        && constructor.getParameters().size() == 1
                        && constructor.getParameter(0).getTypeAsString().endsWith("ByteBuf"))
                .map(member -> (ConstructorDeclaration) member)
                .anyMatch(constructor ->
                        constructor.getBody().getStatements().getLast().orElse(null) instanceof ExpressionStmt statement
                                && statement.getExpression() instanceof AssignExpr assignment
                                && assignment.getValue() instanceof MethodCallExpr decode
                                && decode.getNameAsString().equals("decode")
                                && decode.getScope().orElse(null) instanceof FieldAccessExpr decoder
                                && decoder.getScope() instanceof NameExpr);
    }

    private static final AstPattern TAG = AstPattern.statement("$Type $tag = $input.readEnum($Enum.class);");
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
        var tag = TAG.require(
                statements.get(prefix), AstPattern.bindings().withName("input", input), "Expected enum discriminator");
        var read = READ.require(statements.getLast().orElseThrow(), tag, "Unknown enum decoder invocation");
        var write =
                WRITE_TAG.require(encoded.get(prefix), read.withName("output", output), "Unknown discriminator writer");
        var layout = WRITE.require(encoded.getLast().orElseThrow(), write, "Unknown virtual operation writer");
        String field = layout.name("field"), decoder = layout.name("decoder"), writer = layout.name("writer");
        String enumName = analyzer.index.resolve(tag.type("Enum").asString(), source);
        var enumSource = analyzer.index.source(enumName);
        if (!(enumSource.declaration() instanceof EnumDeclaration enumeration))
            throw new Unsupported("Expected an enum");
        EnumDispatch.captures(enumeration, decoder);
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < prefix; i++) {
            if (!(statements.get(i) instanceof ExpressionStmt entry)
                    || !(entry.getExpression() instanceof AssignExpr a)
                    || !(a.getTarget() instanceof FieldAccessExpr f)
                    || !(f.getScope() instanceof ThisExpr)
                    || a.getOperator() != AssignExpr.Operator.ASSIGN
                    || !(encoded.get(i) instanceof ExpressionStmt e)
                    || !(e.getExpression() instanceof MethodCallExpr operation))
                throw new Unsupported("Unknown operation prefix layout");
            Wire prefixRead = analyzer.read(a.getValue(), input, source);
            Wire written = analyzer.write(operation, output, f.getNameAsString(), prefixRead, source);
            if (!prefixRead.type().equals(written.type()) || !prefixRead.shape().equals(written.shape()))
                throw new Unsupported("Operation prefix wire mismatch");
            fields.add(new Field(
                    f.getNameAsString(), Analyzer.declaredType(f.getNameAsString(), source), prefixRead, written));
        }

        var cases = payloads(enumeration, enumSource, layout.name("getter"), writer);
        var keyRead = statements
                .get(prefix)
                .asExpressionStmt()
                .getExpression()
                .asVariableDeclarationExpr()
                .getVariable(0)
                .getInitializer()
                .orElseThrow();
        Wire key = analyzer.read(keyRead, input, source);
        String name = "dispatch_" + Integer.toUnsignedString((enumName + "#operations").hashCode());

        Wire wire =
                EnumDispatch.register(analyzer, name, key, cases, enumName, "enum-decoder:" + decoder + ":" + writer);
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
                var model = analyzer.model(owner);
                payload = new Wire(model.generatedName(), model.generatedName() + ".CODEC", "model:" + owner);
                if (!writer.equals("write")) throw new Unsupported("Operation model has a different writer");
            } else if (argument instanceof LambdaExpr lambda
                    && lambda.getParameters().size() == 1
                    && lambda.getBody() instanceof ExpressionStmt expression
                    && expression.getExpression() instanceof FieldAccessExpr singleton) {
                var owner = analyzer.index.source(
                        analyzer.index.resolve(singleton.getScope().toString(), enumSource));
                Expression value = owner.declaration()
                        .getFieldByName(singleton.getNameAsString())
                        .orElseThrow(() -> new Unsupported("Missing operation singleton"))
                        .getVariable(0)
                        .getInitializer()
                        .orElseThrow();
                if (!(value instanceof ObjectCreationExpr anonymous)
                        || anonymous.getAnonymousClassBody().isEmpty())
                    throw new Unsupported("Operation singleton is not an anonymous value");
                var members = anonymous.getAnonymousClassBody().get();
                var getters = members.stream()
                        .filter(m -> m instanceof MethodDeclaration d
                                && d.getNameAsString().equals(getter))
                        .map(m -> (MethodDeclaration) m)
                        .toList();
                if (getters.size() != 1) throw new Unsupported("Missing singleton operation type");
                verifyReturn(getters.getFirst(), enumName, constant.getNameAsString(), owner);
                var methods = members.stream()
                        .filter(m -> m instanceof MethodDeclaration d
                                && d.getNameAsString().equals(writer))
                        .map(m -> (MethodDeclaration) m)
                        .toList();
                if (methods.size() != 1
                        || methods.getFirst().getParameters().size() != 1
                        || methods.getFirst().getBody().isEmpty()
                        || !methods.getFirst().getBody().get().isEmpty())
                    throw new Unsupported("Singleton operation has a payload");
                payload = new Wire("org.stackanvil.packetforge.commons.Unit", "WireCodecs.UNIT", "UNIT");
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
