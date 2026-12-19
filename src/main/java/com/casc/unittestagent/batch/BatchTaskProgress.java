package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.CoverageStatus;

/** Immutable worker progress. Coverage fractions are null until a trustworthy measurement exists. */
public record BatchTaskProgress(BatchTaskPhase phase, CoverageStatus coverageStatus,
                                Double lineCoverage, Double branchCoverage, int repairRounds,
                                int explorationRounds, String message, com.casc.unittestagent.model.GenerationResult candidate) {
    public BatchTaskProgress(BatchTaskPhase phase, CoverageStatus coverageStatus, Double lineCoverage,
            Double branchCoverage, int repairRounds, int explorationRounds, String message) {
        this(phase, coverageStatus, lineCoverage, branchCoverage, repairRounds, explorationRounds, message, null);
    }
    public BatchTaskProgress {
        phase = phase == null ? BatchTaskPhase.ANALYZING : phase;
        coverageStatus = coverageStatus == null ? CoverageStatus.NOT_RUN : coverageStatus;
        lineCoverage = fraction(lineCoverage); branchCoverage = fraction(branchCoverage);
        repairRounds = Math.max(0, repairRounds); explorationRounds = Math.max(0, explorationRounds);
        message = message == null ? "" : message;
        candidate = candidate == null ? null : BatchResultCopies.copy(candidate);
    }
    @Override public com.casc.unittestagent.model.GenerationResult candidate() {
        return candidate == null ? null : BatchResultCopies.copy(candidate);
    }
    public static BatchTaskProgress stage(BatchTaskPhase phase, String message) {
        return new BatchTaskProgress(phase, CoverageStatus.NOT_RUN, null, null, 0, 0, message);
    }
    private static Double fraction(Double value) {
        return value != null && Double.isFinite(value) && value >= 0 && value <= 1 ? value : null;
    }
}
