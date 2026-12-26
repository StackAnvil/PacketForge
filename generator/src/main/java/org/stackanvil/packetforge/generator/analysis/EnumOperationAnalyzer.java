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
        var layout = EnumDispatch.inspect(analyzer, methods, source, false);
        var read = READ.require(layout.read(), layout.names(), "Unknown enum decoder invocation");
        var key = WRITE_TAG.require(layout.writeTag(), read, "Unknown discriminator writer");
        var names = WRITE.require(layout.write(), key, "Unknown virtual operation writer");
        String field = names.name("field"), decoder = names.name("decoder"), writer = names.name("writer");
        EnumDispatch.captures(layout.type().declaration(), decoder);
        return layout.layout(
                field,
                Analyzer.declaredType(field, source),
                "operations",
                "enum-decoder:" + decoder + ":" + writer,
                constant -> payload(layout.type().source(), names.name("getter"), writer, constant));
    }

    private DispatchCase payload(
            SourceIndex.Source enumSource, String getter, String writer, EnumConstantDeclaration constant) {
        String enumName = enumSource.name();
        if (constant.getArguments().size() != 1) throw new Unsupported("Unknown operation decoder arguments");
        Expression argument = constant.getArgument(0);
        Wire payload;
        if (argument instanceof MethodReferenceExpr reference
                && reference.getIdentifier().equals("new")) {
            String owner = analyzer.index.resolve(reference.getScope().toString(), enumSource);
            var operation = analyzer.index.source(owner);
            verifyReturn(operation.method(getter, 0), enumName, constant.getNameAsString(), operation);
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
        return new DispatchCase(constant.getNameAsString(), payload);
    }

    private static final AstPattern GETTER = AstPattern.statement("return $$owner.$constant;");

    private void verifyReturn(MethodDeclaration method, String enumName, String constant, SourceIndex.Source source) {
        var result = GETTER.requireMethod(method, "Unknown operation type getter");
        if (!result.name("constant").equals(constant)
                || !analyzer.index
                        .resolve(result.expression("owner").toString(), source)
                        .equals(enumName))
            throw new Unsupported("Operation type getter differs from its decoder enum entry");
    }
}
