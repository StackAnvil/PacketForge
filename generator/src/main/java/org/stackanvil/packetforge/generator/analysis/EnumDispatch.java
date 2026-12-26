package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.Statement;
import java.util.*;
import java.util.function.Function;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** A shared header, an ordinal tag and one payload selected by each enum constant. */
record EnumDispatch(
        Analyzer analyzer,
        List<Field> header,
        EnumDiscriminator type,
        AstPattern.Bindings names,
        Statement read,
        Statement writeTag,
        Statement write) {
    private static final AstPattern WRAPPER =
            AstPattern.statement("FriendlyByteBuf $alias = new FriendlyByteBuf($raw);");

    static EnumDispatch inspect(Analyzer analyzer, CodecMethods pair, SourceIndex.Source source, boolean wrapped) {
        var reads = pair.read().getStatements();
        var writes = pair.write().getStatements();
        int start = wrapped ? 1 : 0, tag = reads.size() - 2;
        if (tag < start || writes.size() != reads.size()) throw new Unsupported("Enum header operation counts differ");
        String input = wrapped ? alias(reads.get(0), pair.input()) : pair.input();
        String output = wrapped ? alias(writes.get(0), pair.output()) : pair.output();
        var key = EnumDiscriminator.tag(analyzer, reads.get(tag), input, source);
        var names = AstPattern.bindings()
                .withName("input", input)
                .withName("output", output)
                .withName("tag", key.variable())
                .withName("raw", pair.output());
        var header = CodecHeader.verify(
                analyzer, reads.subList(start, tag), writes.subList(start, tag), input, output, source);
        return new EnumDispatch(
                analyzer, header, key.discriminator(), names, reads.get(tag + 1), writes.get(tag), writes.get(tag + 1));
    }

    private static String alias(Statement stmt, String raw) {
        return WRAPPER.require(stmt, AstPattern.bindings().withName("raw", raw), "Unknown buffer wrapper")
                .name("alias");
    }

    List<Field> layout(
            String field,
            String javaType,
            String suffix,
            String origin,
            Function<EnumConstantDeclaration, DispatchCase> payload) {
        var cases = type.declaration().getEntries().stream().map(payload).toList();
        String name = "dispatch_" + Integer.toUnsignedString((type.name() + "#" + suffix).hashCode());
        Wire wire = register(analyzer, name, type.wire(), cases, type.name(), origin);
        var fields = new ArrayList<>(header);
        fields.add(new Field(field, javaType, wire, wire));
        return List.copyOf(fields);
    }

    static Expression decoder(EnumConstantDeclaration constant) {
        if (constant.getArguments().size() != 1)
            throw new Unsupported("Expected one decoder for " + constant.getNameAsString());
        return constant.getArgument(0);
    }

    private static final AstPattern CAPTURE = AstPattern.statement("this.$field = $value;");

    static void captures(TypeDeclaration<?> owner, String... fields) {
        var constructors = owner.getConstructors();
        if (constructors.size() != 1) throw new Unsupported("Ambiguous constructor for " + owner.getNameAsString());
        captures(constructors.getFirst(), List.of(fields));
    }

    static void captures(ConstructorDeclaration constructor, List<String> fields) {
        if (constructor.getParameters().size() != fields.size()
                || constructor.getBody().getStatements().size() != fields.size())
            throw new Unsupported("Unexpected constructor operations in " + constructor.getNameAsString());
        for (int i = 0; i < fields.size(); i++)
            CAPTURE.require(
                    constructor.getBody().getStatement(i),
                    AstPattern.bindings()
                            .withName("field", fields.get(i))
                            .withName("value", constructor.getParameter(i).getNameAsString()),
                    "Constructor transforms " + fields.get(i));
    }

    static Wire register(
            Analyzer analyzer, String table, Wire key, List<DispatchCase> cases, String enumName, String origin) {
        return analyzer.dispatch(table, key, cases, enumName, origin, "", "", null);
    }
}
