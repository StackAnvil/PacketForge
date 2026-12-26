package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers codecs that delegate decoding and encoding to different wire schemas. */
final class DelegatingCodecAnalyzer {
    private final Analyzer analyzer;

    DelegatingCodecAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    record Lowered(List<Field> fields, String decodeFailure) {}

    Lowered lower(ObjectCreationExpr codec, SourceIndex.Source source) {
        var members = codec.getAnonymousClassBody().orElseThrow();
        var methods = CodecMethods.of(codec);
        String decodeFailure = "";
        BlockStmt readBody = methods.read();
        if (readBody.getStatements().size() == 1
                && readBody.getStatement(0) instanceof TryStmt attempt
                && attempt.getFinallyBlock().isEmpty()
                && attempt.getResources().isEmpty()) {
            for (var handler : attempt.getCatchClauses())
                if (handler.getBody().getStatements().size() != 1
                        || !(handler.getBody().getStatement(0) instanceof ThrowStmt thrown)
                        || !(thrown.getExpression() instanceof ObjectCreationExpr exception)
                        || exception.getArguments().size() != 1
                        || !exception
                                .getArgument(0)
                                .toString()
                                .equals(handler.getParameter().getNameAsString()))
                    throw new Unsupported("Codec exception handler changes decoded values");
            if (attempt.getCatchClauses().size() != 1
                    || !attempt.getCatchClauses()
                            .get(0)
                            .getParameter()
                            .getTypeAsString()
                            .equals("DecoderException")
                    || !attempt.getCatchClauses()
                            .get(0)
                            .getBody()
                            .findAll(ObjectCreationExpr.class)
                            .getFirst()
                            .getTypeAsString()
                            .equals("SkipPacketDecoderException"))
                throw new Unsupported("Unknown forwarding codec exception policy");
            decodeFailure = "SkipPacketDecoderException";
            readBody = attempt.getTryBlock();
        }
        var decode = methods.decoder(readBody);
        var encode = methods.encoder(methods.write());
        var resolver = new StaticCodecResolver(analyzer);
        var local = List.copyOf(members);
        Wire read = resolver.codec(new StaticCodecResolver.Value(decode, source, Map.of(), local));
        Wire write = resolver.codec(new StaticCodecResolver.Value(encode, source, Map.of(), local));
        if (!read.kind().is(WireShape.Kind.MODEL) || !write.kind().is(WireShape.Kind.MODEL))
            throw new Unsupported("Forwarding codecs do not construct record layouts");
        var readModel = analyzer.models.get(read.kind().reference(WireShape.Kind.MODEL));
        var writeModel = analyzer.models.get(write.kind().reference(WireShape.Kind.MODEL));
        if (readModel.fields().size() != writeModel.fields().size())
            throw new Unsupported("Forwarding record layouts have different arities");
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < readModel.fields().size(); i++) {
            var a = readModel.fields().get(i);
            var b = writeModel.fields().get(i);
            if (!a.name().equals(b.name()) || !a.read().type().equals(b.write().type()))
                throw new Unsupported("Forwarding codec fields have different types");
            fields.add(new Field(a.name(), a.originalType(), a.read(), b.write()));
        }
        return new Lowered(List.copyOf(fields), decodeFailure);
    }
}
