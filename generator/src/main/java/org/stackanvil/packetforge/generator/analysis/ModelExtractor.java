package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Supplier;
import org.stackanvil.packetforge.generator.schema.Schema.Field;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Selects serialization rules independently of model identity, caching, and reachability. */
record ModelExtractor(Analyzer analyzer) {

    ModelLayout extract(Expression codec, SourceIndex.Source source, String generatedName) {
        var result = specialized(codec, source, generatedName);
        if (result instanceof Match.Absent)
            return general(codec, source, generatedName).require();
        return analyzer.counted("layout.specialized", result.require());
    }

    private Match<ModelLayout> selected(String name, Match<ModelLayout> result) {
        return result instanceof Match.Success ? analyzer.counted(name, result) : result;
    }

    private Match<ModelLayout> dedicated(Supplier<ModelLayout> rule) {
        var result = Match.probe(rule);
        return result instanceof Match.Absent(var reason) ? new Match.Invalid<>(reason) : result;
    }

    private Match<ModelLayout> specialized(Expression codec, SourceIndex.Source source, String generatedName) {
        if (CommandPacketAnalyzer.accepts(codec, source))
            return dedicated(() -> {
                var lowered = new CommandPacketAnalyzer(analyzer).lower(codec, source);
                return new ModelLayout(lowered.fields(), null, lowered.validations(), "");
            });
        if (!(codec instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("codec")
                || !CodecMethods.accepts(codec)) return new Match.Absent<>("");
        if (ActionSetAnalyzer.accepts(source))
            return dedicated(
                    () -> ModelLayout.program(new ActionSetAnalyzer(analyzer).lower(codec, source, generatedName)));
        if (LoginQueryAnalyzer.accepts(source))
            return dedicated(() -> ModelLayout.fields(new LoginQueryAnalyzer(analyzer).lower(codec, source)));
        return new Match.Absent<>("");
    }

    private Match<ModelLayout> general(Expression codec, SourceIndex.Source source, String generatedName) {
        var direct = declarative(codec, source);
        if (!(direct instanceof Match.Absent(var reason))) return selected("layout.declarative", direct);
        if (isStreamFactory(codec, "composite"))
            return selected(
                    "layout.composite",
                    dedicated(() -> fieldsFromModel(analyzer.compositeWire((MethodCallExpr) codec, source))));

        var failures = new StringJoiner("; ");
        failures.add(reason.isEmpty() ? "Unsupported codec declaration: " + Analyzer.shortText(codec) : reason);
        var enums = new EnumOperationAnalyzer(analyzer);
        if (enums.accepts(codec, source)) {
            var result = Match.probe(() -> ModelLayout.fields(enums.lower(codec, source)));
            if (!(result instanceof Match.Absent(var detail))) return selected("layout.enum", result);
            failures.add("enum operation: " + detail);
        }

        var program = imperative(codec, source, generatedName);
        switch (program) {
            case Match.Success success -> {
                return analyzer.counted("layout.program", program);
            }
            case Match.Invalid(var detail) -> {
                failures.add("imperative: " + detail);
                failures.add("projection: skipped after a proven wire mismatch");
                return new Match.Invalid<>(failures.toString());
            }
            case Match.Absent(var detail) -> {
                if (!detail.isEmpty()) failures.add("imperative: " + detail);
            }
        }
        if (CodecMethods.accepts(codec)) {
            var projection =
                    Match.probe(() -> ModelLayout.fields(new LinearWireProjection(analyzer).lower(codec, source)));
            if (!(projection instanceof Match.Absent(var detail))) return selected("layout.projection", projection);
            failures.add("projection: " + detail);
        }
        return new Match.Absent<>(failures.toString());
    }

    private Match<ModelLayout> declarative(Expression codec, SourceIndex.Source source) {
        if (isStreamFactory(codec, "unit")) return new Match.Success<>(ModelLayout.fields(List.of()));
        if (isStreamFactory(codec, "composite")) {
            return Match.probe(() -> ModelLayout.fields(analyzer.composites.composite((MethodCallExpr) codec, source)));
        }
        if (codec instanceof MethodCallExpr call) {
            if (call.getScope().orElse(null) instanceof NameExpr scope
                    && Set.of("Packet", "StreamCodec", "CustomPacketPayload").contains(scope.getNameAsString())
                    && Set.of("codec", "ofMember").contains(call.getNameAsString())) {
                return Match.probe(() -> ModelLayout.fields(analyzer.constructors.memberCodec(call, source)));
            }
            if (isConstructorMapping(call, source)) {
                return Match.probe(() -> {
                    String field = analyzer.constructors.getterField(call.getArgument(1), source);
                    Wire underlying = analyzer.codec(call.getScope().orElseThrow(), source);
                    return ModelLayout.fields(
                            List.of(new Field(field, Analyzer.declaredType(field, source), underlying, underlying)));
                });
            }
            if (call.getScope().isEmpty()) {
                return Match.probe(() -> {
                    Wire underlying = new StaticCodecResolver(analyzer)
                            .factory(
                                    call.clone()
                                            .setScope(new NameExpr(
                                                    source.declaration().getNameAsString())),
                                    source);
                    if (!underlying.kind().is(WireShape.Kind.MODEL)) {
                        throw new Unsupported("Codec factory does not construct its declared model");
                    }
                    return fieldsFromModel(underlying);
                });
            }
        }
        if (codec instanceof NameExpr || codec instanceof FieldAccessExpr) {
            return Match.probe(() -> {
                Wire underlying = analyzer.codec(codec, source);
                if (!underlying.kind().is(WireShape.Kind.MODEL)) {
                    throw new Unsupported("Codec alias does not construct this value");
                }
                return fieldsFromModel(underlying);
            });
        }
        if (codec instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent()) {
            return Match.probe(() -> {
                var lowered = new DelegatingCodecAnalyzer(analyzer).lower(anonymous, source);
                return new ModelLayout(lowered.fields(), null, List.of(), lowered.decodeFailure());
            });
        }
        return new Match.Absent<>("");
    }

    private Match<ModelLayout> imperative(Expression codec, SourceIndex.Source source, String generatedName) {
        if (source.declaration() instanceof ClassOrInterfaceDeclaration clazz && clazz.isAbstract()) {
            return Match.probe(
                    () -> ModelLayout.fields(new PolymorphicConstructorAnalyzer(analyzer).lower(codec, source)));
        }
        if (!CodecMethods.accepts(codec)) return new Match.Absent<>("");
        return Match.probe(() -> ModelLayout.program(new ProgramLowerer(analyzer, source, generatedName).lower(codec)));
    }

    private ModelLayout fieldsFromModel(Wire wire) {
        return ModelLayout.fields(
                analyzer.models.get(wire.kind().reference(WireShape.Kind.MODEL)).fields());
    }

    private boolean isConstructorMapping(MethodCallExpr call, SourceIndex.Source source) {
        return AstPattern.calls(call, "map", 2)
                && call.getArgument(0) instanceof MethodReferenceExpr constructor
                && constructor.getIdentifier().equals("new")
                && analyzer.index
                        .resolve(constructor.getScope().toString(), source)
                        .equals(source.name());
    }

    static boolean isStreamFactory(Expression codec, String method) {
        return codec instanceof MethodCallExpr call
                && call.getScope().orElse(null) instanceof NameExpr scope
                && scope.getNameAsString().equals("StreamCodec")
                && call.getNameAsString().equals(method);
    }
}
