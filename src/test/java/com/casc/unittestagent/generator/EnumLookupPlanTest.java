package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

public class EnumLookupPlanTest extends TestCase {
    private static final String SOURCE = """
            class Fixture {
                static int resolve(String code) {
                    if (null == code) return -17;
                    try {
                        return Mode.valueOf(code.toUpperCase(java.util.Locale.ROOT)).getCode();
                    } catch (IllegalArgumentException unknown) {
                        try {
                            int value = Integer.parseInt(code);
                            for (Mode item : Mode.values()) {
                                if (value == item.getCode()) return value;
                            }
                            throw new IllegalArgumentException(code);
                        } catch (NumberFormatException invalid) {
                            throw new IllegalArgumentException(code, invalid);
                        }
                    }
                }
            }
            enum Mode {
                SMALL(Integer.MIN_VALUE), MEDIUM(0), OTHER(0), HUGE(Integer.MAX_VALUE);
                private final int id;
                Mode(int id) { this.id = id; }
                public int getCode() { return id; }
                public static int getCode(Mode mode) { return -2; }
            }
            """;

    public void testExtremeAndDuplicateCodesAndTheWrongExceptionSubtype() throws Exception {
        var symbols = symbols();
        var method = analyze(SOURCE);
        var cases = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols);
        String code = generate(method, cases, symbols);
        assertTrue(code, code.contains("assertEquals(Mode.SMALL.getCode(), result)"));
        assertTrue(code, code.contains("Integer.toString(Mode.HUGE.getCode())"));
        assertTrue(code, code.contains("assertEquals(-17, result)"));
        var original = execute(code, SOURCE);
        assertTrue(code + original.evidence(), original.green());
        assertEquals(5, original.passed());
        // NumberFormatException is a subtype of IllegalArgumentException. The wrapper is part of the contract.
        var broken = execute(code, SOURCE.replace("throw new IllegalArgumentException(code, invalid);", "throw invalid;"));
        assertEquals(broken.evidence(), 4, broken.passed());
        assertEquals(broken.evidence(), 1, broken.failed());
        assertTrue(broken.evidence(), broken.evidence().contains("NumberFormatException"));
    }

    public void testStrategiesSelectDistinctInputsAndRecheckTheCurrentEvidence() {
        var method = analyze(SOURCE);
        var symbols = symbols();
        var counts = Map.of(TestStrategy.BRANCH_COVERAGE, 5, TestStrategy.EQUIVALENCE_PARTITIONING, 4,
                TestStrategy.EXCEPTION_PATHS, 2, TestStrategy.BOUNDARY_VALUE, 1);
        counts.forEach((strategy, count) -> {
            var cases = EnumLookupPlan.scenarios(method, new TestStrategySelection(Set.of(strategy)), symbols);
            assertEquals(strategy.name(), count.intValue(), cases.size());
            assertEquals(count.longValue(), cases.stream().map(TestScenario::getInputValues).distinct().count());
            for (var scenario : cases) {
                assertTrue(scenario.getMethodNameEn().endsWith("ForResolve"));
                assertEquals(Set.of(strategy), scenario.getStrategies());
                assertTrue(EnumLookupPlan.find(method, symbols).flatMap(p -> p.match(scenario)).isPresent());
                assertFalse(EnumLookupPlan.find(method, null).flatMap(p -> p.match(scenario)).isPresent());
                scenario.setInputValues(Map.of("code", "untrusted()"));
                assertFalse(EnumLookupPlan.find(method, symbols).flatMap(p -> p.match(scenario)).isPresent());
            }
            String stale = generate(method, cases, symbols);
            assertFalse(stale, stale.contains("@Test") || stale.contains("untrusted()"));
        });
    }

    public void testRejectsChangedControlFlowAndUnrelatedCalls() {
        for (String source : List.of(
                SOURCE.replace("item.getCode()", "item.ordinal()"),
                SOURCE.replace("Mode.values()", "Other.values()"),
                SOURCE.replace("parseInt(code)", "parseInt(code, 16)"),
                SOURCE.replace("return value;", "return value + 1;"),
                SOURCE.replace("return -17;", "return fallback();"),
                SOURCE.replace("toUpperCase", "toLowerCase"),
                SOURCE.replace("int value =", "audit(); int value ="),
                SOURCE.replace("throw new IllegalArgumentException(code);", "return -1;"),
                SOURCE.replace("code, invalid", "code.trim(), invalid"),
                SOURCE.replace("class Fixture", "import other.Integer; class Fixture"))) {
            assertTrue(source, EnumLookupPlan.scenarios(analyze(source), TestStrategySelection.defaults(), symbols()).isEmpty());
        }
    }

    public void testRefusesMissingAmbiguousMutableOrInaccessibleSymbols() {
        var method = analyze(SOURCE);
        var symbols = symbols();
        var type = symbols.getTypes().get(0);
        var getter = type.getMethods().get(0);
        var defaults = TestStrategySelection.defaults();
        var valid = EnumLookupPlan.scenarios(method, defaults, symbols).get(0);
        symbols.setTypes(List.of(type, type));
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        symbols.setTypes(List.of(type));
        type.setEnumConstants(List.of());
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        type.setEnumConstants(List.of("SMALL); doOtherWork();"));
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        type.setEnumConstants(List.of("SMALL"));
        type.setFinalType(false);
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        type.setFinalType(true);
        getter.setVisibility("private");
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        getter.setVisibility("public");
        getter.setReturnType("long");
        assertTrue(EnumLookupPlan.scenarios(method, defaults, symbols).isEmpty());
        getter.setReturnType("int");
        getter.setPropertyReadField("");
        assertTrue(EnumLookupPlan.find(method, symbols).flatMap(p -> p.match(valid)).isEmpty());
        assertFalse(generate(method, List.of(valid), symbols).contains("@Test"));
    }

    public void testTruncatedEnumDoesNotClaimAnUnknownNumber() {
        var symbols = symbols();
        symbols.getTypes().get(0).setEnumConstants(IntStream.range(0, TypeSymbol.ENUM_SAMPLE_LIMIT)
                .mapToObj(i -> "VALUE_" + i).toList());
        var cases = EnumLookupPlan.scenarios(analyze(SOURCE), TestStrategySelection.defaults(), symbols);
        assertEquals(4, cases.size());
        assertTrue(cases.stream().noneMatch(s -> s.getOracleEvidence().endsWith("UnknownCode")));
    }

    private static ProjectSymbolSnapshot symbols() {
        var getter = new CallableSymbol();
        getter.setOwnerQualifiedName("Mode");
        getter.setName("getCode");
        getter.setReturnType("int");
        getter.setPropertyReadField("Mode#id");
        getter.setVisibility("public");
        var type = new TypeSymbol();
        type.setQualifiedName("Mode");
        type.setKind("enum");
        type.setFinalType(true);
        type.setEnumConstants(List.of("SMALL", "MEDIUM", "OTHER", "HUGE"));
        type.setMethods(List.of(getter));
        var snapshot = new ProjectSymbolSnapshot();
        snapshot.setTypes(List.of(type));
        return snapshot;
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "resolve");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static String generate(MethodModel method, List<TestScenario> scenarios, ProjectSymbolSnapshot symbols) {
        var mocks = new MockStrategyPlanner().plan(method, scenarios);
        return new JUnitMockitoTestGenerator().generate(method, scenarios, mocks, symbols).getContent();
    }

    private static FixtureExecutor.Execution execute(String tests, String source) throws Exception {
        var directory = Files.createTempDirectory("unitmind-enum-");
        try {
            return FixtureExecutor.run(tests + "\n" + source, directory);
        } finally {
            FileUtil.delete(directory.toFile());
        }
    }
}
