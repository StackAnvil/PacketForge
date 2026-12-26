package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.schema.Schema.Program;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Renders verified operations without consulting Minecraft source or re-matching methods. */
final class JavaFlowEmitter {
    private static Expression coerce(Wire wire, Expression value) {
        var type = wire.javaType().ast();
        return type.isPrimitiveType() ? JavaAst.expression("($0) ($1)", type, value) : value;
    }

    Expression primitive(Wire wire, String buffer, Expression written) {
        if (written != null) return write(wire, buffer, coerce(wire, written));
        var result = coerce(wire, read(wire, buffer));
        return wire.shape().equals("UNSIGNED_BYTE") ? JavaAst.expression("(short) (int) ($0)", result) : result;
    }

    private int site;
    final Set<String> operations = new TreeSet<>();
    final Map<String, MethodDeclaration> helpers = new LinkedHashMap<>();
    final Map<String, List<String>> components = new HashMap<>();

    /** A transfer carries its physical operation through AST copies. Never infer it from a method name. */
    record Transfer(CodecFlow.Port port, boolean writing, boolean movement, Expression codec) {
        void render(MethodCallExpr call) {
            call.setScope(codec.clone());
            call.setName(movement ? (writing ? "write" : "read") : (writing ? "encode" : "decode"));
        }

        private static final DataKey<Transfer> KEY = new DataKey<>() {};

        static Optional<Transfer> of(MethodCallExpr call) {
            return call.findData(KEY);
        }
    }

    private MethodCallExpr transfer(String shape, Expression codec, String buffer, Expression value, boolean writing) {
        var port = new CodecFlow.Port(BufferOperations.physical(shape), site++);

        boolean movement = shape.equals("MOVEMENT_DELTA");
        var call = new MethodCallExpr().setName("$transfer").addArgument(JavaAst.name(buffer));
        if (value != null) call.addArgument(value.clone());
        call.setData(Transfer.KEY, new Transfer(port, writing, movement, codec));
        return call;
    }

    // Loop patterns compare concrete codecs, including the element type of continued lists.
    static BlockStmt preview(BlockStmt block) {
        var copy = block.clone();
        copy.walk(MethodCallExpr.class, call -> Transfer.of(call).ifPresent(op -> op.render(call)));
        return copy;
    }

    Program emit(CodecFlow layout, BlockStmt reader, BlockStmt writer, List<String> report) {
        Map<Integer, Boolean> directions = new HashMap<>();
        for (var path : layout.paths())
            for (var field : path.sequence()) {
                field.reader().sites().forEach(id -> directions.put(id, false));
                field.writer().sites().forEach(id -> directions.put(id, true));
            }
        render(reader, directions);
        render(writer, directions);
        helpers.values().forEach(helper -> render(helper, directions));
        if (operations.isEmpty()) throw new Unsupported("No wire operations");
        return new Program(
                reader, writer, report == null ? List.copyOf(operations) : report, List.copyOf(helpers.values()));
    }

    private void render(Node body, Map<Integer, Boolean> directions) {
        body.walk(
                MethodCallExpr.class,
                call -> Transfer.of(call).ifPresent(op -> {
                    if (!Objects.equals(directions.get(op.port().sites().getFirst()), op.writing()))
                        throw new Unsupported("Unverified transfer " + op.port());
                    operations.add(op.port().shape());
                    op.render(call);
                }));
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
}
