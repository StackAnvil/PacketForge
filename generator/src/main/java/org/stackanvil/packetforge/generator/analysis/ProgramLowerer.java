package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.SymbolicExecution;
import org.stackanvil.packetforge.generator.minecraft.MinecraftNames;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Orchestrates imperative serialization lowering using shared types, projections and rewrites. */
final class ProgramLowerer {

    private final ImperativeContext context;
    private final ImperativeTypes types;
    private final SourceIndex.Source source;
    private final Analyzer analyzer;

    ProgramLowerer(Analyzer analyzer, SourceIndex.Source source) {
        this(analyzer, source, MinecraftNames.generated(source));
    }

    ProgramLowerer(Analyzer analyzer, SourceIndex.Source source, String generatedName) {
        this.analyzer = analyzer;
        this.source = source;
        this.context = new ImperativeContext(analyzer, source, generatedName);
        this.types = new ImperativeTypes(context);
    }

    /** Reuse the original method pair for projection only when symbolic analysis cannot model it. */
    ModelLayout extract(Expression codec, StringJoiner failures) {
        var methods = CodecMethods.resolve(codec, source);
        try {
            return analyzer.counted("layout.program", lower(methods));
        } catch (SourceIndex.InvalidLayout mismatch) {
            throw new SourceIndex.InvalidLayout(failures.add("imperative: " + mismatch.getMessage())
                    .add("projection: skipped after a proven wire mismatch")
                    .toString());
        } catch (Unsupported outside) {
            failures.add("imperative: " + outside.getMessage());
        }
        try {
            return analyzer.counted(
                    "layout.projection", ModelLayout.fields(new LinearWireProjection(analyzer).lower(methods, source)));
        } catch (Unsupported failure) {
            throw new Unsupported(
                    failures.add("projection: " + failure.getMessage()).toString());
        }
    }

    ModelLayout lower(Expression codec) {
        return lower(CodecMethods.resolve(codec, source));
    }

    ModelLayout lower(CodecMethods methods) {
        context.valueName = methods.value();
        return lowerBodies(methods.read(), methods.write(), methods.input(), methods.output(), methods.constructor());
    }

    ModelLayout lowerBodies(BlockStmt decode, BlockStmt encode, String input, String output, boolean constructorMode) {
        decode = decode.clone();
        encode = encode.clone();
        if (decode.findFirst(ExplicitConstructorInvocationStmt.class).isPresent()) {
            if (decode.getStatements().size() != 1
                    || !(decode.getStatement(0) instanceof ExplicitConstructorInvocationStmt call)
                    || !call.isThis()) throw new Unsupported("Imperative constructor delegates with extra statements");
            decode = JavaAst.block(JavaAst.returnValue(
                    JavaAst.object(source.name(), call.getArguments().toArray(Expression[]::new))));
            constructorMode = false;
        }
        detectBoundedArrays(decode, input);
        types.collectTypes();
        types.registerLocals(decode, encode);
        Set<String> used = usedFields(decode, encode);
        inferFields(decode, input, used);
        try {
            new MinecraftJavaAdapter(context, types, input, false).prepare(decode);
            new MinecraftJavaAdapter(context, types, output, true).prepare(encode);
            new FlowAnalyzer(List.copyOf(context.fields.keySet()), context.bindings).verify(decode, encode);
            if (context.bindings.operations.isEmpty()) throw new Unsupported("No wire operations");
            var layout = layout();
            if (constructorMode) finishConstructor(decode, layout);
            var program = new Program(
                    decode,
                    encode,
                    List.copyOf(context.bindings.operations),
                    List.copyOf(context.bindings.helpers.values()));
            return ModelLayout.program(layout, program);
        } catch (SymbolicExecution.OutsideSubset problem) {
            throw new Unsupported("Cannot verify serialization flow for " + context.source.name());
        }
    }

    private static final AstPattern ELEMENT_READ = AstPattern.statement("$Type $element = $input.$read();");
    private static final Set<String> ELEMENT_READS =
            Set.of("readVarLong", "readVarInt", "readByte", "readShort", "readInt", "readLong");

    private void detectBoundedArrays(BlockStmt decode, String input) {
        for (var loop : decode.findAll(ForStmt.class)) {
            var match = SequenceFlow.counted(loop);
            if (match.isEmpty() || !(match.get().expression("limit") instanceof NameExpr count)) continue;
            var body = match.get().block("body");
            if (body.isEmpty()
                    || body.findFirst(IfStmt.class).isPresent()
                    || body.findFirst(BreakStmt.class).isPresent()
                    || body.findFirst(ContinueStmt.class).isPresent()
                    || body.findFirst(ReturnStmt.class).isPresent()) continue;
            var element = ELEMENT_READ.match(
                    body.getStatement(0), AstPattern.bindings().withName("input", input));
            if (element.isPresent() && ELEMENT_READS.contains(element.get().name("read")))
                context.boundedArrayCounts.add(count.getNameAsString());
        }
    }

    private Set<String> usedFields(BlockStmt decode, BlockStmt encode) {
        Set<String> used = new HashSet<>();
        for (var access : decode.findAll(FieldAccessExpr.class))
            if (access.getScope() instanceof ThisExpr) used.add(access.getNameAsString());
        for (var access : encode.findAll(FieldAccessExpr.class))
            if (access.getScope() instanceof ThisExpr || AstPattern.named(access.getScope(), context.valueName))
                used.add(access.getNameAsString());
        for (var call : encode.findAll(MethodCallExpr.class))
            if (call.getScope().map(Object::toString).orElse("").equals(context.valueName)
                    && context.originalTypes.containsKey(call.getNameAsString())) used.add(call.getNameAsString());
        return used;
    }

    private void inferFields(BlockStmt decode, String input, Set<String> used) {
        for (var assignment : decode.findAll(AssignExpr.class))
            if (assignment.getTarget() instanceof FieldAccessExpr target && target.getScope() instanceof ThisExpr) {
                try {
                    context.fields.put(
                            target.getNameAsString(), analyzer.buffers.read(assignment.getValue(), input, source));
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

    private List<Field> layout() {
        return context.fields.entrySet().stream()
                .map(entry -> new Field(
                        entry.getKey(), context.originalTypes.get(entry.getKey()), entry.getValue(), entry.getValue()))
                .toList();
    }

    private void finishConstructor(BlockStmt decode, List<Field> layout) {
        var arguments = new ArrayList<Expression>();
        for (var field : layout) {
            String name = ImperativeContext.local(field.name()),
                    type = field.read().type();
            decode.addStatement(arguments.size(), JavaAst.localStatement(type, name, defaultValue(type)));
            arguments.add(JavaAst.name(name));
        }
        String name = context.generatedName.substring(context.generatedName.lastIndexOf('.') + 1);
        decode.addStatement(JavaAst.returnValue(JavaAst.object(name, arguments.toArray(Expression[]::new))));
    }

    private static Expression defaultValue(String type) {
        return switch (type) {
            case "boolean" -> JavaAst.bool(false);
            case "byte", "short", "int" -> JavaAst.integer(0);
            case "long" -> new LongLiteralExpr("0L");
            case "float" -> new DoubleLiteralExpr("0f");
            case "double" -> new DoubleLiteralExpr("0d");
            default -> new NullLiteralExpr();
        };
    }
}
