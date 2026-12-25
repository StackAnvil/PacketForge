package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.*;
import static org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import java.util.*;

/** Preserve declaration order and require every constructor argument to reach its field unchanged. */
final class EnumDispatch {
    private EnumDispatch() {}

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
        String entries = String.join(
                ", ",
                cases.stream()
                        .map(c -> "java.util.Map.entry("
                                + key.type()
                                + "."
                                + c.key()
                                + ", (PacketCodec<?>) "
                                + c.value().codec()
                                + ")")
                        .toList());
        Wire implementation = new Wire(
                "org.stackanvil.packetforge.commons.Variant<" + key.type() + ">",
                "WireCodecs.dispatch("
                        + key.codec()
                        + ", java.util.Map.<"
                        + key.type()
                        + ", PacketCodec<?>>ofEntries("
                        + entries
                        + "))",
                "dispatch:" + table);
        analyzer.dispatches.put(
                table, new Dispatch(table, key, List.copyOf(cases), enumName, origin, implementation, "", ""));
        return new Wire(
                implementation.type(),
                "org.stackanvil.packetforge.protocol.GeneratedWireCodecs." + table,
                implementation.shape());
    }
}
