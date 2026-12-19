import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Local JavaParser comparison. Both paths use the same build and analyze fresh source for every job. */
public class BatchAnalysisBenchmark {
    private static final int ROUNDS = 7;
    private static final com.sun.management.ThreadMXBean ALLOCATIONS =
            ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
                    && bean.isThreadAllocatedMemoryEnabled() ? bean : null;

    public static void main(String[] args) throws Exception {
        run("Fraction", Files.readString(Path.of(
                "evaluation/cases/real-004/src/main/java/eval/oss/lang/real004/Fraction.java")));
        StringBuilder source = new StringBuilder("""
                package sample;
                class Billing {
                    private int balance;
                    private int adjust(int a) { return a + balance; }
                """);
        for (int i = 0; i < 60; i++) {
            source.append("public int fee").append(i)
                    .append("(int n, String code) { if (n < 0 || code == null) return -1; return adjust(n) + ")
                    .append(i).append("; }\n");
        }
        run("Billing", source.append('}').toString());
    }

    private static void run(String owner, String source) {
        var analyzer = new JavaSourceAnalyzer();
        var ids = new ArrayList<String>();
        analyzer.scanTargets(source, ids::add, ignored -> {}, () -> {});
        var expected = analyzer.analyzeClass(source, owner, -1).getMethods().stream()
                .map(BatchAnalysisBenchmark::summary).toList();
        if (ids.isEmpty() || ids.size() != expected.size()) throw new AssertionError(owner);

        long[][] nanos = new long[2][ROUNDS];
        long[][] bytes = new long[2][ROUNDS];
        // Alternate the two paths after two warm-up pairs. Timing is diagnostic, never a pass threshold.
        for (int round = -2; round < ROUNDS; round++) {
            for (int step = 0; step < 2; step++) {
                int mode = (step + round) & 1;
                long startBytes = allocated();
                long start = System.nanoTime();
                for (int i = 0; i < ids.size(); i++) {
                    var job = new JavaSourceAnalyzer();
                    String id = ids.get(i);
                    MethodModel method = mode == 0
                            ? job.analyzeClass(source, owner, -1).getMethods().stream()
                                .filter(m -> id.equals(m.getMethodId())).findFirst().orElseThrow()
                            : job.analyzeTargetMethod(source, id);
                    if (!summary(method).equals(expected.get(i))) throw new AssertionError(id);
                }
                if (round >= 0) {
                    nanos[mode][round] = System.nanoTime() - start;
                    bytes[mode][round] = allocated() - startBytes;
                }
            }
        }
        for (int mode = 0; mode < 2; mode++) {
            Arrays.sort(nanos[mode]);
            Arrays.sort(bytes[mode]);
            System.out.printf(Locale.ROOT, "%s, %d methods, %s, median %.1f ms, thread allocation %s%n",
                    owner, ids.size(), mode == 0 ? "whole class per job" : "exact method per job",
                    nanos[mode][ROUNDS / 2] / 1e6, ALLOCATIONS == null ? "unavailable"
                            : String.format(Locale.ROOT, "%.1f MiB", bytes[mode][ROUNDS / 2] / 1048576.0));
        }
    }

    private static long allocated() {
        return ALLOCATIONS == null ? 0 : ALLOCATIONS.getCurrentThreadAllocatedBytes();
    }

    private static List<?> summary(MethodModel method) {
        return List.of(method.getMethodId(), method.getNameLine(), method.getNameColumn(),
                method.getAnalyzedSourceHash(), method.getMethodBodyText(),
                method.getBranches().stream().map(branch -> branch.getCondition()).toList(),
                method.getCallContexts().stream().map(call -> call.getExpression()).toList(),
                method.getDependencies().stream().map(dependency -> dependency.getFieldName()).toList());
    }
}
