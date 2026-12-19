package com.casc.unittestagent.model;

import java.util.List;

/** A scoped source reference is not automatically permission to change an Oracle. */
public record ScenarioEvidence(String ref, String kind, String location, String sourceHash,
                               String scenarioId, List<String> expectedAssertions) {
    public ScenarioEvidence { expectedAssertions = expectedAssertions == null ? List.of() : List.copyOf(expectedAssertions); }
}
