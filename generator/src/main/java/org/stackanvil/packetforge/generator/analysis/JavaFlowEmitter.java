package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.DataKey;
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
    final Map<String, MethodDeclaration> helpers = new LinkedHashMap<>();
    final Map<String, List<String>> components = new HashMap<>();
    /** One transfer supplies both the verifier's port and the runtime call.
     * JavaParser preserves node data on clones, independent of receiver spelling. */
    record Transfer(CodecFlow.Port port, boolean writing, boolean movement) {
        private static final DataKey<Transfer> KEY = new DataKey<>() {};

        static Optional<Transfer> of(MethodCallExpr call) {
            return call.findData(KEY);
        }

        MethodCallExpr emit(Expression codec, String buffer, Expression value) {
            String method = movement ? (writing ? "write" : "read") : (writing ? "encode" : "decode");
            var call = JavaAst.call(codec, method, JavaAst.name(buffer));
            if (value != null) call.addArgument(value.clone());
            call.setData(KEY, this);
            return call;
        }
    }

    private Transfer transfer(String shape, boolean writing, boolean movement) {
        var port = new CodecFlow.Port(BufferOperations.physical(shape));
        operations.add(port.shape());
        return new Transfer(port, writing, movement);
    }

    MethodCallExpr read(Wire wire, String buffer) {
        return transfer(wire.shape(), false, false).emit(wire.codec(), buffer, null);
    }

    MethodCallExpr write(Wire wire, String buffer, Expression value) {
        return transfer(wire.shape(), true, false).emit(wire.codec(), buffer, value);
    }

    MethodCallExpr movement(String buffer, boolean writing, Expression argument) {
        return transfer("MOVEMENT_DELTA", writing, true).emit(JavaAst.name("MovementCodecs"), buffer, argument);
    }

    private BlockStmt block(List<CodecFlow.Instruction<Statement>> instructions) {
        var block = new BlockStmt();
        for (var instruction : instructions) instruction.output().forEach(block::addStatement);
        return block;
    }

    Bodies emit(CodecFlow.Program<Statement> program) {
        try {
            SymbolicExecution.verify(program.effects());
        } catch (SymbolicExecution.Mismatch failure) {
            throw new SourceIndex.InvalidLayout(failure);
        }
        return new Bodies(block(program.reader()), block(program.writer()), List.copyOf(helpers.values()));
    }
}
