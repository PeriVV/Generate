package com.casc.unittestagent.model;

/** Runtime success and independent business-contract confirmation are different evidence. */
public enum ScenarioReadiness {
    CONTRACT_BACKED("已有契约依据"), IMPLEMENTATION_DERIVED("实现行为回归草稿"), NEEDS_CONFIRMATION("待确认期望");
    private final String label;
    ScenarioReadiness(String label) { this.label = label; }
    public String label() { return label; }
}
