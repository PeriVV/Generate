package com.casc.unittestagent.model;

import java.util.Set;
import java.util.stream.Collectors;

/** Immutable per-method generation input, safe to retain in background snapshots. */
public record TestStrategySelection(Set<TestStrategy> strategies) {
    public TestStrategySelection {
        strategies = Set.copyOf(strategies);
        if (strategies.isEmpty()) throw new IllegalArgumentException("至少选择一种测试策略。");
    }
    public static TestStrategySelection defaults() {
        return new TestStrategySelection(Set.of(TestStrategy.EQUIVALENCE_PARTITIONING,
                TestStrategy.BOUNDARY_VALUE, TestStrategy.EXCEPTION_PATHS, TestStrategy.BRANCH_COVERAGE));
    }
    public boolean includes(TestStrategy strategy) { return strategies.contains(strategy); }
    public String summary() { return strategies.stream().sorted().map(TestStrategy::getLabel).collect(Collectors.joining(" / ")); }
}
