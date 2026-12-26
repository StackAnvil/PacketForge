package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recovers declared channel codecs and the bounded remaining-byte fallback. */
final class CustomPayloadAnalyzer {
    private final Analyzer analyzer;

    CustomPayloadAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    Wire lower(MethodCallExpr call, SourceIndex.Source source) {
        if (call.getArguments().size() != 2
                || !(call.getArgument(0) instanceof LambdaExpr fallback)
                || fallback.getParameters().size() != 1
                || !(fallback.getBody() instanceof ExpressionStmt body)
                || !(body.getExpression() instanceof MethodCallExpr codec)
                || !codec.getNameAsString().equals("codec")
                || !codec.getScope()
                        .map(s -> analyzer.index.resolve(s.toString(), source))
                        .orElse("")
                        .equals("net.minecraft.network.protocol.common.custom.DiscardedPayload")
                || codec.getArguments().size() != 2
                || !codec.getArgument(0)
                        .toString()
                        .equals(fallback.getParameter(0).getNameAsString()))
            throw new Unsupported("Custom payload fallback is not a bounded discarded payload");
        String limit = analyzer.integer(codec.getArgument(1), source);
        Expression declared = call.getArgument(1);
        if (declared instanceof MethodCallExpr make
                && make.getScope().map(Object::toString).orElse("").equals("Util")
                && make.getNameAsString().equals("make")
                && make.getArguments().size() == 2) {
            if (!(make.getArgument(1) instanceof LambdaExpr initializer)
                    || initializer.getParameters().size() != 1)
                throw new Unsupported("Custom payload table initializer changes its entries");
            declared = make.getArgument(0);
            if (declared instanceof ObjectCreationExpr list
                    && list.getType().getNameAsString().equals("ArrayList")
                    && list.getArguments().isEmpty()
                    && list.getAnonymousClassBody().isEmpty()) {
                var entries = new MethodCallExpr(new NameExpr("List"), "of");
                var statements = initializer.getBody() instanceof BlockStmt block
                        ? block.getStatements()
                        : List.of(initializer.getBody());
                for (var statement : statements) {
                    if (!(statement instanceof ExpressionStmt expression)
                            || !(expression.getExpression() instanceof MethodCallExpr add)
                            || !add.getNameAsString().equals("add")
                            || add.getArguments().size() != 1
                            || !add.getScope()
                                    .map(Object::toString)
                                    .orElse("")
                                    .equals(initializer.getParameter(0).getNameAsString()))
                        throw new Unsupported("Dynamic custom payload table");
                    entries.addArgument(add.getArgument(0).clone());
                }
                declared = entries;
            } else if (!(initializer.getBody() instanceof BlockStmt block)
                    || !block.getStatements().isEmpty())
                throw new Unsupported("Custom payload table initializer changes its entries");
        }
        List<Expression> entries;
        if (declared instanceof MethodCallExpr list
                && list.getScope().map(Object::toString).orElse("").equals("List")
                && list.getNameAsString().equals("of")) entries = List.copyOf(list.getArguments());
        else if (declared instanceof MethodCallExpr list
                && list.getScope().map(Object::toString).orElse("").equals("Lists")
                && list.getNameAsString().equals("newArrayList")
                && list.getArguments().size() == 1
                && list.getArgument(0) instanceof ArrayCreationExpr array
                && array.getInitializer().isPresent())
            entries = List.copyOf(array.getInitializer().get().getValues());
        else throw new Unsupported("Custom payload table is not a static list");
        var resolver = new StaticCodecResolver(analyzer);
        List<DispatchCase> cases = new ArrayList<>();
        Set<String> channels = new HashSet<>();
        for (var entry : entries) {
            if (!(entry instanceof ObjectCreationExpr pair)
                    || !pair.getType().getNameAsString().equals("TypeAndCodec")
                    || pair.getArguments().size() != 2)
                throw new Unsupported("Custom payload entry is not a type-codec pair");
            var type = resolver.resolve(new StaticCodecResolver.Value(pair.getArgument(0), source));
            if (type.expression() instanceof MethodCallExpr factory
                    && factory.getScope().isPresent()) {
                var reference =
                        StaticJavaParser.parseExpression(factory.getScope().get() + "::" + factory.getNameAsString());
                type = resolver.invoke(
                        new StaticCodecResolver.Value(reference, type.source()),
                        factory.getArguments().stream().map(type::child).toList());
            }
            String id = resolver.identifier(resolver.accessor(type, "id"));
            if (!channels.add(id)) throw new Unsupported("Repeated custom payload channel: " + id);
            cases.add(new DispatchCase(id, analyzer.codec(pair.getArgument(1), source), id));
        }
        String sourceKey = analyzer.codecVariants.getOrDefault(source.name(), source.name());
        String name = "dispatch_"
                + Integer.toUnsignedString((sourceKey + "#custom:" + limit + "#"
                                + cases.stream().map(DispatchCase::identity).toList())
                        .hashCode());
        Wire key = new Wire("net.kyori.adventure.key.Key", JavaAst.qualified("WireCodecs.IDENTIFIER"), "IDENTIFIER");
        Wire fallbackWire = new RemainingBytes(
                        limit, "net.minecraft.network.protocol.common.custom.DiscardedPayload#codec")
                .readWire();
        Wire implementation = new Wire(
                "org.stackanvil.packetforge.commons.Variant<net.kyori.adventure.key.Key>",
                CodecAst.dispatch(key, cases, fallbackWire),
                new WireShape.Reference(WireShape.Kind.DISPATCH, name));
        String field = sourceKey.contains("#") ? sourceKey.substring(sourceKey.indexOf('#') + 1) : "STREAM_CODEC";
        analyzer.dispatches.put(
                name,
                new Dispatch(
                        name,
                        key,
                        List.copyOf(cases),
                        source.name(),
                        call.toString(),
                        implementation,
                        "",
                        field,
                        fallbackWire));
        return new Wire(implementation.type(), CodecAst.table(name), implementation.shape());
    }
}
