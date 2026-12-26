package org.stackanvil.packetforge.generator.analysis;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.JavaAst;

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

    final Set<String> operations = new TreeSet<>();
    final Map<String, MethodDeclaration> helpers = new LinkedHashMap<>();
    final Map<String, List<String>> components = new HashMap<>();

    /** A transfer carries its physical operation through AST copies. Never infer it from a method name. */
    record Transfer(CodecFlow.Port port, boolean writing, boolean movement) {
        private static final DataKey<Transfer> KEY = new DataKey<>() {};

        static Optional<Transfer> of(MethodCallExpr call) {
            return call.findData(KEY);
        }
    }

    private MethodCallExpr transfer(String shape, Expression codec, String buffer, Expression value, boolean writing) {
        var port = new CodecFlow.Port(BufferOperations.physical(shape));
        operations.add(port.shape());
        boolean movement = shape.equals("MOVEMENT_DELTA");
        String method = movement ? (writing ? "write" : "read") : (writing ? "encode" : "decode");
        var call = new MethodCallExpr(codec.clone(), method).addArgument(JavaAst.name(buffer));
        if (value != null) call.addArgument(value.clone());
        call.setData(Transfer.KEY, new Transfer(port, writing, movement));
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
}
