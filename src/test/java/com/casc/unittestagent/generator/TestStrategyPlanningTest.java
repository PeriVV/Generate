package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.service.GenerationSnapshotFactory;
import junit.framework.TestCase;
import java.util.*;

public class TestStrategyPlanningTest extends TestCase {
    private static final String SOURCE = "class Range { public static int choose(int n) { if(n < 1) throw new IllegalArgumentException(); if(n > 3) return 4; return n; } }";
    private MethodModel method() { return new JavaSourceAnalyzer().analyze(SOURCE, "choose"); }
    private List<TestScenario> plan(TestStrategy... strategies) {
        return new TestScenarioPlanner().plan(method(), new TestStrategySelection(Set.of(strategies)));
    }

    public void testSelectedTechniquesProduceTraceableScenariosAndThresholdNeighbors() {
        var scenarios = plan(TestStrategy.BOUNDARY_VALUE);
        assertTrue(scenarios.stream().allMatch(s -> s.getStrategies().equals(Set.of(TestStrategy.BOUNDARY_VALUE))));
        var values = scenarios.stream().flatMap(s -> s.getInputValues().values().stream()).collect(java.util.stream.Collectors.toSet());
        assertTrue(values.toString(), values.containsAll(Set.of("0", "1", "2", "3", "4")));
        assertTrue(scenarios.stream().anyMatch(s -> "0".equals(s.getInputValues().get("n")) && s.getType().equals("EXCEPTION")));
        assertTrue(scenarios.stream().anyMatch(s -> "1".equals(s.getInputValues().get("n")) && s.getType().equals("BOUNDARY")));
    }

    public void testBranchStrategyPlansBothDirectionsAndExplainsUnsupportedConditions() {
        var scenarios = plan(TestStrategy.BRANCH_COVERAGE);
        assertTrue(scenarios.toString(), scenarios.stream().anyMatch(s -> s.getTargetConditions().contains("n < 1")));
        assertTrue(scenarios.stream().anyMatch(s -> s.getTargetConditions().contains("n >= 1")));
        var complex = new JavaSourceAnalyzer().analyze("class C { static boolean f(String x) {if(x.trim().isEmpty()) return true; return false;} }", "f");
        var notes = new TestScenarioPlanner().plan(complex, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertTrue(notes.stream().anyMatch(s -> s.getType().endsWith("_REASON") && !s.isEnabled()));
        assertTrue(notes.stream().anyMatch(TestScenario::isRequiresModelPlanning));
        assertTrue(notes.stream().filter(s->!s.getType().endsWith("_REASON")).allMatch(TestScenario::isRequiresModelPlanning));
    }

    public void testExceptionOnlyPlanDoesNotInventNormalTests() {
        var scenarios = plan(TestStrategy.EXCEPTION_PATHS);
        assertTrue(scenarios.stream().allMatch(s -> s.getType().startsWith("EXCEPTION")));
        try { new TestStrategySelection(Set.of()); fail("empty selection"); } catch (IllegalArgumentException expected) { }
    }

    public void testSelectionsAndConcreteInputsAreDetachedInBackgroundSnapshots() {
        var original = new GenerationResult(); original.setMethodModel(method());
        original.setTestStrategies(new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)));
        original.setScenarios(plan(TestStrategy.BOUNDARY_VALUE));
        var copy = GenerationSnapshotFactory.generationCandidate(original);
        assertEquals(original.getTestStrategies(), copy.getTestStrategies());
        var directed = copy.getScenarios().stream().filter(s -> !s.getInputValues().isEmpty()).findFirst().orElseThrow();
        directed.setInputValues(Map.of("n", "999"));
        assertTrue(original.getScenarios().stream().noneMatch(s -> s.getInputValues().containsValue("999")));
    }

    public void testRuleGeneratedSelectedStrategiesCompileAndReallyRun() throws Exception {
        for (var strategy : TestStrategy.values()) {
            var scenarios = plan(strategy); var generator = new JUnitMockitoTestGenerator(); generator.setMockitoAvailable(false);
            String code = generator.generate(method(), scenarios, new MockStrategy()).getContent().replace("RangeTest", "FixtureTest") + "\n" + SOURCE;
            assertTrue(code, code.contains("UnitMind strategies: " + strategy.name()));
            var result = FixtureExecutor.run(code, java.nio.file.Files.createTempDirectory("unitmind-strategy-"));
            assertTrue(strategy + ": " + result.evidence(), result.green());
        }
    }

    public void testBranchInputsRespectBooleanAndNestedScalarConditions() throws Exception {
        for (String source : List.of(
                "class Range { static int choose(boolean flag) { if(flag == false) throw new IllegalArgumentException(); return 1; } }",
                "class Range { static int choose(int n) { if(n >= 1) { if(n < 3) return 1; } return 0; } }")) {
            var method = new JavaSourceAnalyzer().analyze(source, "choose");
            var scenarios = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
            var generator = new JUnitMockitoTestGenerator(); generator.setMockitoAvailable(false);
            String code = generator.generate(method, scenarios, new MockStrategy()).getContent().replace("RangeTest", "FixtureTest") + "\n" + source;
            var result = FixtureExecutor.run(code, java.nio.file.Files.createTempDirectory("unitmind-branch-path-"));
            assertTrue(code + result.evidence(), result.green());
            if (source.contains("int n")) for (var scenario : scenarios) {
                if (scenario.getTargetConditions().contains("n >= 1") && scenario.getInputValues().containsKey("n"))
                    assertTrue(Integer.parseInt(scenario.getInputValues().get("n")) >= 1);
            }
        }
    }

    public void testIntegerBoundaryNeighborsStayInRangeAndImpossibleBranchIsExplained() {
        var method = new JavaSourceAnalyzer().analyze("class C { static int f(int n) {if(n > 2147483647) return 1; return 0;} }", "f");
        var boundary = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)));
        assertTrue(boundary.stream().flatMap(s -> s.getInputValues().values().stream()).noneMatch("2147483648"::equals));
        var branches = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertTrue(branches.stream().anyMatch(s -> s.getType().endsWith("_REASON") && s.getDescription().contains("可达性")));
    }

    public void testShortCircuitTracesRespectEarlierReturnAndNestedNegation() {
        String source = """
                class Range {
                    static int choose(int n, boolean ready, boolean backup) {
                        if (n < 10) return -1;
                        if (!(n >= 50 && (ready || backup))) return 1;
                        return 2;
                    }
                }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "choose");
        var selection = new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE));
        var traces = new StrategyScenarioPlanner().plan(method, selection, List.of()).stream()
                .filter(s -> s.getCoveredBranches().stream().anyMatch(condition -> condition.contains("ready")))
                .map(TestScenario::getInputValues).toList();
        assertEquals(traces.toString(), 4, traces.size());
        for (var values : traces) assertTrue(Integer.parseInt(values.get("n")) >= 10);
        assertTrue(traces.stream().anyMatch(v -> Integer.parseInt(v.get("n")) < 50 && !v.containsKey("ready")));
        assertTrue(traces.stream().anyMatch(v -> Integer.parseInt(v.get("n")) >= 50 && "true".equals(v.get("ready")) && !v.containsKey("backup")));
        for (String backup : List.of("false", "true")) {
            assertTrue(traces.stream().anyMatch(v -> Integer.parseInt(v.get("n")) >= 50 && "false".equals(v.get("ready")) && backup.equals(v.get("backup"))));
        }
    }

    public void testUnsupportedOrContradictoryCompoundConditionsDoNotInventPositiveInputs() {
        var selection = new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE));
        var planner = new StrategyScenarioPlanner();
        var unsupported = new JavaSourceAnalyzer().analyze(
                "class C { int f(boolean ready, String s) { if (ready || s.trim().isEmpty()) return 1; return 2; } }", "f");
        var notes = planner.plan(unsupported, selection, List.of());
        assertTrue(notes.stream().anyMatch(TestScenario::isRequiresModelPlanning));
        assertTrue(notes.stream().noneMatch(s -> !s.getInputValues().isEmpty()));

        var impossible = new JavaSourceAnalyzer().analyze(
                "class C { int f(int n) { if (n < 0 && n > 2) return 1; return 2; } }", "f");
        var scenarios = planner.plan(impossible, selection, List.of());
        assertTrue(scenarios.stream().anyMatch(s -> s.getType().equals("BRANCH_REASON") && s.getDescription().contains("可达性")));
        assertTrue(scenarios.stream().noneMatch(s -> s.getCoveredBranches().contains(impossible.getBranches().get(0).getCondition())));
    }

    public void testIdenticalConcreteInputsExtendTheEarlierTraceWithoutLosingItsGoal() {
        var method = new JavaSourceAnalyzer().analyze(
                "class C { int f(int n) { if (n < 0) return -1; if (n == 0) return 0; return 1; } }", "f");
        var scenarios = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertEquals(3, scenarios.size());
        var zero = scenarios.stream().filter(s -> "0".equals(s.getInputValues().get("n"))).findFirst().orElseThrow();
        assertEquals(List.of("n >= 0", "n == 0"), zero.getTargetConditions());
        assertEquals(List.of("n >= 0", "n == 0"), zero.getCoveredBranches());
    }

    public void testStringExceptionUsesReachableInputAfterEarlyReturn() throws Exception {
        String source = """
                class Range {
                    static int choose(java.lang.String value) {
                        if (value == null) return 1;
                        if (value.isBlank()) throw new IllegalArgumentException();
                        return 2;
                    }
                }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "choose");
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var exceptions = scenarios.stream().filter(s -> "EXCEPTION".equals(s.getType())).toList();
        assertEquals(1, exceptions.size());
        assertEquals(Set.of(TestStrategy.EXCEPTION_PATHS, TestStrategy.BRANCH_COVERAGE, TestStrategy.EQUIVALENCE_PARTITIONING),
                exceptions.get(0).getStrategies());
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        String code = generator.generate(method, scenarios, new MockStrategy()).getContent();
        assertTrue(code, code.contains("assertThrows(IllegalArgumentException.class"));
        var run = FixtureExecutor.run(code.replace("RangeTest", "FixtureTest") + "\n" + source,
                java.nio.file.Files.createTempDirectory("unitmind-string-exception-"));
        assertTrue(code + run.evidence(), run.green());
    }

    public void testStringPredicatesRejectNullDereferenceAndUnknownReceiver() {
        var selection = new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE));
        var planner = new StrategyScenarioPlanner();
        var invalid = new JavaSourceAnalyzer().analyze(
                "class C { int f(String s) { if (s == null && !s.isEmpty()) return 1; return 2; } }", "f");
        var scenarios = planner.plan(invalid, selection, List.of());
        assertTrue(scenarios.stream().anyMatch(s -> "BRANCH_REASON".equals(s.getType()) && s.getDescription().contains("可达性")));
        assertTrue(scenarios.stream().noneMatch(s -> s.getInputValues().containsValue("null")));
        var unknown = new JavaSourceAnalyzer().analyze(
                "class C { int f(Basket b) { if (b == null || b.isEmpty()) return 1; return 2; } }", "f");
        var unsupported = planner.plan(unknown, selection, List.of());
        assertTrue(unsupported.stream().anyMatch(TestScenario::isRequiresModelPlanning));
        assertTrue(unsupported.stream().allMatch(s -> s.getInputValues().isEmpty()));
    }

    public void testReversedComparisonsPreserveDirectionAndThresholdNeighbors() throws Exception {
        String source = "class C { static int f(long n, boolean ok) { if (5L >= (n)) throw new IllegalArgumentException(); if (true == ok) return 1; return 2; } }";
        var method = new JavaSourceAnalyzer().analyze(source, "f");
        var planner = new StrategyScenarioPlanner();
        var boundary = planner.plan(method, new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)), List.of());
        var types = new HashMap<String, String>();
        for (var scenario : boundary) types.put(scenario.getInputValues().get("n"), scenario.getType());
        assertEquals(Map.of("4L", "EXCEPTION", "5L", "EXCEPTION", "6L", "BOUNDARY"), types);
        var branches = planner.plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)), List.of());
        for (String flag : List.of("false", "true")) {
            assertTrue(branches.stream().anyMatch(s -> Map.of("n", "6L", "ok", flag).equals(s.getInputValues())));
        }
        new TestDataGenerator().enrich(method);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        String code = generator.generate(method, scenarios, new MockStrategy()).getContent();
        var run = FixtureExecutor.run(code.replace("CTest", "FixtureTest") + "\n" + source,
                java.nio.file.Files.createTempDirectory("unitmind-reversed-guard-"));
        assertTrue(code + run.evidence(), run.green());
    }

    public void testStrategyInputsReachGenerationRepairAndCoveragePrompts() {
        var request = new LlmGenerationRequest(); request.setTestStrategies(new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)));
        request.setScenarios(plan(TestStrategy.BOUNDARY_VALUE)); var builder = new LlmPromptBuilder();
        for (String prompt : List.of(builder.userPrompt(request), builder.repairPrompt(request), builder.coveragePrompt(request), builder.classRepairPrompt(request))) {
            assertTrue(prompt, prompt.contains("\"testStrategies\"")); assertTrue(prompt, prompt.contains("BOUNDARY_VALUE"));
            assertTrue(prompt, prompt.contains("\"inputValues\""));
        }
    }
}
