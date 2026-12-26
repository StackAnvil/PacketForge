package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.DataKey;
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
    final Map<String, MethodDeclaration> helpers = new LinkedHashMap<>();
    final Map<String, List<String>> components = new HashMap<>();

    /** An intrinsic carries the physical operation independently of the Java runtime codec.
     * Its arguments stay in the tree so nested reads and helper parameters retain evaluation order. */
    record Transfer(CodecFlow.Port port, boolean writing, boolean movement, Expression codec) {
        private static final DataKey<Transfer> KEY = new DataKey<>() {};

        static Optional<Transfer> of(MethodCallExpr call) {
            return call.findData(KEY);
        }

        void render(MethodCallExpr call) {
            call.setScope(codec.clone())
                    .setName(movement ? (writing ? "write" : "read") : (writing ? "encode" : "decode"));
            call.removeData(KEY);
        }
    }

    private MethodCallExpr transfer(String shape, Expression codec, String buffer, Expression value, boolean writing) {
        var port = new CodecFlow.Port(BufferOperations.physical(shape));
        operations.add(port.shape());
        var call = new MethodCallExpr(writing ? "$write" : "$read").addArgument(JavaAst.name(buffer));
        if (value != null) call.addArgument(value.clone());
        call.setData(Transfer.KEY, new Transfer(port, writing, shape.equals("MOVEMENT_DELTA"), codec));
        return call;
    }

    MethodCallExpr read(Wire wire, String buffer) {
        return transfer(wire.shape(), wire.codec(), buffer, null, false);
    }

    MethodCallExpr write(Wire wire, String buffer, Expression value) {
        return transfer(wire.shape(), wire.codec(), buffer, value, true);
    }

    MethodCallExpr movement(String buffer, boolean writing, Expression argument) {
        return transfer("MOVEMENT_DELTA", JavaAst.name("MovementCodecs"), buffer, argument, writing);
    }

    static <T extends Node> T render(T tree) {
        for (var call : tree.findAll(MethodCallExpr.class)) Transfer.of(call).ifPresent(op -> op.render(call));
        return tree;
    }

    private BlockStmt block(List<CodecFlow.Instruction<Statement>> instructions) {
        var block = new BlockStmt();
        for (var instruction : instructions) instruction.output().forEach(block::addStatement);
        return render(block);
    }

    Bodies emit(CodecFlow.Program<Statement> program) {
        try {
            SymbolicExecution.verify(program.effects());
        } catch (SymbolicExecution.Mismatch failure) {
            throw new SourceIndex.InvalidLayout(failure);
        }
        helpers.values().forEach(JavaFlowEmitter::render);
        return new Bodies(block(program.reader()), block(program.writer()), List.copyOf(helpers.values()));
    }
}
