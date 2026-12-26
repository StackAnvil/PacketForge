package org.stackanvil.packetforge.generator.schema;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.*;
import java.util.List;
import java.util.function.UnaryOperator;
import org.stackanvil.packetforge.generator.source.TypeRef;

/** Source identities and recovered layouts shared by analysis and emission. */
public final class Schema {
    private Schema() {}

    public record Wire(TypeRef javaType, Expression codec, WireShape kind, String projection) {
        public Wire(String type, Expression codec, WireShape kind, String projection) {
            this(new TypeRef(type), codec, kind, projection);
        }

        public Wire rename(org.stackanvil.packetforge.generator.source.JavaTypeNames symbols) {
            return new Wire(symbols.type(type()), symbols.expression(codec()), kind, projection);
        }

        public Wire project(String origin) {
            return new Wire(javaType, codec, kind, origin);
        }

        public String type() {
            return javaType.toString();
        }

        /** Preserve the original fingerprint used for custom payloads and generic layouts. */
        public String identity() {
            return "Wire[type=" + javaType + ", codec=" + codec + ", shape=" + shape() + ", projection=" + projection
                    + "]";
        }

        public String shape() {
            return kind.text();
        }

        public Wire(String type, Expression codec, String shape, String projection) {
            this(type, codec, WireShape.parse(shape), projection);
        }

        public Wire(String type, Expression codec, WireShape kind) {
            this(type, codec, kind, "");
        }
        // Imperative fields can carry only a type and shape. Their program owns the I/O.
        public Wire {
            codec = codec == null ? null : codec.clone();
        }

        @Override
        public Expression codec() {
            return codec == null ? null : codec.clone();
        }

        public Wire(String type, Expression codec, String shape) {
            this(type, codec, shape, "");
        }
    }

    public record DispatchCase(String key, Wire value, String name) {
        public String identity() {
            return "DispatchCase[key=" + key + ", value=" + value.identity() + ", name=" + name + "]";
        }

        public DispatchCase(String key, Wire value) {
            this(key, value, key);
        }
    }

    public record Dispatch(
            String name,
            Wire key,
            List<DispatchCase> cases,
            String sourceOwner,
            String originalExpression,
            Wire implementation,
            String registry,
            String sourceCodecField,
            Wire fallback) {
        public Dispatch mapCases(UnaryOperator<Wire> change, Wire newKey, Wire impl, Wire other) {
            var mapped = cases.stream()
                    .map(c -> new DispatchCase(c.key(), change.apply(c.value()), c.name()))
                    .toList();
            return new Dispatch(
                    name, newKey, mapped, sourceOwner, originalExpression, impl, registry, sourceCodecField, other);
        }
    }

    public record RegistryGap(int id, String name, String reason) {}

    public record Field(String name, String originalType, Wire read, Wire write) {
        public String identity() {
            return "Field[name=" + name + ", originalType=" + originalType + ", read=" + read.identity() + ", write="
                    + write.identity() + "]";
        }
    }

    public record Program(
            BlockStmt decode, BlockStmt encode, List<String> operations, List<MethodDeclaration> helpers) {
        public Program {
            decode = decode.clone();
            encode = encode.clone();
            helpers = helpers.stream().map(MethodDeclaration::clone).toList();
        }
    }

    public record Model(
            String originalName,
            String generatedName,
            List<Field> fields,
            List<String> constants,
            boolean packet,
            List<Statement> validations,
            Program program,
            String factory,
            String sourceCodecField,
            String decodeFailure) {
        public Model(
                String originalName, String generatedName, List<Field> fields, List<String> constants, boolean packet) {
            this(originalName, generatedName, fields, constants, packet, List.of(), null, "", "STREAM_CODEC", "");
        }
    }

    public record ContextRule(String predicate, String allowedModel, String fallbackModel, String rejection) {}

    public record Registration(
            String state,
            String flow,
            int id,
            String name,
            String originalClass,
            String codecExpression,
            String source,
            int line,
            boolean supported,
            String reason,
            String generatedClass,
            ContextRule contextRule) {
        /** A failed dependency retains its packet ID but cannot expose a codec or context rule. */
        public Registration resolve(String target, String failure) {
            if (!supported) return this;
            boolean ok = failure.isEmpty();
            return new Registration(
                    state,
                    flow,
                    id,
                    name,
                    originalClass,
                    codecExpression,
                    source,
                    line,
                    ok,
                    failure,
                    ok ? target : "",
                    ok ? contextRule : null);
        }
    }
}
