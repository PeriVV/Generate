package com.casc.unittestagent.ui.step;

import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;

import java.util.List;
import java.util.Map;

public class ScenarioStepPanelTest extends TestCase {
    public void testUnchangedTokenizerTriggerPreservesThePlannedInput() {
        var method = new JavaSourceAnalyzer().analyze("""
                import java.util.StringTokenizer;
                class Parser {
                    static class Tokens extends StringTokenizer {
                        Tokens(String s) { super(s, ";"); }
                    }
                    String first(Tokens tokens) {
                        if (!tokens.hasMoreTokens()) throw new IllegalArgumentException();
                        return tokens.nextToken();
                    }
                }
                """, "first");
        var scenario = new TestScenarioPlanner().plan(method).stream()
                .filter(s -> s.getOracleEvidence().endsWith("PreserveNext")).findFirst().orElseThrow();
        var expressions = List.copyOf(scenario.getInputExpressions());
        String input = "new Parser.Tokens(\"alpha;beta\")";
        assertFalse(ScenarioStepPanel.applyTrigger(scenario, "tokens=" + input, method));
        assertEquals(Map.of("tokens", input), scenario.getInputValues());
        assertEquals(expressions, scenario.getInputExpressions());
    }

    public void testEditedAssignmentsAndConditionsKeepLiteralSemicolons() {
        var method = new JavaSourceAnalyzer().analyze("class C { void run(String text, char sep) {} }", "run");
        var scene = new TestScenario();
        assertTrue(ScenarioStepPanel.applyTrigger(scene, "text=\"a\\\";b\"; sep=';'", method));
        assertEquals(Map.of("text", "\"a\\\";b\"", "sep", "';'"), scene.getInputValues());
        scene.setCoveredBranches(List.of("original"));
        assertTrue(ScenarioStepPanel.applyTrigger(scene, "text.contains(\";\"); sep == ';'", method));
        assertTrue(scene.getInputValues().isEmpty());
        assertEquals(List.of("text.contains(\";\")", "sep == ';'"), scene.getTargetConditions());
        assertEquals(scene.getTargetConditions(), scene.getCoveredBranches());
    }

    public void testOnlyTopLevelSemicolonsSeparateInputs() {
        String lambda = "run=() -> { log(\";\"); finish(); }";
        String block = "text=\"\"\"\nfirst;second\n\"\"\"";
        String comment = "n=1 /* ; */";
        assertEquals(List.of(lambda, block, comment), ScenarioStepPanel.splitTrigger(
                lambda + "; " + block + "; " + comment + ";"));
    }
}
