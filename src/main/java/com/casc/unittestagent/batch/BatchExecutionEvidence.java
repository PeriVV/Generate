package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;

/** Common final-candidate proof used by queue summaries and archives; displayed status alone is not proof. */
public final class BatchExecutionEvidence {
    public record Assessment(BatchItemStatus status, boolean compileVerified, boolean junitVerified,
                              boolean coverageVerified, Double lineCoverage, Double branchCoverage,
                              int repairRounds, int explorationRounds, String message) { }
    private BatchExecutionEvidence() { }

    public static Assessment assess(GenerationResult result, String sourceHash) {
        String code = result == null || result.getGeneratedTestFile() == null ? "" : result.getGeneratedTestFile().getContent();
        var quality = code == null || code.isBlank() ? TestQualityReport.empty()
                : com.casc.unittestagent.validation.TestQualityAnalyzer.assess(result, code);
        return assess(result, sourceHash, quality);
    }

    public static Assessment assess(GenerationResult result, String sourceHash, TestQualityReport quality) {
        if (result == null || result.getGeneratedTestFile() == null
                || result.getGeneratedTestFile().getContent() == null || result.getGeneratedTestFile().getContent().isBlank())
            return new Assessment(BatchItemStatus.FAILED, false, false, false, null, null, 0, 0,
                    result == null || result.getWarnings().isEmpty() ? "未生成测试候选。" : String.join("；", result.getWarnings()));
        String code = result.getGeneratedTestFile().getContent(), rawHash = CodeFingerprint.sha256(code);
        var runtime = result.getRuntimeValidationReport(); var coverage = result.getCoverageReport();
        boolean compiled = result.getValidationResult().isPassedFor(rawHash);
        boolean junit = sourceHash != null && !sourceHash.isBlank() && runtime.isPassedFor(rawHash, sourceHash);
        var measured = coverage.getGenerated();
        var evidence = measured.getCandidateEvidence() == null ? coverage.getCandidateEvidence() : measured.getCandidateEvidence();
        boolean usableMeasurementStatus = coverage.getStatus() == CoverageStatus.PASSED
                || coverage.getStatus() == CoverageStatus.BELOW_THRESHOLD;
        boolean measuredCurrent = usableMeasurementStatus && sourceHash != null && sourceHash.equals(coverage.getSourceHash())
                && measured.isAvailable() && measured.getLine().isApplicable()
                && evidence != null && evidence.matches(rawHash, sourceHash)
                && measured.getExecution().isFullySuccessful()
                && (coverage.getCodeHash().isBlank() || coverage.getCodeHash().equals(rawHash)
                    || coverage.getCodeHash().equals(normalizedHash(code)));
        int repairs = coverage.getWorkflowRepairRounds() >= 0 ? coverage.getWorkflowRepairRounds()
                : runtime.getRuntimeRepairRounds() + coverage.getRepairRounds();
        int explorations = coverage.getExplorationRounds();
        Double line = measuredCurrent && measured.getLine().isApplicable() ? measured.getLine().getRate() : null;
        Double branch = measuredCurrent && measured.getBranch().isApplicable() ? measured.getBranch().getRate() : null;
        BatchItemStatus status;
        String message;
        boolean targetMet = (!Double.isFinite(coverage.getLineThreshold()) || measured.getLine().getRate() >= coverage.getLineThreshold())
                && (!measured.getBranch().isApplicable() || !Double.isFinite(coverage.getBranchThreshold())
                    || measured.getBranch().getRate() >= coverage.getBranchThreshold());
        if (compiled && junit && measuredCurrent && targetMet && coverage.getStatus() == CoverageStatus.PASSED) {
            status = BatchItemStatus.VERIFIED;
            message = "最终候选已通过完整 JUnit，所选方法覆盖率已达标。补测 " + explorations + " 轮。";
        } else if (compiled && junit && measuredCurrent && coverage.getStatus() == CoverageStatus.BELOW_THRESHOLD) {
            status = BatchItemStatus.BELOW_TARGET;
            message = "最终候选已通过完整 JUnit，所选方法覆盖率低于目标。补测 " + explorations + " 轮。";
        } else if (compiled && junit && coverage.getStatus() == CoverageStatus.NOT_RUN
                && runtime.getCandidateEvidence() != null && runtime.getCandidateEvidence().matches(rawHash, sourceHash)
                && result.getValidationResult().getCandidateEvidence() != null
                && runtime.getCandidateEvidence().identity().equals(result.getValidationResult().getCandidateEvidence().identity())) {
            status = BatchItemStatus.TEST_PASSED; message = "完整 JUnit 通过，可审阅；覆盖率未测量。";
        } else if (compiled && runtime.getStatus() == ClassJUnitStatus.NOT_RUN && coverage.getStatus() == CoverageStatus.NOT_RUN) {
            status = BatchItemStatus.COMPILED; message = "仅编译通过；完整 JUnit 与覆盖率尚未验证。";
        } else {
            status = BatchItemStatus.NEEDS_REVIEW;
            message = "自动流程已结束，运行、覆盖率或最终候选证据需要人工复核。";
            if (!runtime.getMessage().isBlank()) message += " JUnit：" + runtime.getMessage();
            if (!coverage.getMessage().isBlank()) message += " 覆盖率：" + coverage.getMessage();
        }
        var incremental=result.getIncrementalReport();
        if(incremental.isEnabled()) {
            message += " 场景已映射 " + incremental.getCompleted().size() + "/" + incremental.getRequested().size()
                    + "；未完成 " + incremental.getPending().size() + "，待确认 " + incremental.getDeferred().size() + "。";
            if(!incremental.getStopReason().isBlank())message += compiled && junit
                    ? " 后续处理已停止，当前通过版本仍可审阅。" : " 请查看候选诊断。";
        }
        if (!result.getWarnings().isEmpty()) message += " " + String.join("；", result.getWarnings());
        return new Assessment(status, compiled, junit, measuredCurrent, line, branch, repairs, explorations, message);
    }

    /** Coverage-loop report fingerprints canonical Java AST; candidate evidence fingerprints raw executed text. */
    private static String normalizedHash(String source) {
        try { return CodeFingerprint.sha256(StaticJavaParser.parse(source).toString().replace("\r\n", "\n").replace('\r', '\n')); }
        catch (RuntimeException invalid) { return CodeFingerprint.sha256(source); }
    }
}
