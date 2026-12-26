package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.schema.Schema.Wire;

import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.schema.WireShape;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Maps Minecraft buffer methods and codec references to opaque ports for a single model. */
final class MinecraftBufferAdapter {
    private MinecraftBufferAdapter() {}

    static Wire directWrite(ImperativeContext context, ImperativeTypes types, MethodCallExpr original, String buffer) {
        var analyzer = context.analyzer;
        var source = context.source;
        var method = original.getNameAsString();
        String suffix = method.substring(5);
        Wire wire;
        if (Set.of("Optional", "Nullable", "Collection").contains(suffix)
                && original.getArgument(0) instanceof FieldAccessExpr field
                && field.getScope() instanceof ThisExpr
                && context.fields.containsKey(field.getNameAsString())) {
            wire = analyzer.write(
                    original, buffer, field.getNameAsString(), context.fields.get(field.getNameAsString()), source);
        } else if (suffix.equals("Enum")) {
            wire = types.fieldWire(original.getArgument(0));
            if (!wire.kind().is(WireShape.Kind.ENUM))
                throw new Unsupported("Imperative enum write is not an enum field");
        } else {
            String readMethod = method.replaceFirst("write", "read");
            MethodCallExpr read = new MethodCallExpr(new NameExpr("input"), readMethod);
            for (int i = 1; i < original.getArguments().size(); i++)
                read.addArgument(original.getArgument(i).clone());
            wire = analyzer.read(read, "input", source);
        }
        return wire;
    }
}
