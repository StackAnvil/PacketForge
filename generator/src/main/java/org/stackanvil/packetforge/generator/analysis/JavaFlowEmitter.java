package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.flow.SymbolicExecution;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Renders verified operations without consulting Minecraft source or re-matching methods. */
final class JavaFlowEmitter {
    record Binding(Wire wire) {
        Expression coerce(Expression value) {
            return Set.of("boolean", "byte", "short", "int", "long", "float", "double")
                            .contains(wire.type())
                    ? JavaAst.castEnclosed(wire.type(), value)
                    : value;
        }

        Expression decoded(Expression value) {
            var result = coerce(value);
            return wire.shape().equals("UNSIGNED_BYTE")
                    ? JavaAst.cast("short", JavaAst.cast("int", JavaAst.enclosed(result)))
                    : result;
        }
    }

    record Bodies(BlockStmt reader, BlockStmt writer, List<MethodDeclaration> helpers) {}

    final Set<String> operations = new TreeSet<>();
    final Map<String, List<String>> components = new HashMap<>();
    private final Map<String, Wire> codecs = new LinkedHashMap<>();

    NameExpr bind(Wire wire) {
        String name = "$packetforge_codec_" + codecs.size();
        codecs.put(name, wire);
        operations.add(ImperativeContext.physical(wire.shape()));
        return JavaAst.name(name);
    }

    String shape(MethodCallExpr call) {
        if (call.getScope().orElse(null) instanceof NameExpr name
                && codecs.get(name.getNameAsString()) instanceof Wire wire)
            return ImperativeContext.physical(wire.shape());
        throw new SourceIndex.Unsupported("Unbound codec: " + call);
    }

    // Resolve only call receivers. A parameter or literal with the same spelling is not a port.
    <T extends Node> T render(T node) {
        for (var call : node.findAll(MethodCallExpr.class)) {
            if (call.getScope().orElse(null) instanceof NameExpr receiver) {
                Wire wire = codecs.get(receiver.getNameAsString());
                if (wire != null) call.setScope(wire.codec());
            }
        }
        return node;
    }

    Bodies emit(CodecFlow flow, BlockStmt reader, BlockStmt writer, Collection<MethodDeclaration> helpers) {
        try {
            SymbolicExecution.verify(flow);
        } catch (SymbolicExecution.Mismatch failure) {
            throw new SourceIndex.InvalidLayout(failure);
        }
        return new Bodies(
                render(reader),
                render(writer),
                helpers.stream().map(h -> render(h.clone())).toList());
    }
}
