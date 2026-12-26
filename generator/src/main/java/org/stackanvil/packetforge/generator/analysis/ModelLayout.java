package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.stmt.Statement;
import java.util.List;
import org.stackanvil.packetforge.generator.schema.Schema.Field;
import org.stackanvil.packetforge.generator.schema.Schema.Program;

/** The extracted serialization layout before source identity and model caching are attached. */
record ModelLayout(List<Field> fields, Program program, List<Statement> validations, String decodeFailure) {
    ModelLayout {
        fields = List.copyOf(fields);
        validations = List.copyOf(validations);
    }

    static ModelLayout fields(List<Field> fields) {
        return new ModelLayout(fields, null, List.of(), "");
    }

    static ModelLayout program(List<Field> fields, Program program) {
        return new ModelLayout(fields, program, List.of(), "");
    }

    static ModelLayout validated(List<Field> fields, List<Statement> guards) {
        return new ModelLayout(fields, null, guards, "");
    }
}
