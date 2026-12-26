package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.Statement;
import java.util.List;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.Field;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.schema.Wires;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.AstPattern.Bindings;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Recognizes command node flags, registry payloads, and the two graph validation passes. */
final class CommandPacketAnalyzer {
    record Lowered(List<Field> fields, List<Statement> validations) {}

    private static final AstPattern PACKET_CODEC = AstPattern.expression("""
            StreamCodec.composite(
                $entryCodec.apply(ByteBufCodecs.list()), $first -> $first.entries,
                ByteBufCodecs.VAR_INT, $second -> $second.rootIndex, $Packet::new)
            """);
    private static final AstPattern ENTRY_CODEC = AstPattern.expression("""
            StreamCodec.of(($output, $value) -> $value.write($output), $Packet::$reader)
            """);
    private static final AstPattern NODE_READER = AstPattern.statement("""
            {
                byte $flags = $input.readByte();
                int[] $children = $input.readVarIntArray();
                int $redirect = ($flags & 8) != 0 ? $input.readVarInt() : 0;
                $Stub $stub = $readStub($input, $flags);
                return new $Entry($stub, $flags, $redirect, $children);
            }
            """);
    private static final AstPattern NODE_WRITER = AstPattern.statement("""
            {
                $output.writeByte(this.flags);
                $output.writeVarIntArray(this.children);
                if ((this.flags & 8) != 0) $output.writeVarInt(this.redirect);
                if (this.stub != null) this.stub.write($output);
            }
            """);
    private static final AstPattern STUB_READER = AstPattern.statement("""
            {
                int $type = $flags & 3;
                if ($type == 2) {
                    String $name = $input.readUtf();
                    int $id = $input.readVarInt();
                    $Info $info = BuiltInRegistries.COMMAND_ARGUMENT_TYPE.byId($id);
                    if ($info == null) return null;
                    $Template $argument = $info.deserializeFromNetwork($input);
                    $Identifier $suggestion = ($flags & 16) != 0 ? $input.readIdentifier() : null;
                    return new $Argument($name, $argument, $suggestion);
                } else if ($type == 1) {
                    String $literal = $input.readUtf();
                    return new $Literal($literal);
                } else return null;
            }
            """);
    private static final AstPattern ARGUMENT_WRITER = AstPattern.statement("""
            {
                $output.writeUtf(this.id);
                $serialize($output, this.argumentType);
                if (this.suggestionId != null) $output.writeIdentifier(this.suggestionId);
            }
            """);
    private static final AstPattern SELECT_SERIALIZER = AstPattern.statement("""
            { $serialize($output, $value.type(), $value); }
            """);
    private static final AstPattern WRITE_SERIALIZER = AstPattern.statement("""
            {
                $output.writeVarInt(BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getId($info));
                $info.serializeToNetwork((T) $value, $output);
            }
            """);
    private static final AstPattern LITERAL_WRITER = AstPattern.statement("""
            { $output.writeUtf(this.id); }
            """);
    private static final AstPattern PACKET_CONSTRUCTOR = AstPattern.statement("""
            {
                this.entries = $entries;
                this.rootIndex = $root;
                $validate(this.entries);
            }
            """);
    private static final AstPattern VALIDATION_PASSES = AstPattern.statement("""
            {
                $validate($entries, $Entry::$build);
                $validate($entries, $Entry::$resolve);
            }
            """);
    private static final AstPattern REDIRECT_DEPENDENCIES = AstPattern.statement("""
            { return (this.flags & 8) != 0 ? !$pending.contains(this.redirect) : true; }
            """);
    private static final AstPattern CHILD_DEPENDENCIES = AstPattern.statement("""
            {
                for (int $child : this.children) if ($pending.contains($child)) return false;
                return true;
            }
            """);
    private static final AstPattern GRAPH_ELIMINATION = AstPattern.statement("""
            {
                $Set $pending = new IntOpenHashSet(IntSets.fromTo(0, $entries.size()));
                while (!$pending.isEmpty()) {
                    boolean $worked = $pending.removeIf($index -> $predicate.test($entries.get($index), $pending));
                    if (!$worked) throw new IllegalStateException("Server sent an impossible command tree");
                }
            }
            """);

    private final Analyzer analyzer;

    CommandPacketAnalyzer(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    record Layout(SourceIndex.Source entry, String stubReader, boolean registryBacked) {}

    private static final AstPattern REGISTRY_VIEW = AstPattern.expression(
            "$raw.mapStream($s -> new RegistryFriendlyByteBuf($s.unwrap(), RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)))");

    static boolean accepts(Expression codec, SourceIndex.Source source) {
        // Keep the command graph checks mandatory if a version changes the packet declaration.
        if (source.name().equals("net.minecraft.network.protocol.game.ClientboundCommandsPacket")) return true;
        var mapped = REGISTRY_VIEW.match(codec);
        if (mapped.isPresent())
            codec = source.findInitializer(mapped.get().name("raw")).orElse(null);
        return PACKET_CODEC.match(codec).isPresent();
    }

    Lowered lower(Expression codec, SourceIndex.Source source) {
        var layout = inspect(codec, source);
        if (!layout.registryBacked()) return legacyNodes(layout.entry(), new CommandArgumentAnalyzer(analyzer).table());
        return registryNodes(layout.entry(), source.method(layout.stubReader(), 2), source);
    }

    Layout inspect(Expression codec, SourceIndex.Source source) {
        var mapped = REGISTRY_VIEW.match(codec);
        if (mapped.isPresent()) codec = source.initializer(mapped.get().name("raw"));
        var packet = PACKET_CODEC.require(codec, AstPattern.bindings(), "Unknown command packet composite layout");
        requireOwner(packet, "Packet", source, source.name());
        var initializer = source.initializer(packet.name("entryCodec"));
        var pair = ENTRY_CODEC.require(initializer, AstPattern.bindings(), "Unknown command entry codec");
        requireOwner(pair, "Packet", source, source.name());
        var reader = source.method(pair.name("reader"), 1);
        var header = NODE_READER.require(
                reader.getBody().orElseThrow(),
                parameters(reader, "input"),
                "Unknown command node header or flag layout");
        var entry = capturedSource(header, "Entry", source);
        requireWireRecord(entry, List.of("stub", "flags", "redirect", "children"));
        var writer = entry.method("write", 1);
        NODE_WRITER.require(
                writer.getBody().orElseThrow(),
                parameters(writer, "output"),
                "Command node writer differs from its reader");
        if (mapped.isEmpty()) verifyStubs(source, header.name("readStub"));
        verifyValidation(source, entry);
        return new Layout(entry, header.name("readStub"), mapped.isPresent());
    }

    private Lowered legacyNodes(SourceIndex.Source entry, Wire table) {
        String name = table.kind().reference(WireShape.Kind.DISPATCH);
        Wire entries = new Wire(
                "java.util.List<org.stackanvil.packetforge.commons.CommandNode>",
                CodecAst.factory(
                        "list",
                        JavaAst.staticCall("CommandTreeCodecs", "node", CodecAst.tableMethod(name, "_payloads")),
                        CodecAst.unbounded()),
                "command-nodes<" + table.shape() + ">");
        return nodes(entry, entries);
    }

    private Lowered nodes(SourceIndex.Source entry, Wire entries) {
        Wire root = new Wire("int", JavaAst.qualified("WireCodecs.VAR_INT"), "VAR_INT");
        return new Lowered(
                List.of(
                        new Field("entries", "List<" + entry.name() + ">", entries, entries),
                        new Field("rootIndex", "int", root, root)),
                List.of(JavaAst.expressionStatement(
                        JavaAst.staticCall("CommandTreeCodecs", "validate", JavaAst.name("entries")))));
    }

    // The branch flags define each stub's role. Follow the selected codecs instead of guessing class names.
    private Lowered registryNodes(SourceIndex.Source entry, MethodDeclaration reader, SourceIndex.Source source) {
        var stubs = AstPattern.statement("""
        {
            int $type = $flags & 3;
            if ($type == 2) {
                StreamCodec<RegistryFriendlyByteBuf, ? extends $Stub> $codec = ($flags & 16) != 0
                    ? $$suggested
                    : $$plain;
                return $codec.decode($input);
            } else {
                return $type == 1 ? $$literal.decode($input) : null;
            }
        }
        """)
                .require(
                        reader.getBody().orElseThrow(),
                        parameters(reader, "input", "flags"),
                        "Unknown registry-backed command stub");
        if (!reader.getType().isClassOrInterfaceType()
                || !stubs.type("Stub").isClassOrInterfaceType()
                || !analyzer.index
                        .resolve(stubs.type("Stub").asClassOrInterfaceType().getNameWithScope(), source)
                        .equals(analyzer.index.resolve(
                                reader.getType().asClassOrInterfaceType().getNameWithScope(), source)))
            throw new Unsupported("Command stub codec differs from the reader return type");
        stubFields(source, stubs.expression("literal"), List.of("id"));
        var plain = stubFields(source, stubs.expression("plain"), List.of("id", "argument"));
        var suggested =
                stubFields(source, stubs.expression("suggested"), List.of("id", "argument", "customSuggestion"));
        Wire arguments = plain.get(1).read(), suggestions = suggested.get(2).read();
        if (!arguments.equals(suggested.get(1).read())) throw new Unsupported("Command argument codecs disagree");
        requireRegistry(arguments, "COMMAND_ARGUMENT_TYPE");
        requireRegistry(suggestions, "COMMAND_SUGGESTION_TYPE");
        return nodes(
                entry,
                new Wire(
                        "java.util.List<org.stackanvil.packetforge.commons.CommandNode<" + arguments.type() + ","
                                + suggestions.type() + ">>",
                        CodecAst.factory(
                                "list",
                                JavaAst.staticCall("CommandTreeCodecs", "node", arguments.codec(), suggestions.codec()),
                                CodecAst.unbounded()),
                        "command-nodes<" + arguments.shape() + "," + suggestions.shape() + ">"));
    }

    private void requireRegistry(Wire wire, String registry) {
        var table = wire.kind().is(WireShape.Kind.DISPATCH)
                ? analyzer.dispatches.get(wire.kind().reference(WireShape.Kind.DISPATCH))
                : null;
        if (table == null || !table.registry().equals(registry))
            throw new Unsupported("Expected command registry " + registry);
    }

    private List<Field> stubFields(SourceIndex.Source source, Expression codec, List<String> fields) {
        if (!(codec instanceof FieldAccessExpr access)) throw new Unsupported("Expected a command stub codec field");
        var stub =
                analyzer.index.source(analyzer.index.resolve(access.getScope().toString(), source));
        requireWireRecord(stub, fields);
        var writer = stub.method("write", 1);
        AstPattern.statement("$codec.encode($output,this);")
                .require(
                        writer.getBody().orElseThrow(),
                        parameters(writer, "output").withName("codec", access.getNameAsString()),
                        "Unexpected command stub writer");
        var init = stub.initializer(access.getNameAsString());
        if (!ModelExtractor.isStreamFactory(init, "composite"))
            throw new Unsupported("Expected a composite command stub");
        var layout = analyzer.composite((MethodCallExpr) init, stub);
        if (!layout.getFirst().read().equals(Wires.string("32767")))
            throw new Unsupported("Expected a string id in the command stub");
        return layout;
    }

    private void verifyStubs(SourceIndex.Source source, String helper) {
        var reader = source.method(helper, 2);
        var stubs = STUB_READER.require(
                reader.getBody().orElseThrow(),
                parameters(reader, "input", "flags"),
                "Unknown command argument payload or suggestion layout");
        var argument = capturedSource(stubs, "Argument", source);
        requireWireRecord(argument, List.of("id", "argumentType", "suggestionId"));
        var writer = argument.method("write", 1);
        var written = ARGUMENT_WRITER.require(
                writer.getBody().orElseThrow(), parameters(writer, "output"), "Unknown command argument writer");
        verifyArgumentSerializer(argument, written.name("serialize"));
        var literal = capturedSource(stubs, "Literal", source);
        requireWireRecord(literal, List.of("id"));
        var literalWriter = literal.method("write", 1);
        LITERAL_WRITER.require(
                literalWriter.getBody().orElseThrow(),
                parameters(literalWriter, "output"),
                "Literal node writer has additional operations");
    }

    private void verifyArgumentSerializer(SourceIndex.Source source, String helper) {
        var selector = source.method(helper, 2);
        SELECT_SERIALIZER.require(
                selector.getBody().orElseThrow(),
                parameters(selector, "output", "value").withName("serialize", helper),
                "Argument serializer selection transforms its type");
        var network = source.method(helper, 3);
        WRITE_SERIALIZER.require(
                network.getBody().orElseThrow(),
                parameters(network, "output", "info", "value"),
                "Unknown command argument network writer");
    }

    private void verifyValidation(SourceIndex.Source source, SourceIndex.Source entry) {
        var constructors = source.declaration().getMembers().stream()
                .filter(member -> member instanceof ConstructorDeclaration constructor
                        && constructor.getParameters().size() == 2
                        && constructor.getParameter(0).getType().isClassOrInterfaceType()
                        && constructor
                                .getParameter(0)
                                .getType()
                                .asClassOrInterfaceType()
                                .getNameAsString()
                                .equals("List"))
                .map(member -> (ConstructorDeclaration) member)
                .toList();
        if (constructors.size() != 1) throw new Unsupported("Ambiguous command packet constructor");
        var constructor = constructors.getFirst();
        var construct = PACKET_CONSTRUCTOR.require(
                constructor.getBody(),
                AstPattern.bindings()
                        .withName("entries", constructor.getParameter(0).getNameAsString())
                        .withName("root", constructor.getParameter(1).getNameAsString()),
                "Command packet constructor has additional validation or transforms");
        String validation = construct.name("validate");
        var passes = source.method(validation, 1);
        var validators = VALIDATION_PASSES.require(
                passes.getBody().orElseThrow(),
                parameters(passes, "entries").withName("validate", validation),
                "Unknown command graph validation passes");
        requireOwner(validators, "Entry", source, entry.name());
        var build = entry.method(validators.name("build"), 1);
        REDIRECT_DEPENDENCIES.require(
                build.getBody().orElseThrow(), parameters(build, "pending"), "Unknown command redirect dependencies");
        var resolve = entry.method(validators.name("resolve"), 1);
        CHILD_DEPENDENCIES.require(
                resolve.getBody().orElseThrow(), parameters(resolve, "pending"), "Unknown command child dependencies");
        var graph = source.method(validation, 2);
        GRAPH_ELIMINATION.require(
                graph.getBody().orElseThrow(),
                parameters(graph, "entries", "predicate"),
                "Unknown command graph elimination algorithm");
    }

    private Bindings parameters(MethodDeclaration method, String... roles) {
        var bindings = AstPattern.bindings();
        for (int i = 0; i < roles.length; i++)
            bindings = bindings.withName(roles[i], method.getParameter(i).getNameAsString());
        return bindings;
    }

    private void requireWireRecord(SourceIndex.Source source, List<String> fields) {
        if (!(source.declaration() instanceof RecordDeclaration record)
                || !record.getParameters().stream()
                        .map(parameter -> parameter.getNameAsString())
                        .toList()
                        .equals(fields)
                || record.getMembers().stream()
                        .anyMatch(member -> member instanceof CompactConstructorDeclaration
                                || member instanceof ConstructorDeclaration constructor
                                        && constructor.getParameters().size() == fields.size())) {
            throw new Unsupported("Command wire record has a different layout or constructor: " + source.name());
        }
    }

    private SourceIndex.Source capturedSource(Bindings bindings, String role, SourceIndex.Source owner) {
        String name = bindings.type(role).asClassOrInterfaceType().getNameWithScope();
        return analyzer.index.source(analyzer.index.resolve(name, owner));
    }

    private void requireOwner(Bindings bindings, String role, SourceIndex.Source source, String expected) {
        if (!capturedSource(bindings, role, source).name().equals(expected)) {
            throw new Unsupported("Command " + role + " reference belongs to another type");
        }
    }
}
