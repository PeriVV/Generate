package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.model.CoverageStatus;

/** Frozen audit facts from one completed invocation, even when a human retries the target. */
public record BatchAttemptSnapshot(int number, int wave, String guidance, TestStrategySelection strategies,
                                   BatchItemStatus status, String message, ValidationStatus validationStatus,
                                   ClassJUnitStatus junitStatus, long startedAtMillis, long finishedAtMillis,
                                   BatchTaskPhase phase, CoverageStatus coverageStatus, Double lineCoverage,
                                   Double branchCoverage, int repairRounds, int explorationRounds) {
    public BatchAttemptSnapshot(int number, int wave, String guidance, TestStrategySelection strategies,
                                BatchItemStatus status, String message, ValidationStatus validationStatus,
                                ClassJUnitStatus junitStatus, long startedAtMillis, long finishedAtMillis) {
        this(number, wave, guidance, strategies, status, message, validationStatus, junitStatus,
                startedAtMillis, finishedAtMillis, BatchTaskPhase.FINISHED, CoverageStatus.NOT_RUN, null, null, 0, 0);
    }
}
