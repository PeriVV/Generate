package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

public class CheckedProductPlanTest {
    private static final String AREA = """
            class Geometry {
                static int area(int width, int height) {
                    long full = height * (long) width;
                    if (Integer.MAX_VALUE < full || full < Integer.MIN_VALUE)
                        throw new ArithmeticException("outside range " + full);
                    return (int) full;
                }
            }
            """;

    private static final String COPIES = """
            import static com.google.common.base.Preconditions.checkArgument;
            import static com.google.common.base.Preconditions.checkNotNull;
            class Padding {
                static String make(String unit, int times) {
                    checkNotNull(unit);
                    if (times <= 1) {
                        checkArgument(times >= 0);
                        return times == 0 ? "" : unit;
                    }
                    int width = unit.length();
                    long total = (long) times * width;
                    int capacity = (int) total;
                    if (total != capacity) throw new IllegalArgumentException("too large");
                    char[] buf = new char[capacity];
                    unit.getChars(0, width, buf, 0);
                    int p;
                    for (p = width; p < capacity - p; p <<= 1)
                        System.arraycopy(buf, 0, buf, p, p);
                    System.arraycopy(buf, 0, buf, p, capacity - p);
                    return new String(buf);
                }
            }
            """;

    private MethodModel analyze(String source) {
        return new JavaSourceAnalyzer().analyze(source, source.contains("area(") ? "area" : "make");
    }

    @Test
    public void coversBothSignedLimitsAndTheirImmediateNeighbors() {
        for (String source : List.of(AREA, AREA.replace("if (Integer.MAX_VALUE < full || full < Integer.MIN_VALUE)",
                "int small = (int) full; if (small != full)").replace("return (int) full", "return small"))) {
            var method = analyze(source);
            var products = new HashSet<Long>();
            for (var scenario : CheckedProductPlan.scenarios(method)) {
                var inputs = scenario.getInputValues();
                long product = Long.parseLong(inputs.get("width")) * Integer.parseInt(inputs.get("height"));
                products.add(product);
                if (product == (int) product) {
                    assertEquals(Optional.of(String.valueOf(product)), CheckedProductPlan.prepare(method).expected(inputs));
                    assertEquals("RETURN_VALUE", scenario.getOracleKind());
                } else {
                    assertTrue(CheckedProductPlan.prepare(method).expected(inputs).isEmpty());
                    assertEquals("EXCEPTION", scenario.getType());
                    assertEquals(List.of(method.getBranches().get(0).getCondition()), scenario.getCoveredBranches());
                }
            }
            assertTrue(products.toString(), products.containsAll(Set.of(0L, -2147483649L, -2147483648L, 2147483647L, 2147483648L)));
        }
    }

    @Test
    public void eachStrategyHasDeterministicInputsAndHonestLabels() {
        for (var source : List.of(AREA, COPIES)) {
            var method = analyze(source);
            for (var strategy : TestStrategy.values()) {
                var selection = new TestStrategySelection(Set.of(strategy));
                var cases = CheckedProductPlan.scenarios(method, selection);
                assertFalse(source, cases.isEmpty());
                assertTrue(cases.stream().allMatch(s -> s.getStrategies().equals(selection.strategies())));
                assertTrue(cases.stream().allMatch(s -> s.getInputValues().size() == 2 && s.isEnabled()));
                assertEquals(strategy == TestStrategy.EXCEPTION_PATHS,
                        cases.stream().allMatch(s -> s.getType().equals("EXCEPTION")));
                if (strategy == TestStrategy.BRANCH_COVERAGE)
                    assertTrue(cases.stream().anyMatch(s -> s.getType().equals("EXCEPTION")));
            }
        }
    }

    @Test
    public void onlyOverflowInputNarrowsToNegativeSizeEvenIfTheCheckIsRemoved() {
        var method = analyze(COPIES);
        var cases = CheckedProductPlan.scenarios(method);
        int overflows = 0;
        for (TestScenario scenario : cases) {
            var inputs = scenario.getInputValues();
            int count = Integer.parseInt(inputs.get("times"));
            if (count <= 8) continue;
            overflows++;
            assertEquals("EXCEPTION", scenario.getType());
            assertEquals(List.of("total != capacity"), scenario.getCoveredBranches());
            assertEquals("\"ab\"", inputs.get("unit"));
            assertEquals(Integer.MIN_VALUE, count * 2);
            assertTrue(CheckedProductPlan.prepare(method).expected(inputs).isEmpty());
        }
        assertEquals(1, overflows);
        assertTrue(CheckedProductPlan.prepare(method).expected(Map.of("unit", "\"x\"", "times", "2147483647")).isEmpty());
        var negative = cases.stream().filter(s -> "-1".equals(s.getInputValues().get("times"))).findFirst().orElseThrow();
        assertEquals(Optional.of("IllegalArgumentException"), CheckedProductPlan.prepare(method).exceptionType(negative));
        negative.setInputValues(Map.of("unit", "\"ab\"", "times", "1"));
        assertTrue(CheckedProductPlan.prepare(method).exceptionType(negative).isEmpty());
    }

    @Test
    public void refusesToEmitStaleInputsThatWouldAllocateALargeArray() {
        var method = analyze(COPIES);
        var overflow = new TestScenarioPlanner().plan(method).stream()
                .filter(s -> s.getCoveredBranches().contains("total != capacity")).findFirst().orElseThrow();
        assertFalse(CheckedProductPlan.prepare(method).invalidInputs(overflow));
        var changed = analyze(COPIES.replace("total != capacity", "total == capacity"));
        assertTrue(CheckedProductPlan.prepare(changed).invalidInputs(overflow));
        overflow.setInputValues(Map.of("unit", "\"x\"", "times", "1073741824"));
        assertTrue(CheckedProductPlan.prepare(method).invalidInputs(overflow));
        var candidates = List.of(overflow);
        var code = new JUnitMockitoTestGenerator().generate(method, candidates,
                new MockStrategyPlanner().plan(method, candidates)).getContent();
        assertFalse(code, code.contains("1073741824"));
        assertFalse(code, code.contains("Padding.make("));
        assertTrue(code, code.contains("重新规划"));
    }

    @Test
    public void rejectsUnprovenProductsOrAllocationsWithoutEmittingLargeCounts() {
        for (String source : List.of(
                AREA.replace("(long) width", "width"),
                AREA.replace("height * (long) width", "(long) (width * height)"),
                AREA.replace("(long) width", "(long) height"),
                AREA.replace("||", "&&"),
                AREA.replace("full < Integer.MIN_VALUE", "full <= Integer.MIN_VALUE"),
                "import local.Integer;\n" + AREA,
                AREA.replace("return (int) full", "return (int) full + 1"),
                COPIES.replace("int width =", "char[] early = new char[times]; int width ="),
                COPIES.replace("total != capacity", "total == capacity"),
                COPIES.replace("new char[capacity]", "new char[times]"),
                COPIES.replace("checkArgument(times >= 0)", "checkArgument(times > 0)"),
                COPIES.replace("times == 0", "times() == 0"),
                COPIES.replace("com.google.common.base.Preconditions", "local.Checks"),
                COPIES.replace("IllegalArgumentException", "UnknownException"),
                "import local.System;\n" + COPIES,
                COPIES.replace("new String(buf)", "unit"),
                COPIES.replace("buf, p, p", "buf, 0, p"),
                COPIES.replace("long total =", "times--; long total ="),
                COPIES.replace("\"too large\"", "new String(new char[times])"))) {
            var method = analyze(source);
            assertTrue(source, CheckedProductPlan.scenarios(method).isEmpty());
            assertTrue(source, CheckedProductPlan.prepare(method).expected(Map.of("unit", "\"ab\"", "times", "3",
                    "height", "2", "width", "5")).isEmpty());
        }
    }
}
