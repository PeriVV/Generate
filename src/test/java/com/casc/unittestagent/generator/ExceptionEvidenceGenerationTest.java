package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Set;

public class ExceptionEvidenceGenerationTest extends TestCase {
    public void testUnresolvedFactoriesStayPendingEvenIfAStaleScenarioIsEnabled() {
        for (var factory : List.of(
                """
                static RuntimeException problem(int n) {
                    return n == -1 ? new IllegalStateException() : new IllegalArgumentException();
                }
                """,
                """
                static RuntimeException problem(int n) { return new IllegalStateException(); }
                static RuntimeException problem(long n) { return new IllegalArgumentException(); }
                """,
                """
                private static class Hidden extends RuntimeException {}
                static RuntimeException problem(int n) { return new Hidden(); }
                """)) {
            var method = analyze("""
                    class Fixture {
                        static int parse(int n) { if (n < 0) throw problem(n); return n; }
                        %s
                    }
                    """.formatted(factory));
            var planner = new TestScenarioPlanner();
            for (var plan : List.of(planner.plan(method), planner.plan(method, TestStrategySelection.defaults()))) {
                var pending = plan.stream().filter(s -> "EXCEPTION".equals(s.getType())).toList();
                assertFalse(factory, pending.isEmpty());
                for (var scenario : pending) {
                    assertTrue(factory, scenario.isRequiresModelPlanning());
                    assertEquals("UNRESOLVED_EXCEPTION", scenario.getOracleEvidence());
                    assertEquals("LOW", scenario.getOracleConfidence());
                    assertTrue(scenario.getDisplayNameCn().contains("待确认"));
                    assertFalse(scenario.getDescription().contains("RuntimeException"));
                }
                String code = generate(method, plan);
                assertFalse(code, code.contains("assertThrows") || code.contains("Hidden"));
                pending.forEach(scenario -> scenario.setRequiresModelPlanning(false));
                String stale = generate(method, pending);
                assertFalse(stale, stale.contains("@Test") || stale.contains("assertThrows"));
            }
        }
    }

    public void testGeneratedExceptionTestsRejectNullDereferencesDuringMessageConstruction() throws Exception {
        String source = """
                class Fixture {
                    static int parse(int n) {
                        if (n < 0) throw problem();
                        if (n == 0) throw new RuntimeException("depth");
                        return n;
                    }
                    static RuntimeException problem() { return new IllegalArgumentException("depth"); }
                }
                """;
        var method = analyze(source);
        var scenarios = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.EXCEPTION_PATHS)));
        String code = generate(method, scenarios);
        assertTrue(code, code.contains("IllegalArgumentException.class") && code.contains("RuntimeException.class"));
        var original = execute(code, source);
        assertTrue(code + original.evidence(), original.green());
        assertEquals(code, 2, original.passed());

        // Reuse exactly the same generated tests. Both paths now fail before constructing the intended exception.
        var broken = execute(code, source.replace("\"depth\"", "((String) null).trim()"));
        assertTrue(broken.evidence(), broken.compiled());
        assertEquals(broken.evidence(), 2, broken.found());
        assertEquals(broken.evidence(), 2, broken.failed());
        assertTrue(broken.evidence(), broken.evidence().contains("NullPointerException"));
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "parse");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static String generate(MethodModel method, List<TestScenario> scenarios) {
        var mocks = new MockStrategyPlanner().plan(method, scenarios);
        return new JUnitMockitoTestGenerator().generate(method, scenarios, mocks).getContent();
    }

    private static FixtureExecutor.Execution execute(String tests, String source) throws Exception {
        var directory = Files.createTempDirectory("unitmind-throw-");
        try {
            return FixtureExecutor.run(tests + "\n" + source, directory);
        } finally {
            FileUtil.delete(directory.toFile());
        }
    }
}
