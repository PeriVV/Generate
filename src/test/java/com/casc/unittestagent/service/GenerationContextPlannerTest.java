package com.casc.unittestagent.service;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;
import java.util.List;

public class GenerationContextPlannerTest extends TestCase {
    private static final String SOURCE = "class Subject { int value(int n) { return n + 1; } }";
    public void testSourceDraftDoesNotBecomeIndependentContractAndIdsBindInputs() {
        var result = result(); var scenario = scenario("example"); result.setScenarios(List.of(scenario));
        GenerationContextPlanner.prepare(result, SOURCE, "Subject.java:1", "environment");
        assertEquals(ScenarioReadiness.IMPLEMENTATION_DERIVED, scenario.getReadiness());
        assertEquals("PRODUCTION_SOURCE", scenario.getEvidenceReferences().get(0).kind());
        var id = scenario.getScenarioId();
        scenario.setInputValues(java.util.Map.of("n", "2"));
        GenerationContextPlanner.prepare(result, SOURCE, "Subject.java:1", "environment");
        assertFalse(id.equals(scenario.getScenarioId()));
        assertEquals(scenario.getScenarioId(), scenario.getEvidenceReferences().get(0).scenarioId());
    }
    public void testExplicitRequirementAndDuplicateNamesRemainScoped() {
        var result = result(); var a = scenario("example"); a.setOracleEvidence("USER_REQUIREMENT");
        a.setExpectedAssertions(List.of("n=1 must return 2; requirement R1")); result.setScenarios(List.of(a));
        GenerationContextPlanner.prepare(result, SOURCE, "Subject.java:1", "env");
        assertEquals(ScenarioReadiness.CONTRACT_BACKED, a.getReadiness());
        assertEquals(a.getExpectedAssertions(), a.getEvidenceReferences().get(0).expectedAssertions());
        var copy = a.copy(); assertEquals(a.getEvidenceReferences(), copy.getEvidenceReferences());
        result.setScenarios(List.of(a, scenario("example")));
        GenerationContextPlanner.prepare(result, SOURCE, "Subject.java:1", "env");
        assertEquals(ScenarioReadiness.NEEDS_CONFIRMATION, a.getReadiness());
    }
    private GenerationResult result() { var r = new GenerationResult(); r.setMethodModel(new JavaSourceAnalyzer().analyze(SOURCE, "value")); return r; }
    private TestScenario scenario(String name) { var s = new TestScenario(); s.setType("NORMAL"); s.setMethodNameEn(name); return s; }
}
