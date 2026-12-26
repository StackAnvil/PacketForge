package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.Analyzer.Wire;
import static org.stackanvil.packetforge.generator.CodecFlow.Port;

import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.JavaFlowEmitter.Binding;
import org.stackanvil.packetforge.generator.SourceIndex.Unsupported;

/** Maps Minecraft buffer methods and codec references to opaque ports for a single model. */
final class MinecraftBufferAdapter implements JavaFlow.Adapter {
    private final ImperativeContext context;
    private final ImperativeTypes types;
    private final List<Binding> ports = new ArrayList<>();

    MinecraftBufferAdapter(ImperativeContext context, ImperativeTypes types) {
        this.types = types;
        this.context = context;
    }

    @Override
    public boolean owns(ObjectCreationExpr constructor) {
        return constructor.getAnonymousClassBody().isEmpty()
                && context.analyzer
                        .index
                        .resolve(constructor.getTypeAsString(), context.source)
                        .equals(context.source.name());
    }

    @Override
    public boolean field(String name) {
        return context.fields.containsKey(name);
    }

    void collectOperations(Set<String> operations) {
        for (var binding : ports)
            operations.add(ImperativeContext.physical(binding.wire().shape()));
    }

    Binding binding(Port port) {
        return ports.get(port.id());
    }

    private Port bind(Wire wire, boolean direct) {
        var binding = new Binding(wire, direct);
        ports.add(binding);
        return new Port(ports.size() - 1, ImperativeContext.physical(wire.shape()));
    }

    private static boolean named(Expression value, String name) {
        return value instanceof NameExpr n && n.getNameAsString().equals(name);
    }

    @Override
    public Port read(MethodCallExpr call, String buffer) {
        var scope = call.getScope().orElse(null);
        boolean direct = named(scope, buffer);
        if (direct) {
            if (!call.getNameAsString().startsWith("read")
                    || call.getNameAsString().equals("readBytes")) return null;
        } else if (scope == null
                || !call.getNameAsString().equals("decode")
                || call.getArguments().size() != 1
                || !named(call.getArgument(0), buffer)) return null;
        return bind(context.analyzer.read(call, buffer, context.source), direct);
    }

    @Override
    public JavaFlow.Output write(MethodCallExpr call, String buffer) {
        var scope = call.getScope().orElse(null);
        var method = call.getNameAsString();
        if (scope != null
                && method.equals("encode")
                && call.getArguments().size() == 2
                && named(call.getArgument(0), buffer))
            return new JavaFlow.Output(bind(context.analyzer.codec(scope, context.source), false), call.getArgument(1));
        if (!named(scope, buffer)
                || !method.startsWith("write")
                || call.getArguments().isEmpty()
                || method.equals("writeBytes")) return null;
        return new JavaFlow.Output(bind(directWrite(context, types, call, buffer), true), call.getArgument(0));
    }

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
            if (!wire.shape().startsWith("enum:")) throw new Unsupported("Imperative enum write is not an enum field");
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
