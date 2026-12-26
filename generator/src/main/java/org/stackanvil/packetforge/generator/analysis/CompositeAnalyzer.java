package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.declaredType;
import static org.stackanvil.packetforge.generator.schema.Wires.modelWire;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Pairs composite getters with codecs and projects generic factory results. */
final class CompositeAnalyzer {
    private final Analyzer analyzer;
    private final SourceIndex index;

    CompositeAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }

    List<Field> composite(MethodCallExpr call, SourceIndex.Source source) {
        var args = call.getArguments();
        if (args.isEmpty()
                || args.size() % 2 != 1
                || !(args.get(args.size() - 1) instanceof MethodReferenceExpr constructor)
                || !index.resolve(constructor.getScope().toString(), source).equals(source.name()))
            throw new Unsupported("Composite does not end in its constructor or factory");
        if (!constructor.getIdentifier().equals("new")) {
            var factories = source.declaration().getMethodsByName(constructor.getIdentifier());
            if (factories.size() != 1
                    || !factories.getFirst().isStatic()
                    || factories.getFirst().getBody().isEmpty()) throw new Unsupported("Unknown composite factory");
            var body = factories.getFirst().getBody().get();
            if (body.getStatements().size() != 1
                    || !(body.getStatement(0) instanceof ReturnStmt returned)
                    || !(returned.getExpression().orElse(null) instanceof ObjectCreationExpr created)
                    || !created.getArguments().stream()
                            .map(Object::toString)
                            .toList()
                            .equals(factories.getFirst().getParameters().stream()
                                    .map(p -> p.getNameAsString())
                                    .toList())) throw new Unsupported("Composite factory transforms its arguments");
        }
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < args.size() - 1; i += 2) {
            String name = analyzer.getterField(args.get(i + 1), source);
            String fieldType = declaredType(name, source);
            Wire wire = analyzer.codec(args.get(i), source);
            fields.add(new Field(name, fieldType, wire, wire));
        }
        if (source.declaration() instanceof RecordDeclaration record
                && !record.getParameters().stream()
                        .map(p -> p.getNameAsString())
                        .toList()
                        .equals(fields.stream().map(Field::name).toList()))
            throw new Unsupported("Composite getter order differs from record constructor");
        return fields;
    }

    Wire compositeWire(MethodCallExpr call, SourceIndex.Source source) {
        call = call.clone();
        for (int i = 0; i < call.getArguments().size(); i++) {
            Expression argument = call.getArgument(i);
            while (argument instanceof CastExpr || argument instanceof EnclosedExpr)
                argument = argument instanceof CastExpr cast
                        ? cast.getExpression()
                        : argument.asEnclosedExpr().getInner();
            call.setArgument(i, argument);
        }
        var arguments = call.getArguments();
        if (arguments.isEmpty() || arguments.size() % 2 != 1) throw new Unsupported("Invalid composite codec arity");
        Expression factory = arguments.get(arguments.size() - 1);
        String owner;
        if (factory instanceof MethodReferenceExpr reference)
            owner = index.resolve(reference.getScope().toString(), source);
        else if (factory instanceof LambdaExpr) owner = source.name();
        else throw new Unsupported("Composite codec has no constructor function");
        List<Field> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < arguments.size() - 1; i += 2) {
            Wire wire = analyzer.codec(arguments.get(i), source);
            Expression getter = arguments.get(i + 1);
            String name;
            if (getter instanceof MethodReferenceExpr reference) name = reference.getIdentifier();
            else if (factory instanceof LambdaExpr lambda
                    && lambda.getParameters().size() == (arguments.size() - 1) / 2)
                name = lambda.getParameter(i / 2).getNameAsString();
            else if (getter instanceof LambdaExpr lambda
                    && lambda.getBody() instanceof ExpressionStmt body
                    && body.getExpression() instanceof FieldAccessExpr field) name = field.getNameAsString();
            else name = "field" + i / 2;
            if (name.startsWith("get") && name.length() > 3 && Character.isUpperCase(name.charAt(3)))
                name = Character.toLowerCase(name.charAt(3)) + name.substring(4);
            if (!names.add(name)) {
                name += "_" + i / 2;
                names.add(name);
            }
            String originalType;
            try {
                originalType = declaredType(analyzer.getterField(getter, index.source(owner)), index.source(owner));
            } catch (Unsupported ignored) {
                originalType = wire.type();
            }
            fields.add(new Field(name, originalType, wire, wire));
        }
        String generated;
        try {
            generated = index.generated(owner);
        } catch (Unsupported missingExternal) {
            generated = "org.stackanvil.packetforge.protocol.type.external." + owner;
        }
        String modelKey = analyzer.codecVariants.getOrDefault(owner, owner);
        if (!modelKey.equals(owner)) generated += "_" + modelKey.substring(owner.length() + 1);
        try {
            var declaration = index.source(owner).declaration();
            boolean generic = declaration instanceof ClassOrInterfaceDeclaration c
                            && !c.getTypeParameters().isEmpty()
                    || declaration instanceof RecordDeclaration r
                            && !r.getTypeParameters().isEmpty();
            if (generic) {
                String suffix = Integer.toUnsignedString(
                        fields.stream().map(Field::identity).toList().toString().hashCode());
                modelKey += "#" + suffix;
                generated += "_" + suffix;
            }
        } catch (Unsupported external) {
        }
        Model projection = new Model(
                modelKey,
                generated,
                List.copyOf(fields),
                List.of(),
                false,
                analyzer.constructors.recordGuards(owner, fields),
                null,
                factory.toString());
        Model existing = analyzer.models.get(modelKey);
        if (existing != null && !existing.fields().equals(projection.fields()))
            throw new Unsupported("Conflicting wire projections for " + owner);
        analyzer.models.putIfAbsent(modelKey, projection);
        return modelWire(analyzer.models.get(modelKey));
    }
}
