package org.stackanvil.packetforge.generator;

import com.github.javaparser.ast.body.MethodDeclaration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.stackanvil.packetforge.generator.Analyzer.Wire;

/** Mutable state shared while lowering one imperative codec's reader and writer. */
final class ImperativeContext {
    final Analyzer analyzer;
    final SourceIndex.Source source;
    final String generatedName;
    final Map<String, Wire> fields = new LinkedHashMap<>();
    final Set<String> reads = new TreeSet<>();
    final Set<String> writes = new TreeSet<>();
    final Map<String, String> originalTypes = new LinkedHashMap<>();
    final Map<String, MethodDeclaration> helperCode = new LinkedHashMap<>();
    final Set<String> boundedArrayCounts = new HashSet<>();
    final Map<String, String> localTypes = new HashMap<>();
    String valueName = "value";

    ImperativeContext(Analyzer analyzer, SourceIndex.Source source, String generatedName) {
        this.analyzer = analyzer;
        this.source = source;
        this.generatedName = generatedName;
    }

    static String physical(String shape) {
        return shape.equals("UNSIGNED_BYTE") ? "BYTE" : shape.equals("UNSIGNED_SHORT") ? "SHORT" : shape;
    }

    static String local(String field) {
        return "$packetforge_" + field;
    }
}
