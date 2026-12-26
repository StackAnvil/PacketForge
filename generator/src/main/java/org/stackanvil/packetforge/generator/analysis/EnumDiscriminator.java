package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves an ordinal enum discriminator read from the packet buffer. */
record EnumDiscriminator(String name, SourceIndex.Source source, EnumDeclaration declaration, Wire wire) {

    static EnumDiscriminator read(Analyzer analyzer, MethodCallExpr call, String input, SourceIndex.Source context) {
        if (!call.getScope().map(Object::toString).orElse("").equals(input)
                || !call.getNameAsString().equals("readEnum")
                || call.getArguments().size() != 1
                || !(call.getArgument(0) instanceof ClassExpr type))
            throw new Unsupported("Expected an enum discriminator read from the input buffer");
        String name = analyzer.index.resolve(type.getTypeAsString(), context);
        var source = analyzer.index.source(name);
        if (!(source.declaration() instanceof EnumDeclaration declaration))
            throw new Unsupported("Discriminator target is not an enum");
        return new EnumDiscriminator(name, source, declaration, analyzer.buffers.read(call, input, context));
    }
}
