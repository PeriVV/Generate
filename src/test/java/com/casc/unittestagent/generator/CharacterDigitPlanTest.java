package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;

import java.util.*;

public class CharacterDigitPlanTest extends TestCase {
    private static final String SOURCE = """
            class Reader {
                static int read(int position, char symbol) {
                    int value = Character.digit(symbol, 8);
                    if (value < 0) throw new IllegalArgumentException("bad digit " + symbol + " at " + position);
                    return value;
                }
            }
            """;

    private MethodModel analyze(String source) {
        return new JavaSourceAnalyzer().analyze(source, "read");
    }

    public void testEveryJavaRadixGetsDistinctInputsForBothValidLimitsAndInvalidGuard() {
        for (int radix = Character.MIN_RADIX; radix <= Character.MAX_RADIX; radix++) {
            var method = analyze(SOURCE.replace("symbol, 8", "symbol, " + radix));
            var inputs = new HashSet<String>();
            var decoded = new HashSet<Integer>();
            for (var scenario : CharacterDigitPlan.scenarios(method)) {
                var values = scenario.getInputValues();
                assertEquals(Set.of("symbol", "position"), values.keySet());
                assertEquals("0", values.get("position"));
                String literal = values.get("symbol");
                assertTrue("Duplicate input " + literal + " in radix " + radix, inputs.add(literal));
                int digit = Character.digit(literal.charAt(1), radix);
                decoded.add(digit);
                assertEquals(digit < 0, scenario.getType().equals("EXCEPTION"));
                assertEquals("HIGH", scenario.getOracleConfidence());
                assertEquals(digit < 0 ? Optional.empty() : Optional.of(String.valueOf(digit)),
                        CharacterDigitPlan.expected(method, values));
            }
            assertTrue("Missing limit or invalid input for radix " + radix, decoded.containsAll(Set.of(-1, 0, radix - 1)));
        }
    }

    public void testSelectedStrategiesOnlyGenerateTheirOwnPaths() {
        var method = analyze(SOURCE);
        var planner = new TestScenarioPlanner();
        for (var strategy : TestStrategy.values()) {
            var scenarios = planner.plan(method, new TestStrategySelection(Set.of(strategy)));
            assertTrue(scenarios.stream().allMatch(s -> s.getStrategies().equals(Set.of(strategy))));
            List<String> types = scenarios.stream().map(TestScenario::getType).toList();
            switch (strategy) {
                case EXCEPTION_PATHS -> assertEquals(List.of("EXCEPTION"), types);
                case BOUNDARY_VALUE -> assertEquals(List.of("BOUNDARY", "BOUNDARY", "EXCEPTION"), types);
                case EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE -> assertEquals(List.of("NORMAL", "EXCEPTION"), types);
            }
            var exception = scenarios.get(scenarios.size() - 1);
            assertEquals(List.of("value < 0"), exception.getCoveredBranches());
            assertEquals(List.of("value < 0"), exception.getTargetConditions());
            assertEquals("'8'", exception.getInputValues().get("symbol"));
            if (strategy != TestStrategy.EXCEPTION_PATHS)
                assertEquals(List.of("value >= 0"), scenarios.get(0).getTargetConditions());
        }
    }

    public void testEquivalentSentinelComparisonsAndQualifiedJdkCall() {
        for (String test : List.of("-1 == value", "value == -1", "0 > value", "value <= -1", "-1 >= (value)")) {
            var method = analyze(SOURCE.replace("value < 0", test)
                    .replace("Character.digit(symbol, 8)", "java.lang.Character.digit(symbol, 0x10)"));
            var cases = new TestScenarioPlanner().plan(method);
            assertEquals(test, List.of("'A'", "'0'", "'f'", "'g'"),
                    cases.stream().map(s -> s.getInputValues().get("symbol")).toList());
            assertEquals(Optional.of("15"), CharacterDigitPlan.expected(method, Map.of("symbol", "'F'")));
        }
    }

    public void testExpectedValueUsesActualGeneratedInputAndNeverScenarioText() {
        var method = analyze(SOURCE);
        var normal = new TestScenarioPlanner().plan(method).get(0);
        normal.setInputValues(Map.of("symbol", "'6'", "position", "3"));
        normal.setExpectedAssertions(List.of("return 9999"));
        String code = new JUnitMockitoTestGenerator().generate(method, List.of(normal),
                new MockStrategyPlanner().plan(method, List.of(normal))).getContent();
        assertTrue(code, code.contains("assertEquals(6, result)"));
        assertFalse(code, code.contains("9999"));
        for (String unknown : List.of("'8'", "'x'", "symbol", "nextChar()", "7", "'6' + 1"))
            assertTrue(CharacterDigitPlan.expected(method, Map.of("symbol", unknown)).isEmpty());
    }

    public void testConflictingOrIncompleteEvidenceIsIgnored() {
        for (String source : List.of(
                SOURCE.replace("symbol, 8", "symbol, 1"),
                SOURCE.replace("symbol, 8", "symbol, 37"),
                SOURCE.replace("symbol, 8", "symbol, position"),
                SOURCE.replace("char symbol", "int symbol"),
                SOURCE.replace("Character.digit", "Helper.digit"),
                "import example.Character;\n" + SOURCE,
                SOURCE.replace("value < 0", "value <= 0"),
                SOURCE.replace("value < 0", "value != -1"),
                SOURCE.replace("value < 0", "position == -1"),
                SOURCE.replace("if (", "value++; if ("),
                SOURCE.replace("return value", "return value + 1"),
                SOURCE.replace("throw new", "if (position < 0) throw new"),
                SOURCE.replace("+ position", "+ externalField"),
                SOURCE.replace("+ position", "+ lookup(position)"))) {
            var method = analyze(source);
            assertTrue(source, CharacterDigitPlan.scenarios(method).isEmpty());
            assertTrue(source, CharacterDigitPlan.expected(method, Map.of("symbol", "'1'")).isEmpty());
        }
        var staleBranch = analyze(SOURCE);
        staleBranch.getBranches().get(0).setExceptionType("IllegalStateException");
        assertTrue(CharacterDigitPlan.scenarios(staleBranch).isEmpty());
        var missingGuard = analyze(SOURCE);
        missingGuard.getBranches().get(0).setSafeCondition(null);
        assertTrue(CharacterDigitPlan.scenarios(missingGuard).isEmpty());
    }
}
