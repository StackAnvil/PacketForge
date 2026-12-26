package org.stackanvil.packetforge.generator.minecraft;

import org.stackanvil.packetforge.generator.source.SourceIndex.Source;

/** Map source packages and nested declarations to generated protocol classes. */
public final class MinecraftNames {
    private MinecraftNames() {}

    public static String generated(Source source) {
        String name = source.name();
        String pkg = source.unit().getPackageDeclaration().orElseThrow().getNameAsString();
        String local = name.substring(pkg.length() + 1).replace('.', '_');
        String target = pkg.startsWith("net.minecraft.network.protocol.")
                ? "packet." + pkg.substring("net.minecraft.network.protocol.".length())
                : pkg.startsWith("net.minecraft.")
                        ? "type." + pkg.substring("net.minecraft.".length())
                        : "type.external." + pkg;
        return "org.stackanvil.packetforge.protocol." + target + "." + local;
    }
}
