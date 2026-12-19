package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestQualityReport;
import java.util.List;

/** Immutable UI facts; the mutable generation model is never part of event delivery. */
public record BatchItemSnapshot(BatchTarget target, BatchItemStatus status, int attempt, int wave,
                                String guidance, TestStrategySelection strategies, String message,
                                ValidationStatus validationStatus, ClassJUnitStatus junitStatus,
                                boolean hasResult, long startedAtMillis, long finishedAtMillis,
                                List<BatchAttemptSnapshot> attempts, BatchTaskPhase phase, CoverageStatus coverageStatus,
                                Double lineCoverage, Double branchCoverage, int repairRounds, int explorationRounds,
                                String candidateCodeHash, CandidateView candidate) {
    public BatchItemSnapshot { attempts = List.copyOf(attempts); candidateCodeHash = candidateCodeHash == null ? "" : candidateCodeHash; }
    public record CandidateView(long revision, int passed, int found, TestQualityReport quality) {
        public static final CandidateView EMPTY = new CandidateView(0, 0, 0, TestQualityReport.empty());

        public static CandidateView from(long revision, GenerationResult result) {
            if (result == null || result.getGeneratedTestFile() == null) return EMPTY;
            var execution = result.getRuntimeValidationReport().getFinalExecution();
            return new CandidateView(revision, execution.getSucceeded(), execution.getFound(), result.getTestQualityReport());
        }
    }

    public BatchItemSnapshot(BatchTarget target, BatchItemStatus status, int attempt, int wave,
            String guidance, TestStrategySelection strategies, String message, ValidationStatus validationStatus,
            ClassJUnitStatus junitStatus, boolean hasResult, long startedAtMillis, long finishedAtMillis,
            List<BatchAttemptSnapshot> attempts, BatchTaskPhase phase, CoverageStatus coverageStatus,
            Double lineCoverage, Double branchCoverage, int repairRounds, int explorationRounds, String candidateCodeHash) {
        this(target, status, attempt, wave, guidance, strategies, message, validationStatus, junitStatus, hasResult,
                startedAtMillis, finishedAtMillis, attempts, phase, coverageStatus, lineCoverage, branchCoverage,
                repairRounds, explorationRounds, candidateCodeHash, CandidateView.EMPTY);
    }
    public BatchItemSnapshot(BatchTarget target, BatchItemStatus status, int attempt, int wave,
            String guidance, TestStrategySelection strategies, String message, ValidationStatus validationStatus,
            ClassJUnitStatus junitStatus, boolean hasResult, long startedAtMillis, long finishedAtMillis,
            List<BatchAttemptSnapshot> attempts, BatchTaskPhase phase, CoverageStatus coverageStatus,
            Double lineCoverage, Double branchCoverage, int repairRounds, int explorationRounds) {
        this(target,status,attempt,wave,guidance,strategies,message,validationStatus,junitStatus,hasResult,startedAtMillis,
                finishedAtMillis,attempts,phase,coverageStatus,lineCoverage,branchCoverage,repairRounds,explorationRounds, "");
    }
    public BatchItemSnapshot(BatchTarget target, BatchItemStatus status, int attempt, int wave,
                             String guidance, TestStrategySelection strategies, String message,
                             ValidationStatus validationStatus, ClassJUnitStatus junitStatus,
                             boolean hasResult, long startedAtMillis, long finishedAtMillis, List<BatchAttemptSnapshot> attempts) {
        this(target, status, attempt, wave, guidance, strategies, message, validationStatus, junitStatus, hasResult,
                startedAtMillis, finishedAtMillis, attempts, status == BatchItemStatus.QUEUED ? BatchTaskPhase.QUEUED
                        : status == BatchItemStatus.RUNNING ? BatchTaskPhase.GENERATING : BatchTaskPhase.FINISHED,
                CoverageStatus.NOT_RUN, null, null, 0, 0);
    }
}
