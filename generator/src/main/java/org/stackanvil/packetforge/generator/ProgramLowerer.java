package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Orchestrates imperative serialization lowering using shared types, projections and rewrites. */
final class ProgramLowerer {
    record Lowered(List<Field> fields, Program program) {}

    private record Normalized(BlockStmt decode, boolean constructorMode) {}

    private final ImperativeContext context;
    private final ImperativeTypes types;
    private final SourceIndex.Source source;
    private final Analyzer analyzer;

    ProgramLowerer(Analyzer analyzer, SourceIndex.Source source) {
        this(analyzer, source, analyzer.index.generated(source.name()));
    }

    ProgramLowerer(Analyzer analyzer, SourceIndex.Source source, String generatedName) {
        this.analyzer = analyzer;
        this.source = source;
        this.context = new ImperativeContext(analyzer, source, generatedName);
        this.types = new ImperativeTypes(context);
    }

    Lowered lower(Expression codec) {
        var methods = CodecMethods.resolve(codec, source);
        context.valueName = methods.value();
        return lowerBodies(
                methods.read().clone(),
                methods.write().clone(),
                methods.input(),
                methods.output(),
                methods.constructor());
    }

    Lowered lowerSerializer(MethodDeclaration reader, MethodDeclaration writer) {
        context.valueName = writer.getParameter(0).getNameAsString();
        return lowerBodies(
                reader.getBody().orElseThrow(() -> new Unsupported("Missing serializer reader body")),
                writer.getBody().orElseThrow(() -> new Unsupported("Missing serializer writer body")),
                reader.getParameter(0).getNameAsString(),
                writer.getParameter(1).getNameAsString(),
                false);
    }

    Lowered lowerBodies(BlockStmt decode, BlockStmt encode, String input, String output, boolean constructorMode) {
        decode = decode.clone();
        encode = encode.clone();
        var normalized = normalizeConstructor(decode, constructorMode);
        decode = normalized.decode();
        constructorMode = normalized.constructorMode();
        detectBoundedArrays(decode, input);
        types.collectTypes();
        types.registerLocals(decode, encode);
        Set<String> used = usedFields(decode, encode);
        inferFields(decode, input, used);
        if (constructorMode
                || source.declaration() instanceof RecordDeclaration
                        && !context.fields.isEmpty()
                        && context.fields.keySet().equals(context.originalTypes.keySet())) {
            var verified = symbolic(decode, encode, input, output, constructorMode);
            if (verified.isPresent()) return verified.get();
        }
        decode.accept(new ImperativeTranslator(context, types, input, false), null);
        encode.accept(new ImperativeTranslator(context, types, output, true), null);
        renameBuffer(decode, input, "input");
        renameBuffer(encode, output, "output");
        if (!context.reads.equals(context.writes) || context.reads.isEmpty())
            throw new Unsupported(
                    "Imperative reader/writer wire operations differ: " + context.reads + " / " + context.writes);
        try {
            var bodies = new NormalizedFlow(List.copyOf(context.fields.keySet()), context.helperCode.values())
                    .lower(decode, encode);
            var layout = layout();
            return new Lowered(layout, program(layout, bodies, constructorMode));
        } catch (SymbolicExecution.OutsideSubset | JavaFlow.OutsideSubset problem) {
            throw new Unsupported("Cannot verify serialization flow for " + context.source.name());
        }
    }

    private Optional<Lowered> symbolic(
            BlockStmt decode, BlockStmt encode, String input, String output, boolean constructorMode) {
        var adapter = new MinecraftBufferAdapter(context, types);
        return JavaFlow.parse(
                        adapter,
                        decode,
                        encode,
                        input,
                        output,
                        context.valueName,
                        constructorMode ? List.of() : List.copyOf(context.fields.keySet()))
                .flatMap(flow -> {
                    JavaFlowEmitter.Bodies bodies;
                    try {
                        bodies = JavaFlowEmitter.emit(flow, adapter::binding, context.generatedName);
                    } catch (SymbolicExecution.OutsideSubset ignored) {
                        return Optional.empty();
                    }
                    adapter.collectOperations(context.reads);
                    if (context.reads.isEmpty()) throw new Unsupported("No wire operations");
                    var layout = layout();
                    return Optional.of(new Lowered(layout, program(layout, bodies, constructorMode)));
                });
    }

    private Normalized normalizeConstructor(BlockStmt decode, boolean constructorMode) {
        if (decode.findAll(ExplicitConstructorInvocationStmt.class).isEmpty())
            return new Normalized(decode, constructorMode);
        if (decode.getStatements().size() != 1
                || !(decode.getStatement(0) instanceof ExplicitConstructorInvocationStmt invocation)
                || !invocation.isThis())
            throw new Unsupported("Imperative constructor delegates with extra statements");
        var block = new BlockStmt()
                .addStatement(new ReturnStmt(new ObjectCreationExpr(
                        null,
                        StaticJavaParser.parseClassOrInterfaceType(source.name()),
                        new NodeList<>(invocation.getArguments().stream()
                                .map(Expression::clone)
                                .toList()))));
        return new Normalized(block, false);
    }

    private void detectBoundedArrays(BlockStmt decode, String input) {
        for (var loop : decode.findAll(ForStmt.class)) {
            if (!(loop.getCompare().orElse(null) instanceof BinaryExpr compare)
                    || compare.getOperator() != BinaryExpr.Operator.LESS
                    || !(compare.getRight() instanceof NameExpr count)
                    || !(loop.getBody() instanceof BlockStmt body)
                    || body.getStatements().isEmpty()
                    || !body.findAll(IfStmt.class).isEmpty()
                    || !body.findAll(BreakStmt.class).isEmpty()
                    || !body.findAll(ContinueStmt.class).isEmpty()
                    || !body.findAll(ReturnStmt.class).isEmpty()) continue;
            if (!(compare.getLeft() instanceof NameExpr induction)
                    || loop.getInitialization().size() != 1
                    || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr initial)
                    || initial.getVariables().size() != 1
                    || !initial.getVariable(0).getNameAsString().equals(induction.getNameAsString())
                    || !initial.getVariable(0)
                            .getInitializer()
                            .map(Object::toString)
                            .orElse("")
                            .equals("0")
                    || loop.getUpdate().size() != 1
                    || !Set.of(induction + "++", "++" + induction)
                            .contains(loop.getUpdate().get(0).toString())
                    || body.findAll(AssignExpr.class).stream()
                            .anyMatch(a -> a.getTarget() instanceof NameExpr n
                                    && Set.of(induction.getNameAsString(), count.getNameAsString())
                                            .contains(n.getNameAsString()))) continue;
            if (!(body.getStatement(0) instanceof ExpressionStmt expression)
                    || !(expression.getExpression() instanceof VariableDeclarationExpr values)
                    || values.getVariables().size() != 1
                    || !(values.getVariable(0).getInitializer().orElse(null) instanceof MethodCallExpr read)
                    || !read.getScope().map(Object::toString).orElse("").equals(input)
                    || !Set.of("readVarLong", "readVarInt", "readByte", "readShort", "readInt", "readLong")
                            .contains(read.getNameAsString())) continue;
            context.boundedArrayCounts.add(count.getNameAsString());
        }
    }

    private Set<String> usedFields(BlockStmt decode, BlockStmt encode) {
        Set<String> used = new HashSet<>();
        for (var access : decode.findAll(FieldAccessExpr.class))
            if (access.getScope() instanceof ThisExpr) used.add(access.getNameAsString());
        for (var access : encode.findAll(FieldAccessExpr.class))
            if (access.getScope() instanceof ThisExpr
                    || access.getScope().toString().equals(context.valueName)) used.add(access.getNameAsString());
        for (var call : encode.findAll(MethodCallExpr.class))
            if (call.getScope().map(Object::toString).orElse("").equals(context.valueName)
                    && context.originalTypes.containsKey(call.getNameAsString())) used.add(call.getNameAsString());
        return used;
    }

    private void inferFields(BlockStmt decode, String input, Set<String> used) {
        for (var assignment : decode.findAll(AssignExpr.class))
            if (assignment.getTarget() instanceof FieldAccessExpr target && target.getScope() instanceof ThisExpr) {
                try {
                    context.fields.put(target.getNameAsString(), analyzer.read(assignment.getValue(), input, source));
                } catch (Unsupported ignored) {
                }
            }
        Map<String, Wire> inferred = new HashMap<>(context.fields);
        context.fields.clear();
        for (var entry : context.originalTypes.entrySet())
            if (used.contains(entry.getKey()))
                context.fields.put(
                        entry.getKey(),
                        inferred.containsKey(entry.getKey())
                                ? inferred.get(entry.getKey())
                                : types.valueType(entry.getValue()));
        if (!context.fields.keySet().containsAll(used)) throw new Unsupported("Imperative layout uses unknown fields");
    }

    private void renameBuffer(BlockStmt block, String original, String target) {
        if (original.equals(target)) return;
        for (var name : block.findAll(NameExpr.class))
            if (name.getNameAsString().equals(original)) name.setName(target);
    }

    private List<Field> layout() {
        return context.fields.entrySet().stream()
                .map(entry -> new Field(
                        entry.getKey(), context.originalTypes.get(entry.getKey()), entry.getValue(), entry.getValue()))
                .toList();
    }

    private Program program(List<Field> layout, JavaFlowEmitter.Bodies bodies, boolean constructorMode) {
        var decode = bodies.reader();
        BlockStmt programDecode = decode;
        if (constructorMode) {
            programDecode = new BlockStmt();
            for (var field : layout)
                programDecode.addStatement(JavaAst.localStatement(
                        field.read().type(),
                        ImperativeContext.local(field.name()),
                        defaultValue(field.read().type())));
            for (var statement : decode.getStatements()) programDecode.addStatement(statement.clone());
            var arguments = context.fields.keySet().stream()
                    .map(name -> (Expression) JavaAst.name(ImperativeContext.local(name)))
                    .toList();
            programDecode.addStatement(JavaAst.returnValue(JavaAst.object(
                    context.generatedName.substring(context.generatedName.lastIndexOf('.') + 1),
                    arguments.toArray(Expression[]::new))));
        }
        return new Program(
                programDecode, bodies.writer(), List.copyOf(context.reads), List.copyOf(context.helperCode.values()));
    }

    private static Expression defaultValue(String type) {
        return switch (type) {
            case "boolean" -> JavaAst.bool(false);
            case "byte", "short", "int" -> JavaAst.integer(0);
            case "long" -> JavaAst.longValue(0);
            case "float" -> new DoubleLiteralExpr("0f");
            case "double" -> new DoubleLiteralExpr("0d");
            default -> JavaAst.nullValue();
        };
    }
}
