package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.stmt.Statement;
import org.stackanvil.packetforge.generator.schema.Schema.Wire;
import org.stackanvil.packetforge.generator.source.AstPattern;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Resolves an ordinal enum discriminator read from the packet buffer. */
record EnumDiscriminator(String name, SourceIndex.Source source, EnumDeclaration declaration, Wire wire) {

    record Tag(String variable, EnumDiscriminator discriminator) {}

    private static final AstPattern TAG = AstPattern.statement("$Type $tag = $input.readEnum($Enum.class);");

    static Tag tag(Analyzer analyzer, Statement statement, String input, SourceIndex.Source context) {
        var match =
                TAG.require(statement, AstPattern.bindings().withName("input", input), "Expected enum discriminator");
        String name = match.resolvedType("Enum", analyzer.index, context);
        return new Tag(match.name("tag"), resolve(analyzer, name));
    }

    static EnumDiscriminator resolve(Analyzer analyzer, String name) {
        var source = analyzer.index.source(name);
        if (!(source.declaration() instanceof EnumDeclaration declaration))
            throw new Unsupported("Discriminator target is not an enum");
        if (declaration.getEntries().isEmpty()) throw new Unsupported("Empty discriminator enum");
        var wire = org.stackanvil.packetforge.generator.schema.Wires.ordinal(analyzer.model(name));
        return new EnumDiscriminator(name, source, declaration, wire);
    }
}
