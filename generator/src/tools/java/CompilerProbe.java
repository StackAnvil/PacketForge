import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.file.*;
import java.util.*;
import javax.lang.model.element.ExecutableElement;
import javax.tools.*;

/** Measure javac attribution on cached sources. Never run processors or emit classes. */
class CompilerProbe extends TreePathScanner<Void, Void> {
    final Trees trees;
    int calls, resolved;

    CompilerProbe(JavacTask task) {
        trees = Trees.instance(task);
    }

    public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
        calls++;
        if (trees.getElement(getCurrentPath()) instanceof ExecutableElement) resolved++;
        return super.visitMethodInvocation(call, unused);
    }

    public static void main(String[] args) throws Exception {
        Path cache = Path.of(args[0]);
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, null);
                var jars = Files.walk(cache.resolve("libraries"));
                var sources = Files.walk(cache.resolve("sources/net/minecraft/network"))) {
            var paths = new ArrayList<>(
                    jars.filter(p -> p.toString().endsWith(".jar")).toList());
            paths.add(cache.resolve("minecraft.jar"));
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, paths);
            files.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            var inputs =
                    sources.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            var task = (JavacTask) compiler.getTask(
                    null,
                    files,
                    diagnostics,
                    List.of("-proc:none", "-Xmaxerrs", "10000"),
                    null,
                    files.getJavaFileObjectsFromPaths(inputs));
            var units = task.parse();
            task.analyze();
            var probe = new CompilerProbe(task);
            for (var unit : units) probe.scan(unit, null);
            var errors = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .toList();
            System.out.printf(
                    "%d files, %d/%d calls resolved, %d errors%n",
                    inputs.size(), probe.resolved, probe.calls, errors.size());
            errors.stream()
                    .collect(java.util.stream.Collectors.groupingBy(
                            Diagnostic::getCode, TreeMap::new, java.util.stream.Collectors.counting()))
                    .forEach((code, count) -> System.out.println(code + " " + count));
        }
    }
}
