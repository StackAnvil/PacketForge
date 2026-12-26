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
        var special = specialized(codec, source, generatedName);
        if (!(special instanceof Match.Absent)) return analyzer.counted("layout.specialized", special.require());
        var declaration = declarative(codec, source);
        if (!(declaration instanceof Match.Absent(var reason)))
            return analyzer.counted("layout.declarative", declaration.require());
        if (isStreamFactory(codec, "composite"))
            return analyzer.counted(
                    "layout.composite",
                    dedicated(() -> fieldsFromModel(analyzer.compositeWire((MethodCallExpr) codec, source)))
                            .require());

        var failures = new StringJoiner("; ")
                .add(reason.isEmpty() ? "Unsupported codec declaration: " + Analyzer.shortText(codec) : reason);
        var enums = new EnumOperationAnalyzer(analyzer);
        if (enums.accepts(codec, source)) {
            var result = Match.probe(() -> ModelLayout.fields(enums.lower(codec, source)));
            if (!(result instanceof Match.Absent(var detail))) return analyzer.counted("layout.enum", result.require());
            failures.add("enum operation: " + detail);
        }
        if (source.declaration() instanceof ClassOrInterfaceDeclaration type && type.isAbstract())
            return analyzer.counted(
                    "layout.program",
                    ModelLayout.fields(new PolymorphicConstructorAnalyzer(analyzer).lower(codec, source)));
        if (!CodecMethods.accepts(codec)) throw new Unsupported(failures.toString());
        return new ProgramLowerer(analyzer, source, generatedName).extract(codec, failures);
    }

    private Match<ModelLayout> dedicated(Supplier<ModelLayout> rule) {
        var result = Match.probe(rule);
        return result instanceof Match.Absent(var reason) ? new Match.Invalid<>(reason) : result;
    }

    private Match<ModelLayout> special(String feature, Supplier<ModelLayout> rule) {
        return dedicated(() -> analyzer.counted("special." + feature, rule.get()));
    }

    private Match<ModelLayout> specialized(Expression codec, SourceIndex.Source source, String generatedName) {
        if (CommandPacketAnalyzer.accepts(codec, source))
            return special("command", () -> new CommandPacketAnalyzer(analyzer).lower(codec, source));
        if (!(codec instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("codec")
                || !CodecMethods.accepts(codec)) return new Match.Absent<>("");
        if (ActionSetAnalyzer.accepts(source))
            return special("actions", () -> new ActionSetAnalyzer(analyzer).lower(codec, source, generatedName));
        if (LoginQueryAnalyzer.accepts(source))
            return special(
                    "loginQuery", () -> ModelLayout.fields(new LoginQueryAnalyzer(analyzer).lower(codec, source)));
        return new Match.Absent<>("");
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
                return Match.probe(() -> analyzer.constructors.memberCodec(call, source));
            }
            if (isConstructorMapping(call, source)) {
                return Match.probe(() -> {
                    String field = analyzer.constructors.getterField(call.getArgument(1), source);
                    Wire underlying = analyzer.codec(call.getScope().orElseThrow(), source);
                    return ModelLayout.fields(
                            List.of(new Field(field, Analyzer.declaredType(field, source), underlying, underlying)));
                });
            }
        }
        if (codec instanceof NameExpr
                || codec instanceof FieldAccessExpr
                || codec instanceof MethodCallExpr call && call.getScope().isEmpty()) {
            return Match.probe(() -> {
                Wire underlying = analyzer.codec(codec, source);
                if (!underlying.kind().is(WireShape.Kind.MODEL))
                    throw new Unsupported("Codec does not construct its declared model");
                return fieldsFromModel(underlying);
            });
        }
        if (codec instanceof ObjectCreationExpr anonymous
                && anonymous.getAnonymousClassBody().isPresent()) {
            return Match.probe(() -> new DelegatingCodecAnalyzer(analyzer).lower(anonymous, source));
        }
        return new Match.Absent<>("");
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
