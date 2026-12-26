import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.file.*;
import java.util.*;
import javax.tools.*;

/** Parse handwritten sources only. Count decisions per method without attributing dependencies. */
class SourceAudit extends TreeScanner<Void, Void> {
    record Metric(String name, long lines, int complexity) {}

    final List<Metric> methods = new ArrayList<>();
    final Map<String, Integer> traversals = new TreeMap<>(), references = new TreeMap<>(), exceptions = new TreeMap<>();
    final SourcePositions positions;
    CompilationUnitTree unit;
    String file;
    int decisions;
    long total;

    SourceAudit(JavacTask task) {
        positions = Trees.instance(task).getSourcePositions();
    }

    public Void visitMethod(MethodTree method, Void unused) {
        if (method.getBody() == null) return null;
        int previous = decisions;
        decisions = 1;
        super.visitMethod(method, unused);
        var lines = unit.getLineMap();
        long length = lines.getLineNumber(positions.getEndPosition(unit, method) - 1)
                - lines.getLineNumber(positions.getStartPosition(unit, method))
                + 1;
        methods.add(new Metric(file + "." + method.getName(), length, decisions));
        decisions = previous;
        return null;
    }

    public Void scan(Tree node, Void unused) {
        if (node != null)
            switch (node.getKind()) {
                case IF,
                        FOR_LOOP,
                        ENHANCED_FOR_LOOP,
                        WHILE_LOOP,
                        DO_WHILE_LOOP,
                        CATCH,
                        CONDITIONAL_EXPRESSION,
                        CONDITIONAL_AND,
                        CONDITIONAL_OR -> decisions++;
                case CASE -> {
                    if (((CaseTree) node)
                            .getLabels().stream().anyMatch(l -> l.getKind() != Tree.Kind.DEFAULT_CASE_LABEL))
                        decisions++;
                }
                case METHOD_INVOCATION -> {
                    var call = (MethodInvocationTree) node;
                    if (call.getMethodSelect() instanceof MemberSelectTree select
                            && Set.of("findAll", "findFirst", "walk")
                                    .contains(select.getIdentifier().toString())
                            && !call.getArguments().isEmpty()
                            && call.getArguments().getFirst() instanceof MemberSelectTree target
                            && target.getIdentifier().contentEquals("class"))
                        traversals.merge(select.getIdentifier() + " " + target, 1, Integer::sum);
                }
                case STRING_LITERAL -> {
                    String s = (String) ((LiteralTree) node).getValue();
                    if (s.contains("net.minecraft.") || s.contains("FriendlyByteBuf") || s.contains("ByteBufCodecs"))
                        references.merge(file, 1, Integer::sum);
                }
                case NEW_CLASS -> {
                    if (((NewClassTree) node).getIdentifier().toString().endsWith("Unsupported"))
                        exceptions.merge(file, 1, Integer::sum);
                }
                default -> {}
            }
        return super.scan(node, unused);
    }

    static void counts(String label, Map<String, Integer> values) {
        System.out.println(
                label + " (" + values.values().stream().mapToInt(i -> i).sum() + ")");
        values.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(System.out::println);
    }

    void top(String label, Comparator<Metric> order) {
        System.out.println(label + " (lines, complexity, method)");
        methods.stream()
                .sorted(order.reversed())
                .limit(12)
                .forEach(m -> System.out.printf("%5d %4d %s%n", m.lines, m.complexity, m.name));
    }

    public static void main(String[] args) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null);
                var paths = Files.walk(Path.of("generator/src/main/java"))) {
            var inputs =
                    paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var task = (JavacTask) compiler.getTask(
                    null, files, diagnostics, List.of("-proc:none"), null, files.getJavaFileObjectsFromPaths(inputs));
            var audit = new SourceAudit(task);
            for (var source : task.parse()) {
                audit.unit = source;
                Path path = Path.of(source.getSourceFile().toUri());
                audit.file = path.getFileName().toString();
                long lines = Files.readAllLines(path).size();
                audit.total += lines;
                System.out.printf("%5d %s%n", lines, path);
                audit.scan(source, null);
            }
            if (!diagnostics.getDiagnostics().isEmpty())
                throw new IllegalStateException(diagnostics.getDiagnostics().toString());
            System.out.printf("%d production lines in %d generator files%n", audit.total, inputs.size());
            audit.top("Longest", Comparator.comparingLong(Metric::lines));
            audit.top("Most complex", Comparator.comparingInt(Metric::complexity));
            counts("Game symbol literals", audit.references);
            counts("AST traversals", audit.traversals);
            counts("Unsupported diagnostics by file", audit.exceptions);
        }
    }
}
