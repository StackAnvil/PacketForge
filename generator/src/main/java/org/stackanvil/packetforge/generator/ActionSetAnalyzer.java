package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Extracts enum-held action lambdas selected by a packet-wide fixed mask. */
final class ActionSetAnalyzer {
    private final Analyzer analyzer;

    ActionSetAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    private static final AstPattern READ = AstPattern.statement("""
{this.actions=$input.readEnumSet($Action.class);
 this.entries=$factory(this.actions).apply(ByteBufCodecs.list()).decode($input);}
""");
    private static final AstPattern WRITE = AstPattern.statement("""
{$output.writeEnumSet(this.actions,$Action.class);
 $factory(this.actions).apply(ByteBufCodecs.list()).encode($output,this.entries);}
""");

    private record Shape(
            EnumDeclaration enumeration,
            SourceIndex.Source enumSource,
            SourceIndex.Source builderSource,
            String readerField,
            String writerField) {}

    ProgramLowerer.Lowered lower(Expression codec, SourceIndex.Source source, String generated) {
        var methods = CodecMethods.member(codec, source, analyzer.index);
        if (!methods.constructor()) throw new Unsupported("Expected a packet buffer constructor");
        var shape = inspect(methods, source);
        String enumName = shape.enumSource().name();
        var cases = actions(shape.enumeration(), shape.enumSource(), shape.builderSource());
        var enumModel = analyzer.model(enumName);
        Wire key = new Wire(
                enumModel.generatedName(),
                "WireCodecs.enumOrdinal(" + enumModel.generatedName() + ".values())",
                "enum:" + enumName);
        String table = "dispatch_" + Integer.toUnsignedString((enumName + "#action-set").hashCode());
        Wire implementation = EnumDispatch.register(
                analyzer,
                table,
                key,
                cases,
                enumName,
                "enum-actions:" + shape.readerField() + ":" + shape.writerField());
        Wire mask = new Wire(
                "java.util.Set<" + key.type() + ">",
                "ActionSetCodecs.mask(" + key.type() + ".values())",
                "enum-mask:" + enumName);
        Wire list = new Wire(
                "java.util.List<org.stackanvil.packetforge.commons.ActionEntry<" + key.type() + ">>",
                "",
                "action-entries<dispatch:" + table + ">");
        Expression payloads = JavaAst.call(
                JavaAst.qualified("org.stackanvil.packetforge.protocol.GeneratedWireCodecs"), table + "_payloads");
        Expression entryCodec = JavaAst.staticCall(
                "WireCodecs",
                "list",
                JavaAst.staticCall("ActionSetCodecs", "entry", JavaAst.name("actions"), payloads),
                JavaAst.qualified("Integer.MAX_VALUE"));
        BlockStmt decoder = JavaAst.block(
                JavaAst.localStatement(
                        "var",
                        "actions",
                        JavaAst.call(JavaAst.expression(mask.codec()), "decode", JavaAst.name("input"))),
                JavaAst.localStatement("var", "entries", JavaAst.call(entryCodec, "decode", JavaAst.name("input"))),
                JavaAst.returnValue(JavaAst.object(generated, JavaAst.name("actions"), JavaAst.name("entries"))));
        BlockStmt encoder = JavaAst.block(
                JavaAst.localStatement("var", "actions", JavaAst.call(JavaAst.name("value"), "actions")),
                JavaAst.expressionStatement(JavaAst.call(
                        JavaAst.expression(mask.codec()), "encode", JavaAst.name("output"), JavaAst.name("actions"))),
                JavaAst.expressionStatement(JavaAst.call(
                        entryCodec, "encode", JavaAst.name("output"), JavaAst.call(JavaAst.name("value"), "entries"))));
        return new ProgramLowerer.Lowered(
                List.of(
                        new Field("actions", "EnumSet<" + enumName + ">", mask, mask),
                        new Field("entries", "List<" + source.name() + ".Entry>", list, list)),
                new Program(decoder, encoder, List.of(mask.shape(), "UUID_CODEC", implementation.shape()), List.of()));
    }

    private Shape inspect(CodecMethods methods, SourceIndex.Source source) {
        String input = methods.input(), output = methods.output();
        var bindings = READ.require(
                methods.read(), AstPattern.bindings().withName("input", input), "Unknown action mask or entry reader");
        WRITE.require(
                methods.write(),
                bindings.withName("output", output),
                "Action mask or entry writer differs from reader");
        String enumName = analyzer.index.resolve(bindings.type("Action").asString(), source);
        var enumSource = analyzer.index.source(enumName);
        if (!(enumSource.declaration() instanceof EnumDeclaration enumeration))
            throw new Unsupported("Action mask target is not an enum");
        var entryFactory = source.method(bindings.name("factory"), 1);
        String actions = entryFactory.getParameter(0).getNameAsString();
        var body = entryFactory.getBody().get().getStatements();
        if (!entryFactory.isStatic()
                || body.size() != 1
                || !(body.get(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof MethodCallExpr composite)
                || !composite.getScope().map(Object::toString).orElse("").equals("StreamCodec")
                || !composite.getNameAsString().equals("of")
                || composite.getArguments().size() != 2
                || !(composite.getArgument(0) instanceof LambdaExpr entryWriter)
                || !(composite.getArgument(1) instanceof LambdaExpr entryReader)
                || entryWriter.getParameters().size() != 2
                || entryReader.getParameters().size() != 1) throw new Unsupported("Unknown action entry factory");
        var readBody = block(entryReader);
        var writeBody = block(entryWriter);
        String entryInput = entryReader.getParameter(0).getNameAsString(),
                entryOutput = entryWriter.getParameter(0).getNameAsString(),
                entryValue = entryWriter.getParameter(1).getNameAsString();
        if (readBody.getStatements().size() != 3
                || writeBody.getStatements().size() != 2
                || !(expression(readBody.getStatement(0)) instanceof VariableDeclarationExpr variables)
                || variables.getVariables().size() != 1
                || !(variables.getVariable(0).getInitializer().orElse(null)
                        instanceof ObjectCreationExpr builderCreation)
                || !builderCreation.getArguments().toString().equals("[" + entryInput + ".readUUID()]"))
            throw new Unsupported("Unknown action entry UUID/builder reader");
        String builder = variables.getVariable(0).getNameAsString();
        String builderName = analyzer.index.resolve(builderCreation.getTypeAsString(), source);
        var builderSource = analyzer.index.source(builderName);
        if (!(readBody.getStatement(2) instanceof ReturnStmt built)
                || !built.getExpression().map(Object::toString).orElse("").equals(builder + ".build()"))
            throw new Unsupported("Action entry builder result is transformed");
        if (!writeBody.getStatement(0).toString().equals(entryOutput + ".writeUUID(" + entryValue + ".profileId());"))
            throw new Unsupported("Action entry writer has a different identifier");
        String readerField =
                actionLoop(readBody.getStatement(1), actions, enumName, enumSource, "read", builder, entryInput);
        String writerField =
                actionLoop(writeBody.getStatement(1), actions, enumName, enumSource, "write", entryOutput, entryValue);
        verifyBuilder(builderSource);
        EnumDispatch.captures(enumeration, "id", readerField, writerField);
        return new Shape(enumeration, enumSource, builderSource, readerField, writerField);
    }

    private List<DispatchCase> actions(
            EnumDeclaration enumeration, SourceIndex.Source enumSource, SourceIndex.Source builderSource) {
        String enumName = enumSource.name();
        List<DispatchCase> cases = new ArrayList<>();
        for (var constant : enumeration.getEntries()) {
            if (constant.getArguments().size() != 3
                    || !(constant.getArgument(0) instanceof IntegerLiteralExpr id)
                    || id.asNumber().intValue() != cases.size()
                    || !(constant.getArgument(1) instanceof LambdaExpr actionReader)
                    || actionReader.getParameters().size() != 2
                    || !(constant.getArgument(2) instanceof LambdaExpr actionWriter)
                    || actionWriter.getParameters().size() != 2)
                throw new Unsupported("Unknown action ID or payload lambda");
            String readValue = actionReader.getParameter(0).getNameAsString(),
                    readBuffer = actionReader.getParameter(1).getNameAsString(),
                    writeBuffer = actionWriter.getParameter(0).getNameAsString();
            var reads = block(actionReader);
            var writes = block(actionWriter);
            normalizeNullable(reads, readBuffer);
            normalizeNullable(writes, writeBuffer);
            for (var statement : new ArrayList<>(reads.getStatements()))
                if (statement instanceof ExpressionStmt e
                        && e.getExpression() instanceof AssignExpr assignment
                        && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                        && assignment.getTarget() instanceof FieldAccessExpr field
                        && field.getScope().toString().equals(readValue)) {
                    String originalType = Analyzer.declaredType(field.getNameAsString(), builderSource)
                            .replaceAll("@[A-Za-z0-9_.]+\\s*", "");
                    e.setExpression(new VariableDeclarationExpr(new VariableDeclarator(
                            StaticJavaParser.parseType(originalType),
                            field.getNameAsString(),
                            assignment.getValue().clone())));
                }
            List<Field> fields =
                    new LinearWireProjection(analyzer).lowerBodies(reads, writes, readBuffer, writeBuffer, enumSource);
            String key = enumName + "#action-" + constant.getNameAsString(),
                    name = analyzer.index.generated(enumName) + "_" + constant.getNameAsString();
            var model = new Model(key, name, fields, List.of(), false, List.of(), null, constant.toString(), "");
            analyzer.models.put(key, model);
            cases.add(new DispatchCase(constant.getNameAsString(), modelWire(model)));
        }
        return cases;
    }

    private void verifyBuilder(SourceIndex.Source builder) {
        EnumDispatch.captures(builder.declaration(), "profileId");
        var build = builder.method("build", 0);
        var body = build.getBody().get().getStatements();
        if (body.size() != 1
                || !(body.get(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof ObjectCreationExpr creation))
            throw new Unsupported("Action builder has extra result operations");
        var entrySource = analyzer.index.source(analyzer.index.resolve(creation.getTypeAsString(), builder));
        if (!(entrySource.declaration() instanceof RecordDeclaration record)
                || creation.getArguments().size() != record.getParameters().size()
                || record.getMembers().stream()
                        .anyMatch(m -> m instanceof CompactConstructorDeclaration
                                || m instanceof ConstructorDeclaration c
                                        && c.getParameters().size()
                                                == record.getParameters().size()))
            throw new Unsupported("Action result is not a direct wire record");
        for (int i = 0; i < record.getParameters().size(); i++)
            if (!creation.getArgument(i)
                            .toString()
                            .equals("this." + record.getParameter(i).getNameAsString())
                    || !record.getMethodsByName(record.getParameter(i).getNameAsString())
                            .isEmpty()) throw new Unsupported("Action builder or record transforms its fields");
    }

    private String actionLoop(
            Statement statement,
            String actions,
            String enumeration,
            SourceIndex.Source source,
            String method,
            String first,
            String second) {
        if (!(statement instanceof ForEachStmt loop)
                || !loop.getIterable().toString().equals(actions)
                || loop.getVariable().getVariables().size() != 1
                || !analyzer.index
                        .resolve(loop.getVariable().getVariable(0).getTypeAsString(), source)
                        .equals(enumeration)) throw new Unsupported("Unknown action traversal order");
        Statement operation = loop.getBody();
        if (operation instanceof BlockStmt block && block.getStatements().size() == 1)
            operation = block.getStatement(0);
        if (!(expression(operation) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals(method)
                || !call.getArguments().stream().map(Object::toString).toList().equals(List.of(first, second))
                || !(call.getScope().orElse(null) instanceof FieldAccessExpr field)
                || !field.getScope()
                        .toString()
                        .equals(loop.getVariable().getVariable(0).getNameAsString()))
            throw new Unsupported("Action loop has additional operations");
        return field.getNameAsString();
    }

    private void normalizeNullable(Node body, String buffer) {
        for (var call : new ArrayList<>(body.findAll(MethodCallExpr.class)))
            if (Set.of("readNullable", "writeNullable").contains(call.getNameAsString())
                    && call.getScope().map(Object::toString).orElse("").equals("FriendlyByteBuf")
                    && !call.getArguments().isEmpty()
                    && call.getArgument(0).toString().equals(buffer)) {
                call.getArguments().remove(0);
                call.setScope(new NameExpr(buffer));
            }
    }

    private BlockStmt block(LambdaExpr lambda) {
        return lambda.getBody() instanceof BlockStmt block
                ? block.clone()
                : new BlockStmt().addStatement(lambda.getBody().clone());
    }

    private Expression expression(Statement statement) {
        if (!(statement instanceof ExpressionStmt expression)) throw new Unsupported("Unknown action-set statement");
        return expression.getExpression();
    }
}
