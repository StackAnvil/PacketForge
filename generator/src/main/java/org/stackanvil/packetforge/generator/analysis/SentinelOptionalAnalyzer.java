package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Lowers optional records whose first unsigned byte doubles as an absence marker. */
record SentinelOptionalAnalyzer(Analyzer analyzer) {
    private static final AstPattern READ = AstPattern.statement("""
        {
            int $size = $input.readUnsignedByte();
            if ($size > 0) $$payload: {} else return Optional.empty();
        }
        """);
    private static final AstPattern RESULT = AstPattern.statement("return Optional.of($$value);");
    private static final AstPattern WRITE =
            AstPattern.statement("if ($optional.isPresent()) $$payload: {} else $output.writeByte(0);");
    private static final AstPattern ALIAS = AstPattern.statement("$Type $alias = $optional.get();");

    private record ReaderShape(List<VariableDeclarator> decoded, Map<String, String> fieldNames) {}

    private record WriterShape(String output, String alias, BlockStmt encoded) {}

    Wire lower(MethodCallExpr codec, SourceIndex.Source source) {
        if (!(source.declaration() instanceof RecordDeclaration record)
                || codec.getArguments().size() != 2
                || !(codec.getArgument(0) instanceof MethodReferenceExpr writerRef)
                || !(codec.getArgument(1) instanceof MethodReferenceExpr readerRef))
            throw new Unsupported("Not an optional-record codec");
        var readers = source.declaration().getMethodsByName(readerRef.getIdentifier());
        var writers = source.declaration().getMethodsByName(writerRef.getIdentifier());
        if (readers.size() != 1 || writers.size() != 1) throw new Unsupported("Ambiguous optional-record methods");
        var reader = readers.getFirst();
        var writer = writers.getFirst();
        if (!reader.getTypeAsString().startsWith("Optional<")
                || reader.getParameters().size() != 1
                || writer.getParameters().size() != 2
                || reader.getBody().isEmpty()
                || writer.getBody().isEmpty()) throw new Unsupported("Not an optional-record reader and writer");
        String input = reader.getParameter(0).getNameAsString(),
                output = writer.getParameter(0).getNameAsString(),
                optional = writer.getParameter(1).getNameAsString();
        var read = readPayload(reader, record, input, source);
        var write = writePayload(writer, optional, output, read.decoded().size());
        var fields = fields(read, write, record, input, source);
        String key = source.name() + "#sentinel";
        String generated = analyzer.index.generated(source.name()) + "_Payload";
        Model model = new Model(
                key,
                generated,
                List.copyOf(fields),
                List.of(),
                false,
                List.of(),
                null,
                "optional unsigned-byte sentinel");
        analyzer.models.put(key, model);
        return new Wire(
                "java.util.Optional<" + generated + ">",
                CodecAst.factory(
                        "sentinelOptional",
                        CodecAst.model(generated),
                        JavaAst.qualified("WireCodecs.UNSIGNED_BYTE"),
                        JavaAst.integer(0)),
                "optional<model:" + key + ">");
    }

    private ReaderShape readPayload(
            MethodDeclaration reader, RecordDeclaration record, String input, SourceIndex.Source source) {
        var body = reader.getBody().get();
        var match =
                READ.require(body, AstPattern.bindings().withName("input", input), "Unknown optional-record reader");
        var present = match.block("payload");
        if (present.isEmpty()) throw new Unsupported("Missing optional payload");
        var created = RESULT.require(present.getStatements().getLast().orElseThrow(), match, "Missing optional result")
                .expression("value", ObjectCreationExpr.class)
                .orElseThrow(() -> new Unsupported("Expected payload constructor"));
        if (!analyzer.index
                        .resolve(created.getType().getNameWithScope(), source)
                        .equals(source.name())
                || created.getArguments().size() != record.getParameters().size())
            throw new Unsupported("Invalid payload constructor");
        var discriminator = body.getStatement(0)
                .asExpressionStmt()
                .getExpression()
                .asVariableDeclarationExpr()
                .getVariable(0);
        List<VariableDeclarator> decoded = new ArrayList<>();
        decoded.add(discriminator);
        for (int i = 0; i < present.getStatements().size() - 1; i++) {
            if (!(present.getStatement(i) instanceof ExpressionStmt expression)
                    || !(expression.getExpression() instanceof VariableDeclarationExpr declaration)
                    || declaration.getVariables().size() != 1
                    || declaration.getVariable(0).getInitializer().isEmpty())
                throw new Unsupported("Optional-record reader transforms a wire field");
            decoded.add(declaration.getVariable(0));
        }
        Map<String, String> fieldNames = new HashMap<>();
        for (int i = 0; i < created.getArguments().size(); i++) {
            if (!(created.getArgument(i) instanceof NameExpr name)
                    || fieldNames.put(
                                    name.getNameAsString(),
                                    record.getParameter(i).getNameAsString())
                            != null)
                throw new Unsupported("Optional-record constructor transforms or repeats a wire field");
        }
        return new ReaderShape(List.copyOf(decoded), Map.copyOf(fieldNames));
    }

    private WriterShape writePayload(MethodDeclaration writer, String optional, String output, int decodedCount) {
        var names = AstPattern.bindings().withName("optional", optional).withName("output", output);
        var encoded = WRITE.require(writer.getBody().orElseThrow(), names, "Unknown optional-record writer")
                .block("payload");
        if (encoded.getStatements().size() != decodedCount + 1)
            throw new Unsupported("Optional-record writer changes its payload");
        var alias = ALIAS.require(encoded.getStatement(0), names, "Expected optional payload alias");
        return new WriterShape(output, alias.name("alias"), encoded);
    }

    private List<Field> fields(
            ReaderShape read, WriterShape write, RecordDeclaration record, String input, SourceIndex.Source source) {
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < read.decoded().size(); i++) {
            var variable = read.decoded().get(i);
            String fieldName = read.fieldNames().get(variable.getNameAsString());
            if (fieldName == null) throw new Unsupported("Optional-record reader discards a wire field");
            Expression expression = staticBuffer(variable.getInitializer().orElseThrow(), input, false);
            Wire readWire = analyzer.buffers.read(expression, input, source);
            if (!(write.encoded().getStatement(i + 1) instanceof ExpressionStmt statement)
                    || !(statement.getExpression() instanceof MethodCallExpr operation))
                throw new Unsupported("Optional-record writer transforms a wire field");
            operation = (MethodCallExpr) staticBuffer(operation, write.output(), true);
            for (var field : operation.findAll(FieldAccessExpr.class))
                if (field.getScope().toString().equals(write.alias())) field.setScope(new ThisExpr());
            Wire writeWire = analyzer.buffers.write(operation, write.output(), fieldName, readWire, source);
            if (!readWire.type().equals(writeWire.type()) || !readWire.shape().equals(writeWire.shape()))
                throw new Unsupported("Optional-record reader and writer wire types differ");
            fields.add(new Field(fieldName, Analyzer.declaredType(fieldName, source), readWire, writeWire));
        }
        if (fields.size() != record.getParameters().size())
            throw new Unsupported("Optional-record layout omits fields");
        return fields;
    }

    private Expression staticBuffer(Expression expression, String buffer, boolean write) {
        Expression copy = expression.clone();
        if (copy instanceof MethodCallExpr call
                && call.getScope().map(Object::toString).orElse("").equals("FriendlyByteBuf")
                && call.getNameAsString().startsWith(write ? "write" : "read")
                && !call.getArguments().isEmpty()
                && AstPattern.named(call.getArgument(0), buffer)) {
            call.getArguments().remove(0);
            call.setScope(new NameExpr(buffer));
        }
        return copy;
    }
}
