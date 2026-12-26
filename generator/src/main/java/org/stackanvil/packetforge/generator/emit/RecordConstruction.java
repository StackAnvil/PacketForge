package org.stackanvil.packetforge.generator.emit;

import com.github.javaparser.ast.expr.Expression;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.Schema.Field;
import org.stackanvil.packetforge.generator.schema.Schema.Model;
import org.stackanvil.packetforge.generator.source.JavaAst;

/** Constructor parameter sets that retain the canonical record's validation and field order. */
final class RecordConstruction {
    private static final Set<String> OPTIONAL_TYPES =
            Set.of("java.util.Optional", "java.util.OptionalInt", "java.util.OptionalLong", "java.util.OptionalDouble");

    private RecordConstruction() {}

    static List<Field> required(List<Field> fields) {
        return fields.stream()
                .filter(field -> !OPTIONAL_TYPES.contains(erasure(field.read().type())))
                .toList();
    }

    static List<List<Field>> parameterSets(Model model) {
        var required = required(model.fields());
        return required.size() == model.fields().size() ? List.of(model.fields()) : List.of(model.fields(), required);
    }

    static List<Expression> arguments(Model model, List<Field> supplied) {
        Set<String> names = new HashSet<>();
        supplied.forEach(field -> names.add(field.name()));
        return model.fields().stream()
                .<Expression>map(field -> names.contains(field.name())
                        ? JavaAst.name(field.name())
                        : emptyValue(erasure(field.read().type())))
                .toList();
    }

    static boolean matchesCanonicalPayload(List<Field> fields, String payloadType) {
        return fields.size() == 1 && erasure(fields.getFirst().read().type()).equals(erasure(payloadType));
    }

    private static Expression emptyValue(String type) {
        if (!OPTIONAL_TYPES.contains(type))
            throw new IllegalArgumentException("Required constructor value missing for " + type);
        return JavaAst.staticCall(type, "empty");
    }

    private static String erasure(String type) {
        int arguments = type.indexOf('<');
        return arguments < 0 ? type : type.substring(0, arguments) + type.substring(type.lastIndexOf('>') + 1);
    }
}
