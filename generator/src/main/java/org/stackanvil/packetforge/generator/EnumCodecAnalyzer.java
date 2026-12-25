package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Resolves enum IDs, ordinal codecs, constructor fields and matching switch mappings. */
final class EnumCodecAnalyzer {
    private final Analyzer analyzer;

    EnumCodecAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    Wire idMapper(MethodCallExpr call, SourceIndex.Source source) {
        String idField = idField(call.getArgument(1), source);
        Expression lookup = call.getArgument(0);
        if (lookup instanceof MethodReferenceExpr reference
                && analyzer.index
                        .resolve(reference.getScope().toString(), source)
                        .equals(source.name())) {
            var methods = source.declaration().getMethodsByName(reference.getIdentifier());
            if (methods.size() == 1
                    && methods.getFirst().getParameters().size() == 1
                    && methods.getFirst().getBody().isPresent()) {
                var body = methods.getFirst().getBody().get();
                if (body.getStatements().size() == 1
                        && body.getStatement(0) instanceof ReturnStmt returned
                        && returned.getExpression().orElse(null) instanceof MethodCallExpr delegated
                        && delegated.getNameAsString().equals("apply")
                        && delegated.getArguments().size() == 1
                        && delegated
                                .getArgument(0)
                                .toString()
                                .equals(methods.getFirst().getParameter(0).getNameAsString()))
                    lookup = delegated.getScope().orElseThrow();
            }
        }
        if (!(lookup instanceof NameExpr byId)) throw new Unsupported("Enum ID lookup is not a local constant");
        Expression initializer = source.initializer(byId.getNameAsString());
        if (!(initializer instanceof MethodCallExpr continuous)
                || !continuous.getScope().map(Object::toString).orElse("").equals("ByIdMap")
                || !Set.of("continuous", "sparse").contains(continuous.getNameAsString())
                || continuous.getArguments().size() != 3
                || !idField(continuous.getArgument(0), source).equals(idField)
                || !isEnumValues(continuous.getArgument(1), source))
            throw new Unsupported("Enum ID lookup is not a matching continuous map");
        return mappedEnum(source, idField, continuous.getNameAsString().equals("sparse"), continuous.getArgument(2));
    }

    Wire factory(String method, MethodCallExpr call, SourceIndex.Source source) {
        if ((call.getArguments().size() == 3
                        || method.equals("enumCodec") && call.getArguments().size() == 2)
                && call.getArgument(0) instanceof ClassExpr type) {
            var target =
                    analyzer.index.source(analyzer.index.resolve(type.getType().asString(), source));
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
        var source = analyzer.index.source(
                analyzer.index.resolve(call.getScope().orElseThrow().toString(), context));
        if (!(source.declaration() instanceof EnumDeclaration))
            throw new Unsupported("Read helper is not an enum mapping");
        var readers = source.declaration().getMethodsByName(call.getNameAsString());
        if (readers.size() != 1 || readers.getFirst().getParameters().size() != 1)
            throw new Unsupported("Ambiguous enum ID reader");
        var reader = readers.getFirst();
        SwitchExpr readSwitch = returnedSwitch(reader);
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
                writeSwitch = returnedSwitch(method);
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
                        "WireCodecs.enumIds("
                                + enumeration.generatedName()
                                + ".values(), new int[]{"
                                + String.join(
                                        ", ",
                                        enumeration.constants().stream()
                                                .map(ids::get)
                                                .toList())
                                + "}, "
                                + inner.codec()
                                + ")",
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
        var constructors = source.declaration().getMembers().stream()
                .filter(m -> m instanceof ConstructorDeclaration)
                .map(m -> (ConstructorDeclaration) m)
                .toList();
        if (idField.equals("$ordinal")) {
            Model enumeration = analyzer.model(source.name());
            return new Wire(
                    enumeration.generatedName(),
                    "WireCodecs.enumIds("
                            + enumeration.generatedName()
                            + ".values(), new int[]{"
                            + String.join(
                                    ", ",
                                    java.util.stream.IntStream.range(
                                                    0, enumeration.constants().size())
                                            .mapToObj(Integer::toString)
                                            .toList())
                            + "}, WireCodecs.VAR_INT, WireCodecs.EnumFallback."
                            + policy.substring(policy.lastIndexOf('.') + 1)
                            + ")",
                    "enum:" + source.name());
        }
        List<String> ids = new ArrayList<>();
        for (var constant : ((EnumDeclaration) source.declaration()).getEntries())
            ids.add(analyzer.integer(
                    constructorField(constructors, constant.getArguments(), idField, new HashSet<>()), source));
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
                "WireCodecs."
                        + (sparse ? "enumIdsOrDefault" : "enumIds")
                        + "("
                        + enumeration.generatedName()
                        + ".values(), new int[]{"
                        + String.join(", ", ids)
                        + "}, WireCodecs.VAR_INT, "
                        + (sparse
                                ? enumeration.generatedName() + "." + defaultConstant
                                : "WireCodecs.EnumFallback." + policy.substring(policy.lastIndexOf('.') + 1))
                        + ")",
                "enum:" + source.name());
    }

    private boolean isEnumValues(Expression expression, SourceIndex.Source source) {
        if (expression.toString().equals("values()")) return true;
        if (expression instanceof MethodCallExpr array
                && array.getNameAsString().equals("toArray")
                && array.getScope().orElse(null) instanceof NameExpr list) {
            var initializer = source.findInitializer(list.getNameAsString()).orElse(null);
            return initializer instanceof MethodCallExpr call
                    && call.getScope().map(Object::toString).orElse("").equals("List")
                    && call.getNameAsString().equals("of")
                    && call.getArguments().size() == 1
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
        Expression value;
        String receiver;
        if (expression instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 1
                && lambda.getBody() instanceof ExpressionStmt body) {
            value = body.getExpression();
            receiver = lambda.getParameter(0).getNameAsString();
        } else if (expression instanceof MethodReferenceExpr reference
                && analyzer.index
                        .resolve(reference.getScope().toString(), source)
                        .equals(source.name())) {
            var methods = source.declaration().getMethodsByName(reference.getIdentifier());
            if (methods.size() != 1 || !methods.getFirst().getParameters().isEmpty())
                throw new Unsupported("Ambiguous enum ID accessor");
            var body = methods.getFirst().getBody().orElseThrow();
            if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt returned))
                throw new Unsupported("Enum ID accessor is not a direct field");
            value = returned.getExpression().orElseThrow();
            receiver = "this";
        } else throw new Unsupported("Unknown enum ID accessor");
        if (!(value instanceof FieldAccessExpr field)
                || !field.getScope().toString().equals(receiver))
            throw new Unsupported("Enum ID accessor transforms its field");
        var declaration =
                source.declaration().getFieldByName(field.getNameAsString()).orElseThrow();
        if (!declaration.isFinal()
                || !declaration.getVariable(0).getTypeAsString().equals("int"))
            throw new Unsupported("Enum ID is not a final integer");
        return field.getNameAsString();
    }

    private static SwitchExpr returnedSwitch(MethodDeclaration method) {
        var body = method.getBody().orElseThrow(() -> new Unsupported("Method has no body"));
        if (body.getStatements().size() != 1
                || !(body.getStatement(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof SwitchExpr expression))
            throw new Unsupported("Method is not a direct switch expression");
        return expression;
    }
}
