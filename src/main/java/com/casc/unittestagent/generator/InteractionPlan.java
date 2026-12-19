package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** The planner, preview and renderer must agree on the same source-backed interaction. */
interface InteractionPlan {
    List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection);
    Optional<MockInteraction> match(TestScenario scenario, Predicate<DependencyModel> enabled);

    static Optional<? extends InteractionPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        var retry = RetryMockPlan.find(method, symbols);
        if (retry.isPresent()) return retry;
        var reads = SequentialReadPlan.find(method, symbols);
        if (reads.isPresent()) return reads;
        return VoidDelegationPlan.find(method, symbols);
    }

    static boolean applies(TestScenario scenario) {
        return RetryMockPlan.applies(scenario) || SequentialReadPlan.applies(scenario)
                || VoidDelegationPlan.applies(scenario);
    }
}
