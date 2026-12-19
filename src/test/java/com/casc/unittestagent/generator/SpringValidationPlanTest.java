package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;

import java.util.List;
import java.util.Map;
import java.util.Set;

public class SpringValidationPlanTest extends TestCase {
    private static final String SOURCE = """
            package orders;
            import org.springframework.util.StringUtils;
            import org.springframework.validation.BindingResult;
            class OrderRules {
                static final int LIMIT = 4;
                private static final String KEY = "absent";
                void check(OrderForm form, BindingResult problems) {
                    String label = form.getLabel();
                    if (!StringUtils.hasText(label)) problems.rejectValue("label", KEY);
                    else if (label.length() > LIMIT) problems.rejectValue("label", "limit", "too long");
                    if (form.hasInvoice() && form.getInvoiceDate() == null)
                        problems.rejectValue("invoiceDate", "missing");
                }
            }
            """;

    public void testInheritedGetterExactMessagesAndShortCircuit() {
        var result = plan(SOURCE, symbols());
        assertEquals(8, result.getScenarios().size());
        var code = render(result, true);
        var preview = MockSetupPreview.describe(result);
        for (String expected : List.of("OrderForm form = mock(OrderForm.class);",
                "BindingResult problems = mock(BindingResult.class);",
                "when(form.getLabel()).thenReturn(\"aaaa\");",
                "when(form.getLabel()).thenReturn(\"aaaaa\");",
                "verify(problems).rejectValue(\"label\", \"absent\");",
                "verify(problems).rejectValue(\"label\", \"limit\", \"too long\");",
                "verify(problems).rejectValue(\"invoiceDate\", \"missing\");",
                "verifyNoMoreInteractions(problems);")) {
            assertTrue(code, code.contains(expected));
            assertTrue(preview, preview.contains(expected));
        }
        assertFalse(code, code.contains("assertDoesNotThrow"));
        var warnings = new GeneratedTestCodePostProcessor().process(code, result.getMethodModel()).getWarnings();
        assertFalse(warnings.toString(), warnings.stream().anyMatch(w -> w.contains("rejectValue")));
        var skip = result.getScenarios().stream().filter(s -> s.getMethodNameEn().contains("Skip")).findFirst().orElseThrow();
        result.setScenarios(List.of(skip));
        String skipped = render(result, true);
        assertTrue(skipped, skipped.contains("when(form.hasInvoice()).thenReturn(false);"));
        assertFalse(skipped, skipped.contains("form.getInvoiceDate()") || skipped.contains("rejectValue("));
    }

    public void testNoMockitoDisabledOrEditedScenariosCannotLeaveAFalsePass() {
        var result = plan(SOURCE, symbols());
        assertFalse(render(result, false).contains("    @Test"));
        for (var item : result.getMockStrategy().getStrategyItems()) {
            item.setGenerate(false);
            assertFalse(render(result, true).contains("    @Test"));
            assertFalse(MockSetupPreview.describe(result).contains("verify("));
            assertTrue(MockSetupPreview.generationNotes(result).isEmpty());
            item.setGenerate(true);
        }
        var scenario = result.getScenarios().get(0);
        result.setScenarios(List.of(scenario));
        scenario.setInputValues(Map.of("problems", "null"));
        assertFalse(render(result, true).contains("    @Test"));
        scenario.setInputValues(Map.of());
        scenario.setTargetConditions(List.of("other"));
        assertFalse(render(result, true).contains("    @Test"));
        assertTrue(MockSetupPreview.describe(result).contains("重新规划"));
    }

    public void testChangedRuleOrTypeEvidenceInvalidatesOldCases() {
        var result = plan(SOURCE, symbols());
        var missing = result.getScenarios().stream().filter(s -> s.getMethodNameEn().contains("MissingLabel"))
                .findFirst().orElseThrow();
        result.setScenarios(List.of(missing));
        result.setMethodModel(analyze(SOURCE.replace("\"absent\"", "\"newCode\"")));
        assertFalse(render(result, true).contains("    @Test"));
        result.setMethodModel(analyze(SOURCE));
        var getter = result.getSymbolSnapshot().getTypes().get(1).getMethods().get(0);
        getter.setFinalMethod(true);
        assertFalse(render(result, true).contains("    @Test"));
        getter.setFinalMethod(false);
        getter.setReturnType("java.lang.Integer");
        assertFalse(render(result, true).contains("    @Test"));
    }

    public void testRequiresKnownApiCompleteControlFlowAndSafeBoundary() {
        for (String other : List.of(
                SOURCE.replace("org.springframework.validation", "other.validation"),
                SOURCE.replace("org.springframework.util", "other.util"),
                SOURCE.replace("final String KEY", "String KEY"),
                SOURCE.replace("LIMIT = 4", "LIMIT = 2147483647"),
                SOURCE.replace("> LIMIT", ">= LIMIT"),
                SOURCE.replace("form.getLabel()", "form.getLabel().trim()"),
                SOURCE.replace("form.hasInvoice() &&", "form.hasInvoice() ||"),
                SOURCE.replace("problems.rejectValue(\"invoiceDate\"", "other.rejectValue(\"invoiceDate\""),
                SOURCE.replace("String label =", "audit(); String label ="),
                SOURCE.replace("\"limit\", \"too long\"", "\"limit\", label"))) {
            assertTrue(other, SpringValidationPlan.find(analyze(other), symbols()).isEmpty());
        }
        assertTrue(SpringValidationPlan.find(analyze(SOURCE), null).isEmpty());
        var finalType = symbols();
        finalType.getTypes().get(0).setFinalType(true);
        assertTrue(SpringValidationPlan.find(analyze(SOURCE), finalType).isEmpty());
    }

    public void testOnlySelectedStrategiesAndStableNames() {
        var method = analyze(SOURCE);
        for (var strategy : TestStrategy.values()) {
            var cases = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(strategy)), symbols());
            assertEquals(strategy == TestStrategy.EXCEPTION_PATHS, cases.isEmpty());
            assertTrue(cases.stream().allMatch(s -> s.getStrategies().equals(Set.of(strategy))));
            assertEquals(cases.size(), cases.stream().map(TestScenario::getMethodNameEn).distinct().count());
        }
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static GenerationResult plan(String source, ProjectSymbolSnapshot symbols) {
        var method = analyze(source);
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setSymbolSnapshot(symbols);
        result.setScenarios(new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols));
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        return result;
    }

    private static String render(GenerationResult result, boolean mockito) {
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(mockito);
        return generator.generate(result.getMethodModel(), result.getScenarios(),
                result.getMockStrategy(), result.getSymbolSnapshot()).getContent();
    }

    private static ProjectSymbolSnapshot symbols() {
        var symbols = new ProjectSymbolSnapshot();
        var form = new TypeSymbol();
        form.setQualifiedName("orders.OrderForm");
        form.setSuperTypes(List.of("orders.BaseForm"));
        form.setMethods(List.of(getter("hasInvoice", "boolean"), getter("getInvoiceDate", "java.time.LocalDate")));
        var parent = new TypeSymbol();
        parent.setQualifiedName("orders.BaseForm");
        parent.setMethods(List.of(getter("getLabel", "java.lang.String")));
        symbols.setTypes(List.of(form, parent));
        return symbols;
    }

    private static CallableSymbol getter(String name, String type) {
        var method = new CallableSymbol();
        method.setName(name);
        method.setReturnType(type);
        method.setVisibility("public");
        return method;
    }
}
