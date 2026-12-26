package org.stackanvil.packetforge.generator.source;

import com.github.javaparser.ast.type.*;
import java.util.List;

/** A Java type with stable source spelling. Each mutable AST belongs to its caller. */
public record TypeRef(String source) {
    // Defer parsing until reachable types are used, so emission can identify malformed models.
    public Type ast() {
        return JavaAst.type(source);
    }

    public String erasure() {
        Type raw = ast();
        raw.findAll(ClassOrInterfaceType.class).forEach(ClassOrInterfaceType::removeTypeArguments);
        return raw.asString();
    }

    public List<Type> arguments() {
        if (!(ast() instanceof ClassOrInterfaceType named)) return List.of();
        return named.getTypeArguments().map(List::copyOf).orElse(List.of());
    }

    public String boxed() {
        return ast() instanceof PrimitiveType p ? p.toBoxedType().asString() : source;
    }

    @Override
    public String toString() {
        return source;
    }
}
