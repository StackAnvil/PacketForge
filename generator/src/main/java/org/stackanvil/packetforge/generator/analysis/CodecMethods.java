package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.List;
import java.util.Set;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/**
 * The two operations of a stream codec, in wire order regardless of declaration order.
 * Only direct members count. A nested codec can have its own decode and encode methods.
 * The bodies belong to the source tree. Clone them before rewriting statements.
 */
record CodecMethods(BlockStmt read, BlockStmt write, String input, String output, String value, boolean constructor) {

    /** Reuse reader captures in the writer, including enum types and factory names. */
    AstPattern.Bindings verify(AstPattern reader, AstPattern writer, String layout) {
        var captures =
                reader.require(read, AstPattern.bindings().withName("input", input), "Unknown " + layout + " reader");
        return writer.require(write, captures.withName("output", output), "Mismatched " + layout + " writer");
    }

    /** Resolve a packet's own instance writer and its constructor or static reader. */
    static CodecMethods member(Expression codec, SourceIndex.Source source, SourceIndex index) {
        if (!(codec instanceof MethodCallExpr call)
                || !Set.of("codec", "ofMember").contains(call.getNameAsString())
                || !accepts(call)) throw new Unsupported("Expected packet codec references");
        for (var argument : call.getArguments())
            if (!index.resolve(argument.asMethodReferenceExpr().getScope().toString(), source)
                    .equals(source.name())) throw new Unsupported("Packet codec refers to a different owner");
        var reader =
                bufferMethod(source, call.getArgument(1).asMethodReferenceExpr().getIdentifier(), 1);
        var writer =
                bufferMethod(source, call.getArgument(0).asMethodReferenceExpr().getIdentifier(), 1);
        if (!(writer instanceof MethodDeclaration method)
                || method.isStatic()
                || reader instanceof MethodDeclaration factory && !factory.isStatic())
            throw new Unsupported("Expected an instance writer and constructor or static reader");
        return pair(reader, writer);
    }

    static boolean accepts(Expression codec) {
        return codec instanceof ObjectCreationExpr anonymous
                        && anonymous.getAnonymousClassBody().isPresent()
                || codec instanceof MethodCallExpr call
                        && Set.of("codec", "ofMember", "of").contains(call.getNameAsString())
                        && call.getArguments().size() == 2
                        && call.getArgument(0) instanceof MethodReferenceExpr
                        && call.getArgument(1) instanceof MethodReferenceExpr;
    }

    /** Both the imperative and linear analyzers must inspect the same reader and writer. */
    static CodecMethods resolve(Expression codec, SourceIndex.Source source) {
        if (!accepts(codec)) throw new Unsupported("Expected an anonymous codec or a pair of method references");
        if (codec instanceof ObjectCreationExpr anonymous) return of(anonymous);
        var call = codec.asMethodCallExpr();
        String writer = call.getArgument(0).asMethodReferenceExpr().getIdentifier();
        String reader = call.getArgument(1).asMethodReferenceExpr().getIdentifier();
        return pair(bufferMethod(source, reader, 1), bufferMethod(source, writer, 2));
    }

    static boolean buffer(String name) {
        return Set.of("ByteBuf", "FriendlyByteBuf", "RegistryFriendlyByteBuf").contains(name);
    }

    static CallableDeclaration<?> bufferMethod(SourceIndex.Source source, String name, int maxParameters) {
        List<? extends CallableDeclaration<?>> methods = name.equals("new")
                ? source.declaration().getConstructors()
                : source.declaration().getMethodsByName(name);
        var candidates = methods.stream()
                .filter(m -> !m.getParameters().isEmpty()
                        && m.getParameters().size() <= maxParameters
                        && buffer(m.getParameter(0).getTypeAsString()))
                .toList();
        if (candidates.size() != 1) throw new Unsupported("Expected one buffer method " + source.name() + "." + name);
        return candidates.getFirst();
    }

    private static CodecMethods pair(CallableDeclaration<?> reader, CallableDeclaration<?> writer) {
        return new CodecMethods(
                body(reader),
                body(writer),
                reader.getParameter(0).getNameAsString(),
                writer.getParameter(0).getNameAsString(),
                writer.getParameters().size() == 2 ? writer.getParameter(1).getNameAsString() : "value",
                reader instanceof ConstructorDeclaration);
    }

    private static BlockStmt body(CallableDeclaration<?> method) {
        if (method instanceof ConstructorDeclaration constructor) return constructor.getBody();
        return ((MethodDeclaration) method).getBody().orElseThrow(() -> new Unsupported("Missing codec method body"));
    }

    static CodecMethods of(ObjectCreationExpr codec) {
        return pair(operation(codec, "decode", 1), operation(codec, "encode", 2));
    }

    static MethodDeclaration operation(ObjectCreationExpr codec, String name, int arity) {
        var matches =
                codec.getAnonymousClassBody().orElseThrow(() -> new Unsupported("Expected anonymous codec")).stream()
                        .filter(MethodDeclaration.class::isInstance)
                        .map(MethodDeclaration.class::cast)
                        .filter(m -> m.getNameAsString().equals(name))
                        .toList();
        if (matches.size() != 1 || matches.getFirst().getParameters().size() != arity)
            throw new Unsupported("Expected one codec method " + name + " with " + arity + " parameters");
        return matches.getFirst();
    }

    /** Normalize FriendlyByteBuf.readX(buffer, limits...) to input.readX(limits...) after checking the inverse. */
    MethodCallExpr bufferRead() {
        if (read.getStatements().size() != 1
                || !(read.getStatement(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof MethodCallExpr call)
                || call.getScope()
                        .filter(new NameExpr("FriendlyByteBuf")::equals)
                        .isEmpty()
                || !call.getNameAsString().startsWith("read")
                || call.getArguments().isEmpty()
                || !call.getArgument(0).equals(new NameExpr(input)))
            throw new Unsupported("Expected a static buffer read");
        var inverse = new MethodCallExpr(
                        new NameExpr("FriendlyByteBuf"),
                        "write" + call.getNameAsString().substring(4))
                .addArgument(new NameExpr(output))
                .addArgument(new NameExpr(value));
        if (write.getStatements().size() != 1 || !write.getStatement(0).equals(new ExpressionStmt(inverse)))
            throw new Unsupported("Static buffer writer does not match " + call.getNameAsString());
        var operation = call.clone().setScope(new NameExpr("input"));
        operation.getArguments().remove(0);
        return operation;
    }

    private static final AstPattern DECODE = AstPattern.statement("return $$codec.decode($in);");
    private static final AstPattern CAST_DECODE = AstPattern.statement("return ($Type) $$codec.decode($in);");
    private static final AstPattern ENCODE = AstPattern.statement("$$codec.encode($out, $value);");

    /** Capture only the receiver. The caller must resolve it or check it against the expected delegate. */
    Expression decoder(Statement statement) {
        var parameters = AstPattern.bindings().withName("in", input);
        return AstPattern.first(statement, parameters, DECODE, CAST_DECODE)
                .orElseThrow(() -> new Unsupported("Expected a single forwarding call to decode"))
                .expression("codec");
    }

    Expression encoder(Statement statement) {
        var parameters = AstPattern.bindings().withName("out", output).withName("value", value);
        return ENCODE.require(statement, parameters, "Expected a single forwarding call to encode")
                .expression("codec");
    }
}
