package org.stackanvil.packetforge.generator;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.stackanvil.packetforge.generator.analysis.Analyzer;
import org.stackanvil.packetforge.generator.emit.Emitter;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        Map<String, String> options = new HashMap<>();
        boolean strict = false, counts = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--help")) {
                System.out.println(
                        "PacketForge --version <id> --cache <directory> --output <directory> [--sources <decompiled directory>] [--strict] [--rule-counts]\n--strict fails when any registered packet lacks a generated codec.");
                return;
            }
            if (args[i].equals("--rule-counts")) {
                counts = true;
                continue;
            }
            if (args[i].equals("--strict")) {
                strict = true;
                continue;
            }
            if (!java.util.Set.of("--version", "--cache", "--output", "--sources")
                            .contains(args[i])
                    || i + 1 == args.length)
                throw new IllegalArgumentException("Unknown or incomplete argument: " + args[i]);
            if (options.put(args[i], args[++i]) != null)
                throw new IllegalArgumentException("Duplicate option: " + args[i - 1]);
        }
        String version = options.get("--version");
        if (version == null) {
            try (var input = Main.class.getResourceAsStream("/minecraft-version.txt")) {
                version = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        }
        if (!version.matches("[A-Za-z0-9._-]+") || version.equals(".") || version.equals(".."))
            throw new IllegalArgumentException("Invalid version ID");
        Path output = Path.of(options.getOrDefault("--output", "build/generated"))
                .toAbsolutePath()
                .normalize();
        Path cache = Path.of(options.getOrDefault("--cache", "build/minecraft"))
                .toAbsolutePath()
                .normalize();
        Artifacts.Input input;
        if (options.containsKey("--sources")) {
            input = new Artifacts.Input(
                    Path.of(options.get("--sources")).toAbsolutePath().normalize(),
                    -1,
                    Map.of("version", version, "mode", "external-sources", "protocol", "unknown"));
        } else {
            input = new Artifacts().prepare(version, cache);
        }
        if (output.startsWith(input.sources())
                || input.sources().startsWith(output)
                || cache.startsWith(output)
                || output.equals(Path.of("").toAbsolutePath().normalize()))
            throw new IllegalArgumentException("Output must be separate from sources, cache, and working directory");
        var result = Analyzer.analyze(input.sources());
        if (counts) result.ruleCounts().forEach((rule, n) -> System.out.printf("%6d  %s%n", n, rule));
        var report = new Emitter()
                .emit(
                        output,
                        input.provenance(),
                        input.protocol(),
                        result.registrations(),
                        result.models(),
                        result.dispatches(),
                        result.registryGaps());
        if (strict && report.generatedRegistrations() != report.totalRegistrations())
            throw new IllegalStateException(
                    "Unsupported packet codecs remain. Read resources/packetforge/protocol.json in " + output);
    }
}
