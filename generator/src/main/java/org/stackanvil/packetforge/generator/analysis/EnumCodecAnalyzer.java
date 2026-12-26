package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.analysis.Analyzer.shortText;
import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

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

/** Resolves enum IDs, ordinal codecs, constructor fields and matching switch mappings. */
record EnumCodecAnalyzer(Analyzer analyzer) {

    private static final AstPattern LOOKUP = AstPattern.statement("return $lookup.apply($id);");
    private static final AstPattern MAP = AstPattern.expression("ByIdMap.$kind($$field,$$values,$$fallback)");
    private static final AstPattern FIELD = AstPattern.expression("$value.$field");
    private static final AstPattern GETTER = AstPattern.statement("return this.$field;");

    Wire idMapper(MethodCallExpr call, SourceIndex.Source source) {
        String idField = idField(call.getArgument(1), source);
        Expression lookup = call.getArgument(0);
        if (lookup instanceof MethodReferenceExpr reference
                && analyzer.index
                        .resolve(reference.getScope().toString(), source)
                        .equals(source.name())) {
            var method = source.method(reference.getIdentifier(), 1);
            lookup = new NameExpr(LOOKUP.requireMethod(method, "Enum lookup transforms its ID", "id")
                    .name("lookup"));
        }
        if (!(lookup instanceof NameExpr byId)) throw new Unsupported("Enum ID lookup is not a local constant");
        var map = MAP.require(source.initializer(byId.getNameAsString()), AstPattern.bindings(), "Unknown enum ID map");
        String kind = map.name("kind");
        if (!Set.of("continuous", "sparse").contains(kind)
                || !idField(map.expression("field"), source).equals(idField)
                || !isEnumValues(map.expression("values"), source))
            throw new Unsupported("Enum ID lookup is not a matching continuous map");
        return mappedEnum(source, idField, kind.equals("sparse"), map.expression("fallback"));
    }

    Wire factory(String method, MethodCallExpr call, SourceIndex.Source source) {
        if ((call.getArguments().size() == 3
                        || method.equals("enumCodec") && call.getArguments().size() == 2)
                && call.getArgument(0) instanceof ClassExpr type) {
            var target = analyzer.index.source(type.getType().asString(), source);
            if (!(target.declaration() instanceof EnumDeclaration)) throw new Unsupported("Expected enum class");
            return mappedEnum(
                    target,
                    idField(call.getArgument(1), target),
                    method.equals("sparseEnumCodec"),
                    call.getArguments().size() == 3
                            ? call.getArgument(2)
                            : new FieldAccessExpr(new NameExpr("ByIdMap.OutOfBoundsStrategy"), "ZERO"));
        }
        throw new Unsupported("Unknown enum factory: " + shortText(call));
    }

    Expression constructorField(
            List<ConstructorDeclaration> constructors,
            List<Expression> arguments,
            String field,
            Set<ConstructorDeclaration> visited) {
        List<Expression> values = new ArrayList<>();
        for (var constructor : constructors) {
            if (constructor.getParameters().size() != arguments.size() || visited.contains(constructor)) continue;
            Set<ConstructorDeclaration> next = new HashSet<>(visited);
            next.add(constructor);
            Map<String, Expression> parameters = new HashMap<>();
            for (int i = 0; i < arguments.size(); i++)
                parameters.put(constructor.getParameter(i).getNameAsString(), arguments.get(i));
            for (var statement : constructor.getBody().getStatements()) {
                if (statement instanceof ExplicitConstructorInvocationStmt delegation && delegation.isThis())
                    values.add(constructorField(
                            constructors,
                            delegation.getArguments().stream()
                                    .map(e -> ObjectProjection.substitute(e, parameters))
                                    .toList(),
                            field,
                            next));
                if (statement instanceof ExpressionStmt expression
                        && expression.getExpression() instanceof AssignExpr assignment
                        && assignment.getTarget().toString().equals("this." + field)
                        && assignment.getOperator() == AssignExpr.Operator.ASSIGN)
                    values.add(ObjectProjection.substitute(assignment.getValue(), parameters));
            }
        }
        if (values.isEmpty() || values.stream().map(Object::toString).distinct().count() != 1)
            throw new Unsupported("Ambiguous enum constructor ID: " + field);
        return values.getFirst();
    }

    Wire switchCodec(MethodCallExpr call, Wire inner, SourceIndex.Source context) {
        var source = analyzer.index.source(call.getScope().orElseThrow().toString(), context);
        if (!(source.declaration() instanceof EnumDeclaration))
            throw new Unsupported("Read helper is not an enum mapping");
        var readers = source.declaration().getMethodsByName(call.getNameAsString());
        if (readers.size() != 1 || readers.getFirst().getParameters().size() != 1)
            throw new Unsupported("Ambiguous enum ID reader");
        var reader = readers.getFirst();
        SwitchExpr readSwitch = AstPattern.returned(reader, SwitchExpr.class);
        if (!readSwitch.getSelector().toString().equals(reader.getParameter(0).getNameAsString()))
            throw new Unsupported("Enum reader switches on another value");
        Map<String, String> ids = new HashMap<>();
        boolean rejectsUnknown = false;
        for (SwitchEntry entry : readSwitch.getEntries()) {
            if (entry.getLabels().isEmpty()) {
                rejectsUnknown = entry.getStatements().size() == 1 && entry.getStatement(0) instanceof ThrowStmt;
                continue;
            }
            if (entry.getLabels().size() != 1
                    || entry.getStatements().size() != 1
                    || !(entry.getStatement(0) instanceof ExpressionStmt value)
                    || !(value.getExpression() instanceof NameExpr name))
                throw new Unsupported("Complex enum ID reader");
            if (ids.put(
                            name.getNameAsString(),
                            analyzer.integer(entry.getLabels().get(0), source))
                    != null) throw new Unsupported("Enum has duplicate wire IDs");
        }
        Model enumeration = analyzer.model(source.name());
        if (!rejectsUnknown
                || !ids.keySet().equals(new HashSet<>(enumeration.constants()))
                || new HashSet<>(ids.values()).size() != ids.size())
            throw new Unsupported("Enum reader is not a one-to-one mapping");
        for (var method : source.declaration().getMethods()) {
            if (!method.getParameters().isEmpty() || !method.getTypeAsString().equals("int")) continue;
            SwitchExpr writeSwitch;
            try {
                writeSwitch = AstPattern.returned(method, SwitchExpr.class);
            } catch (Unsupported e) {
                continue;
            }
            if (!(writeSwitch.getSelector() instanceof ThisExpr)) continue;
            Map<String, String> encoded = new HashMap<>();
            for (SwitchEntry entry : writeSwitch.getEntries()) {
                if (entry.getLabels().size() != 1
                        || entry.getStatements().size() != 1
                        || !(entry.getLabels().get(0) instanceof NameExpr label)
                        || !(entry.getStatement(0) instanceof ExpressionStmt value))
                    throw new Unsupported("Complex enum ID writer");
                encoded.put(label.getNameAsString(), analyzer.integer(value.getExpression(), source));
            }
            if (encoded.equals(ids))
                return new Wire(
                        enumeration.generatedName(),
                        CodecAst.factory(
                                "enumIds",
                                CodecAst.values(enumeration.generatedName()),
                                CodecAst.ids(enumeration.constants().stream()
                                        .map(ids::get)
                                        .toList()),
                                inner.codec()),
                        "enumSwitch:" + source.name() + ":" + method.getNameAsString() + ":" + inner.shape());
        }
        throw new Unsupported("Cannot prove matching enum ID writer");
    }

    private Wire mappedEnum(SourceIndex.Source source, String idField, boolean sparse, Expression fallback) {
        String policy = fallback.toString();
        String defaultConstant = sparse ? enumConstant(fallback, source) : "";
        if (!sparse
                && !Set.of(
                                "ByIdMap.OutOfBoundsStrategy.ZERO",
                                "ByIdMap.OutOfBoundsStrategy.WRAP",
                                "ByIdMap.OutOfBoundsStrategy.CLAMP")
                        .contains(policy)) throw new Unsupported("Unknown enum ID fallback");
        var constructors = source.declaration().getConstructors();
        List<String> ids = new ArrayList<>();
        for (var constant : ((EnumDeclaration) source.declaration()).getEntries()) {
            ids.add(
                    idField.equals("$ordinal")
                            ? Integer.toString(ids.size())
                            : analyzer.integer(
                                    constructorField(constructors, constant.getArguments(), idField, new HashSet<>()),
                                    source));
        }
        if (!sparse
                && !ids.stream()
                        .map(Integer::parseInt)
                        .sorted()
                        .toList()
                        .equals(java.util.stream.IntStream.range(0, ids.size())
                                .boxed()
                                .toList())) throw new Unsupported("Enum IDs are not continuous");
        Model enumeration = analyzer.model(source.name());
        return new Wire(
                enumeration.generatedName(),
                CodecAst.factory(
                        sparse ? "enumIdsOrDefault" : "enumIds",
                        CodecAst.values(enumeration.generatedName()),
                        CodecAst.ids(ids),
                        JavaAst.qualified("WireCodecs.VAR_INT"),
                        sparse
                                ? JavaAst.field(JavaAst.qualified(enumeration.generatedName()), defaultConstant)
                                : CodecAst.enumFallback(policy)),
                new WireShape.Reference(WireShape.Kind.ENUM, source.name()));
    }

    private boolean isEnumValues(Expression expression, SourceIndex.Source source) {
        if (expression.toString().equals("values()")) return true;
        if (expression instanceof MethodCallExpr array
                && array.getNameAsString().equals("toArray")
                && array.getScope().orElse(null) instanceof NameExpr list) {
            var initializer = source.findInitializer(list.getNameAsString()).orElse(null);
            return initializer instanceof MethodCallExpr call
                    && call.getScope().map(Object::toString).orElse("").equals("List")
                    && AstPattern.calls(call, "of", 1)
                    && call.getArgument(0).toString().equals("values()");
        }
        return false;
    }

    private String enumConstant(Expression expression, SourceIndex.Source source) {
        String name = expression.toString();
        if (source.declaration() instanceof EnumDeclaration e
                && e.getEntries().stream().anyMatch(c -> c.getNameAsString().equals(name))) return name;
        if (expression instanceof NameExpr) return enumConstant(source.initializer(name), source);
        throw new Unsupported("Enum default is not a constant: " + expression);
    }

    private String idField(Expression expression, SourceIndex.Source source) {
        if (expression instanceof MethodReferenceExpr reference
                && reference.getScope().toString().equals("Enum")
                && reference.getIdentifier().equals("ordinal")) return "$ordinal";
        String field;
        if (expression instanceof MethodReferenceExpr reference
                && analyzer.index
                        .resolve(reference.getScope().toString(), source)
                        .equals(source.name()))
            field = GETTER.requireMethod(
                            source.method(reference.getIdentifier(), 0), "Enum ID accessor transforms its field")
                    .name("field");
        else
            field = FIELD.matchLambda(expression, "value")
                    .orElseThrow(() -> new Unsupported("Unknown enum ID accessor"))
                    .name("field");
        var declaration = source.declaration()
                .getFieldByName(field)
                .orElseThrow(() -> new Unsupported("Missing enum ID field: " + field));
        if (!declaration.isFinal()
                || !declaration.getVariable(0).getTypeAsString().equals("int"))
            throw new Unsupported("Enum ID is not a final integer");
        return field;
    }
}
