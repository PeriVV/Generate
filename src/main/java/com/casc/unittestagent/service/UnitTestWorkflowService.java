package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.model.*;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import com.casc.unittestagent.util.WorkflowBudget;

/** Shared interactive policy. Generation owns repair; delivery only verifies the exact final text. */
public final class UnitTestWorkflowService {
    private final UnitTestGenerationService generation;
    private final boolean incremental;

    public UnitTestWorkflowService(UnitTestGenerationService generation) { this(generation, generation.isIncrementalGenerationEnabled()); }
    public UnitTestWorkflowService(UnitTestGenerationService generation, boolean incremental) {
        this.generation = generation; this.incremental = incremental;
    }

    public GenerationResult generateAndValidate(Project project, PsiFile source, GenerationResult input,
            BooleanSupplier cancelled, CoverageProgressListener progress) {
        return generateAndValidate(project, source, input, cancelled, progress, false);
    }

    public GenerationResult generateAndValidate(Project project, PsiFile source, GenerationResult input,
            BooleanSupplier cancelled, CoverageProgressListener progress, boolean planArtifacts) {
        return generateAndValidate(project, source, input, cancelled, progress, planArtifacts, ignored -> {});
    }

    public GenerationResult generateAndValidate(Project project, PsiFile source, GenerationResult input,
            BooleanSupplier cancelled, CoverageProgressListener progress, boolean planArtifacts,
            java.util.function.Consumer<GenerationResult> ready) {
        if (source != null && input.getMethodModel() != null
                && !input.getMethodModel().getAnalyzedSourceHash().equals(com.intellij.openapi.application.ReadAction.compute(
                        () -> com.casc.unittestagent.util.CodeFingerprint.sha256(source.getText())))) {
            GenerationEvidenceInvalidator.sourceEdited(input, input.getGeneratedTestFile() == null ? "" : input.getGeneratedTestFile().getContent()); return input;
        }
        var listener = progress == null ? CoverageProgressListener.NONE : progress;
        return budgeted(project, input, () -> generate(project, source, input, cancelled, listener, planArtifacts, ready));
    }

    private GenerationResult generate(Project project, PsiFile source, GenerationResult input,
            BooleanSupplier cancelled, CoverageProgressListener listener, boolean planArtifacts,
            java.util.function.Consumer<GenerationResult> ready) {
        try (var stage = WorkflowBudget.current().limitStage(60, "环境预检时限已到（60 秒）")) {
            if (!generation.preflightEnvironment(project, source, input, cancelled, listener)) return input;
        }
        if (!planArtifacts) generation.limitInteractiveRepairs();
        if (input.getScenarios().isEmpty()) generation.planScenarios(input);
        if (input.getMockStrategy() == null) generation.planMockStrategy(input);
        String text = source == null ? "" : com.intellij.openapi.application.ReadAction.compute(source::getText);
        String location = source == null || source.getVirtualFile() == null ? "" : source.getVirtualFile().getPath();
        GenerationContextPlanner.prepare(project, input, text, location, input.getWorkflowReport().getEnvironmentHash());
        if (incremental && input.getMethodModel() != null && generation.isModelGenerationEnabled())
            return new IncrementalGenerationService(generation).generate(project, source, input, cancelled, listener, ready, planArtifacts);
        listener.update("正在生成并编译测试候选...", 0.1);
        var result = planArtifacts ? generation.generateArtifacts(project, source, input)
                : generation.generateTestCode(project, source, input);
        com.casc.unittestagent.util.OperationContext.capture(cancelled).checkCancelled();
        if (result.getGeneratedTestFile() == null || result.getGeneratedTestFile().getContent().isBlank()
                || result.getValidationResult().getStatus() != ValidationStatus.PASSED) return result;
        return generation.runRuntimeValidation(project, source, result, result.getGeneratedTestFile().getContent(),
                cancelled, listener);
    }

    public GenerationResult validateCandidate(Project project, PsiFile source, GenerationResult candidate,
            String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return budgeted(project, candidate, () -> generation.runFinalTestRegression(project, source, candidate, code, cancelled, progress));
    }

    public GenerationResult repairCandidate(Project project, PsiFile source, GenerationResult candidate,
            String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return budgeted(project, candidate, () -> {
            generation.limitInteractiveRepairs();
            return generation.runRuntimeValidation(project, source, candidate, code, cancelled, progress);
        });
    }

    public GenerationResult regenerateAndValidate(Project project, PsiFile source, GenerationResult input,
            String code, String feedback, BooleanSupplier cancelled) {
        return budgeted(project, input, () -> {
            try (var stage = WorkflowBudget.current().limitStage(60, "环境预检时限已到（60 秒）")) {
                if (!generation.preflightEnvironment(project, source, input, cancelled, CoverageProgressListener.NONE)) return input;
            }
            generation.limitInteractiveRepairs();
            try {
                var result = generation.regenerateWithLlmFeedback(project, source, input, code, feedback);
                if (result.getGeneratedTestFile() == null || result.getValidationResult().getStatus() != ValidationStatus.PASSED) return result;
                return generation.runRuntimeValidation(project, source, result, result.getGeneratedTestFile().getContent(), cancelled, CoverageProgressListener.NONE);
            } catch (RuntimeException failure) { throw failure; }
            catch (Exception failure) { throw new IllegalStateException(failure.getMessage(), failure); }
        });
    }

    public GenerationResult measureCoverage(Project project, PsiFile source, GenerationResult input, String code,
            BooleanSupplier cancelled, CoverageProgressListener progress) {
        return budgeted(project, input, () -> generation.measureCoverage(project, source, input, code, cancelled, progress));
    }

    public GenerationResult improveCoverage(Project project, PsiFile source, GenerationResult input, String code,
            BooleanSupplier cancelled, CoverageProgressListener progress, java.util.List<CoverageGap> gaps) {
        return budgeted(project, input, () -> generation.runCoverageLoop(project, source, input, code, cancelled, progress, gaps));
    }

    public GenerationResult resumeWithEvidence(Project project, PsiFile source, GenerationResult input, String code,
            String evidence, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return budgeted(project, input, () -> {
            generation.limitInteractiveRepairs();
            return generation.resumeRuntimeWithEvidence(project, source, input, code, evidence, cancelled, progress);
        });
    }

    public GenerationResult continueScenarios(Project project, PsiFile source, GenerationResult input,
            BooleanSupplier cancelled, CoverageProgressListener progress, java.util.function.Consumer<GenerationResult> ready) {
        return budgeted(project, input, () -> {
            generation.limitInteractiveRepairs();
            return new IncrementalGenerationService(generation).extend(project, source, input,
                    input.getScenarios(), cancelled, progress == null ? CoverageProgressListener.NONE : progress, ready);
        });
    }

    private GenerationResult budgeted(Project project, GenerationResult input, Supplier<GenerationResult> action) {
        var scope = WorkflowBudget.open(generation.newWorkflowBudget());
        GenerationResult result = input;
        try { result = action.get(); scope.budget().check(); return result; }
        catch (com.intellij.openapi.progress.ProcessCanceledException cancelled) {
            if (!scope.budget().isExpired()) throw cancelled;
            String reason;
            try { scope.budget().check(); reason = "任务预算已用完"; }
            catch (WorkflowBudget.Exceeded exhausted) { reason = exhausted.reason(); }
            result.getWorkflowReport().setStopReason(reason);
            result.getWarnings().add(reason + "，已停止自动处理；可审阅现有结果或显式重试。");
            var runtime = result.getRuntimeValidationReport();
            // A timed-out task cannot inherit a previous candidate's successful proof.
            if (!IncrementalGenerationService.passed(project, result)) {
                runtime.setStatus(scope.budget().hasTerminalModelFailure() ? ClassJUnitStatus.NEEDS_REVIEW : ClassJUnitStatus.TEST_FAILED);
                runtime.setStopReason(scope.budget().hasTerminalModelFailure() ? ClassJUnitStopReason.MODEL_ERROR : ClassJUnitStopReason.REPAIR_BUDGET_EXHAUSTED);
                runtime.setMessage(reason + "，本次处理未完成。");
            }
            result.getIncrementalReport().setStopReason(reason);
            return result;
        } finally {
            if(result.getGeneratedTestFile()!=null)result.setTestQualityReport(com.casc.unittestagent.validation.TestQualityAnalyzer.assess(result,result.getGeneratedTestFile().getContent()));
            var report = result.getWorkflowReport();
            report.setModelRequests(scope.budget().requests()); report.setRequestLimit(scope.budget().requestLimit());
            report.setDurationMillis(scope.budget().elapsedMillis()); scope.close();
        }
    }
}
