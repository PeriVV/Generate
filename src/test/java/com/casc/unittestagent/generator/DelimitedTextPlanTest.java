package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class DelimitedTextPlanTest extends TestCase {
    // Constructor slots deliberately differ from field order. No project-specific names.
    private static final String SOURCE = """
            class Fixture {
                private final String begin, finish;
                private final Mapper mapper;
                Fixture(String right, Mapper service, String left) {
                    this.begin = left;
                    this.finish = right;
                    this.mapper = service;
                }
                public String expand(String line) {
                    int left = line.indexOf(begin);
                    if (left < 0) return line;
                    int cursor = left + begin.length();
                    int right = line.indexOf(finish, cursor);
                    if (right < 0) return line;
                    StringBuilder out = new StringBuilder();
                    out.append(mapper.resolve(line.substring(cursor, right)));
                    return out.toString();
                }
            }
            interface Mapper { String resolve(String text); }
            """;

    public void testConstructorOrderAndCallbackArgumentAreExecutableAndObservable() throws Exception {
        var result = plan(SOURCE, TestStrategySelection.defaults());
        assertEquals(1, result.getScenarios().size());
        String code = generate(result);
        String preview = MockSetupPreview.describe(result);
        for (var evidence : List.of("new Fixture(\"value1\", mapper, \"value3\")", "line = \"value3alphavalue1\"",
                "when(mapper.resolve(\"alpha\")).thenReturn(\"resolvedA\")")) {
            assertTrue(code, code.contains(evidence));
            assertTrue(preview, preview.contains(evidence));
        }
        assertTrue(code, code.contains("assertEquals(\"resolvedA\""));
        var root = Files.createTempDirectory("unitmind-substring-");
        try {
            var run = FixtureExecutor.run(code + "\n" + SOURCE, root.resolve("good"));
            assertTrue(code + run.evidence(), run.green());
            assertEquals(code, 1, run.passed());
            // Negative control. A production regression changing the callback input must fail.
            var changed = SOURCE.replace("line.substring(cursor, right)", "line.substring(cursor + 1, right)");
            var broken = FixtureExecutor.run(code + "\n" + changed, root.resolve("changed"));
            assertTrue(broken.evidence(), broken.compiled());
            assertEquals(broken.evidence(), 1, broken.failed());
            assertTrue(broken.evidence(), broken.evidence().contains("resolvedA"));
        } finally {
            FileUtil.delete(root.toFile());
        }
    }

    public void testBranchOnlyAndUserEditsCannotReuseAnOldAnswer() {
        var result = plan(SOURCE, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertEquals(1, result.getScenarios().size());
        assertTrue(generate(result).contains("when(mapper.resolve("));
        result.getScenarios().get(0).setInputValues(Map.of("line", "\"edited\""));
        assertFalse(generate(result).contains("when(mapper.resolve("));
        assertFalse(MockSetupPreview.generationNotes(result).contains("when(mapper.resolve("));
        assertTrue(MockSetupPreview.describe(result).contains("输入已变化"));
        var disabled = plan(SOURCE, TestStrategySelection.defaults());
        disabled.getMockStrategy().getStrategyItems().forEach(item -> item.setGenerate(false));
        assertFalse(generate(disabled).contains("when(mapper.resolve("));
        assertFalse(MockSetupPreview.describe(disabled).contains("when(mapper.resolve("));
    }

    public void testDeclinesUnprovenTransformationsAndMissingOrNonStringSignatures() {
        for (String source : List.of(
                SOURCE.replace("String resolve", "int resolve"),
                SOURCE.substring(0, SOURCE.indexOf("interface Mapper")),
                SOURCE.replace("substring(cursor, right)", "substring(cursor + 1, right)"),
                SOURCE.replace("out.append(", "out.append(\"prefix\"); out.append("),
                SOURCE.replace("return out", "out.reverse(); return out"),
                SOURCE.replace("StringBuilder out", "cursor++; StringBuilder out"),
                SOURCE.replace("StringBuilder out", "right -= 1; StringBuilder out"),
                SOURCE.replace("StringBuilder out", "cursor = 1; StringBuilder out"),
                SOURCE.replace("int left =", "line = line.trim(); int left ="),
                SOURCE.replace("line.indexOf(finish, cursor)", "line.indexOf(begin, cursor)"),
                SOURCE.replace("out.append(mapper", "mapper.resolve(line); out.append(mapper"),
                SOURCE.replace("return out.toString()", "return out.toString().trim()"))) {
            assertTrue(source, plan(source, TestStrategySelection.defaults()).getScenarios().isEmpty());
        }
    }

    private GenerationResult plan(String source, TestStrategySelection selection) {
        var method = new JavaSourceAnalyzer().analyze(source, "expand");
        assertNotNull(source, method);
        new TestDataGenerator().enrich(method);
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setScenarios(new TestScenarioPlanner().plan(method, selection).stream()
                .filter(DelimitedTextPlan::applies).toList());
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        return result;
    }

    private String generate(GenerationResult result) {
        return new JUnitMockitoTestGenerator().generate(result.getMethodModel(), result.getScenarios(),
                result.getMockStrategy()).getContent();
    }
}
