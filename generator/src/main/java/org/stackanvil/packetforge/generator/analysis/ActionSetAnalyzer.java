package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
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

/** Extracts enum-held action lambdas selected by a packet-wide fixed mask. */
final class ActionSetAnalyzer {
    private final Analyzer analyzer;

    ActionSetAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    private static final AstPattern READ = AstPattern.statement("""
            {
                this.actions = $input.readEnumSet($Action.class);
                this.entries = $factory(this.actions).apply(ByteBufCodecs.list()).decode($input);
            }
            """);
    private static final AstPattern WRITE = AstPattern.statement("""
            {
                $output.writeEnumSet(this.actions, $Action.class);
                $factory(this.actions).apply(ByteBufCodecs.list()).encode($output, this.entries);
            }
            """);

    private static final AstPattern ENTRY_FACTORY = AstPattern.statement("""
            return StreamCodec.of(($out, $entry) -> {
                $out.writeUUID($entry.profileId());
                for ($WriteAction $writeAction : $actions) {
                    $writeAction.$writer.write($out, $entry);
                }
            }, $in -> {
                $Builder $builder = new $Builder($in.readUUID());
                for ($ReadAction $readAction : $actions) {
                    $readAction.$reader.read($builder, $in);
                }
                return $builder.build();
            });
            """);

    static boolean accepts(SourceIndex.Source source) {
        return source.declaration().getFieldByName("actions").isPresent()
                && source.declaration().getFieldByName("entries").isPresent()
                && source.declaration().getConstructors().stream()
                        .anyMatch(c -> c.findFirst(
                                        MethodCallExpr.class,
                                        call -> call.getNameAsString().equals("readEnumSet"))
                                .isPresent());
    }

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
                JavaAst.staticCall("WireCodecs", "enumOrdinal", CodecAst.values(enumModel.generatedName())),
                new WireShape.Reference(WireShape.Kind.ENUM, enumName));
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
                JavaAst.staticCall("ActionSetCodecs", "mask", CodecAst.values(key.type())),
                "enum-mask:" + enumName);
        Wire list = new Wire(
                "java.util.List<org.stackanvil.packetforge.commons.ActionEntry<" + key.type() + ">>",
                null,
                "action-entries<dispatch:" + table + ">");
        var actions = JavaAst.name("actions");
        var payloads = CodecAst.tableMethod(table, "_payloads");
        var entry = JavaAst.staticCall("ActionSetCodecs", "entry", actions, payloads);
        var entries = CodecAst.factory("list", entry, CodecAst.unbounded());
        var bindings = new JavaFlowEmitter();
        var maskCodec = bindings.bind(mask);
        var entryCodec = bindings.bind(new Wire(list.type(), entries, list.kind()));
        var decoder = JavaAst.block(
                CodecAst.readLocal("var", "actions", maskCodec),
                CodecAst.readLocal("var", "entries", entryCodec),
                JavaAst.returnValue(JavaAst.object(generated, actions, JavaAst.name("entries"))));
        var encoder = JavaAst.block(
                JavaAst.localStatement("var", "actions", JavaAst.call(JavaAst.name("value"), "actions")),
                CodecAst.write(maskCodec, actions),
                CodecAst.write(entryCodec, JavaAst.call(JavaAst.name("value"), "entries")));
        var bodies = new FlowAnalyzer(List.of("actions", "entries"), List.of(), bindings).lower(decoder, encoder);
        return new ProgramLowerer.Lowered(
                List.of(
                        new Field("actions", "EnumSet<" + enumName + ">", mask, mask),
                        new Field("entries", "List<" + source.name() + ".Entry>", list, list)),
                new Program(
                        bodies.reader(),
                        bodies.writer(),
                        List.of(mask.shape(), "UUID_CODEC", implementation.shape()),
                        List.of()));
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
        if (!entryFactory.isStatic()) throw new Unsupported("Action entry factory must be static");
        var entry = ENTRY_FACTORY.require(
                entryFactory.getBody().orElseThrow(),
                AstPattern.bindings()
                        .withName("actions", entryFactory.getParameter(0).getNameAsString()),
                "Action entry must transfer the UUID and traverse the selected actions in order");
        for (String role : List.of("ReadAction", "WriteAction"))
            if (!analyzer.index.resolve(entry.type(role).asString(), source).equals(enumName))
                throw new Unsupported("Entry loop uses a different enum from the action mask");
        var builderSource = analyzer.index.source(
                analyzer.index.resolve(entry.type("Builder").asString(), source));
        String readerField = entry.name("reader"), writerField = entry.name("writer");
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

    private void normalizeNullable(Node body, String buffer) {
        for (var call : new ArrayList<>(body.findAll(MethodCallExpr.class)))
            if (Set.of("readNullable", "writeNullable").contains(call.getNameAsString())
                    && call.getScope().map(Object::toString).orElse("").equals("FriendlyByteBuf")
                    && !call.getArguments().isEmpty()
                    && AstPattern.named(call.getArgument(0), buffer)) {
                call.getArguments().remove(0);
                call.setScope(new NameExpr(buffer));
            }
    }

    private BlockStmt block(LambdaExpr lambda) {
        return lambda.getBody() instanceof BlockStmt block
                ? block.clone()
                : new BlockStmt().addStatement(lambda.getBody().clone());
    }
}
