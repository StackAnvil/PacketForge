package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.AstPattern;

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
        Wire implementation = new Wire(
                "org.stackanvil.packetforge.commons.Variant<" + key.type() + ">",
                CodecAst.dispatch(key, cases, null),
                new WireShape.Reference(WireShape.Kind.DISPATCH, table));
        analyzer.dispatches.put(
                table, new Dispatch(table, key, List.copyOf(cases), enumName, origin, implementation, "", ""));
        return new Wire(implementation.type(), CodecAst.table(table), implementation.shape());
    }
}
