package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.BatchProcessor;
import com.casc.unittestagent.batch.BatchStaleSourceException;
import com.casc.unittestagent.batch.BatchTarget;
import com.casc.unittestagent.batch.BatchTaskPhase;
import com.casc.unittestagent.batch.BatchTaskProgress;
import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.util.OperationContext;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiManager;

import java.util.Objects;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Per-method unattended generation, guarded JUnit repair and coverage exploration. No project files are written. */
public final class BatchGenerationProcessor implements BatchProcessor {
    private static final Map<Project, java.util.concurrent.locks.ReentrantLock> EXPORT_LOCKS = new WeakHashMap<>();
    private boolean automaticCoverage;
    private boolean measureCoverage = true;
    /** Measurement and model-driven supplementation are independent policies. */
    public BatchGenerationProcessor withMeasurement(boolean enabled) { measureCoverage = enabled; return this; }
    /** Explicit evaluation/advanced mode only. */
    public BatchGenerationProcessor withAutomaticCoverage() { automaticCoverage = true; return this; }
    private final Project project;
    private final LlmConfig config;
    private final CoverageConfig coverageConfig;
    private final Function<BooleanSupplier, UnitTestGenerationService> services;

    public BatchGenerationProcessor(Project project, LlmConfig config) {
        this(project, config, CoverageConfigManager.load(), UnitTestGenerationService::new);
    }

    public BatchGenerationProcessor(Project project, LlmConfig config, CoverageConfig coverageConfig) {
        this(project, config, coverageConfig, UnitTestGenerationService::new);
    }

    /** Injection supports deterministic pipeline tests without external model requests. */
    public BatchGenerationProcessor(Project project, LlmConfig config,
                                    Function<BooleanSupplier, UnitTestGenerationService> services) {
        this(project, config, CoverageConfigManager.load(), services);
    }

    public BatchGenerationProcessor(Project project, LlmConfig config, CoverageConfig coverageConfig,
                                    Function<BooleanSupplier, UnitTestGenerationService> services) {
        this.project = Objects.requireNonNull(project, "project");
        this.config = Objects.requireNonNull(config, "config").copy();
        this.coverageConfig = Objects.requireNonNull(coverageConfig, "coverageConfig").copy();
        this.services = Objects.requireNonNull(services, "services");
    }

    @Override
    public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                                    BooleanSupplier cancelled) throws Exception {
        return process(target, guidance, strategies, cancelled, ignored -> {});
    }

    @Override public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                                    BooleanSupplier cancelled, Consumer<BatchTaskProgress> progress) throws Exception {
        BooleanSupplier cancellation = () -> project.isDisposed() || cancelled != null && cancelled.getAsBoolean();
        var operation = OperationContext.capture(cancellation); operation.checkCancelled();
        // A BatchSession worker is not a Task.Backgroundable thread. PSI reference searches need
        // their own IDE progress context, and cancellation must also reach those deep queries.
        var indicator = new EmptyProgressIndicator();
        try (var background = com.casc.unittestagent.util.WorkLimits.background();
             var watch = operation.watch(indicator::cancel)) {
            try {
                return ProgressManager.getInstance().runProcess((Computable<GenerationResult>)() -> {
                    try { return processUnderProgress(target, guidance, strategies, cancellation, progress); }
                    catch (RuntimeException failure) { throw failure; }
                    catch (Exception failure) { throw new CheckedProcessFailure(failure); }
                }, indicator);
            } catch (CheckedProcessFailure failure) { throw failure.original; }
        }
    }

    private GenerationResult processUnderProgress(BatchTarget target, String guidance, TestStrategySelection strategies,
                                                  BooleanSupplier cancellation, Consumer<BatchTaskProgress> progress) throws Exception {
        var operation = OperationContext.capture(cancellation); operation.checkCancelled();
        emit(progress, BatchTaskProgress.stage(BatchTaskPhase.ANALYZING, "正在分析方法和冻结源码快照。"));
        ensureCurrent(target);
        PsiFile source = ReadAction.compute(() -> {
            var file = BatchTargetCollector.resolveSource(project, target.sourcePath());
            return file == null ? null : PsiManager.getInstance(project).findFile(file);
        });
        if (!(source instanceof PsiJavaFile)) throw new BatchStaleSourceException("目标 Java 文件已移动或不可用，请重新收集：" + target.sourcePath());
        // Services contain mutable generation/environment state; one instance belongs to one job only.
        var generationConfig = config.copy(); var validationConfig = coverageConfig.copy();
        if (!automaticCoverage) {
            generationConfig.setMaxCompileRepairRounds(Math.min(2, generationConfig.getMaxCompileRepairRounds()));
            validationConfig.setMaxRepairRounds(Math.min(2, validationConfig.getMaxRepairRounds()));
        }
        var service = services.apply(cancellation).withLlmConfig(generationConfig).withCoverageConfig(validationConfig)
                .withRuntimeEnvironmentLock(exportLock(project));
        GenerationResult result = service.analyzeTargetMethod(project, source, target.methodSignature());
        operation.checkCancelled();
        if (result.getMethodModel() == null || !target.methodSignature().equals(result.getMethodModel().getMethodId())
                || !target.sourceHash().equals(result.getMethodModel().getAnalyzedSourceHash()))
            throw new BatchStaleSourceException("分析结果与所选方法或源码快照不一致，请重新收集：" + target.displayName());
        result.setTestStrategies(strategies); result.setGenerationGuidance(guidance);
        emit(progress, BatchTaskProgress.stage(BatchTaskPhase.GENERATING, "正在生成并编译测试候选。"));
        GenerationResult runtimeResult = result;
        result = new com.casc.unittestagent.service.UnitTestWorkflowService(service, !automaticCoverage && generationConfig.isIncrementalGeneration()).generateAndValidate(
                project, source, result, cancellation,
                (text, fraction) -> emit(progress, stage(runtimeResult, target, phase(text, BatchTaskPhase.EXECUTING), text)), true,
                ready -> {
                    try { ensureCurrent(target); }
                    catch (BatchStaleSourceException stale) { throw new CheckedProcessFailure(stale); }
                    emit(progress, new BatchTaskProgress(BatchTaskPhase.GENERATING, CoverageStatus.NOT_RUN, null, null,
                            ready.getRuntimeValidationReport().getRuntimeRepairRounds(), 0,
                            "已有通过版本可审阅；待生成 " + ready.getIncrementalReport().getPending().size() + " 个场景。", ready));
                });
        operation.checkCancelled(); ensureCurrent(target);
        if (result.getGeneratedTestFile() == null || result.getGeneratedTestFile().getContent().isBlank()) {
            emit(progress, stage(result, target, BatchTaskPhase.FINISHED, result.getRuntimeValidationReport().getMessage()));
            return result;
        }
        if (result.getRuntimeValidationReport().getStatus() != ClassJUnitStatus.PASSED) {
            recordUnavailableCoverage(result);
            emit(progress, stage(result, target, BatchTaskPhase.FINISHED, result.getRuntimeValidationReport().getMessage()));
            return result;
        }
        if (!automaticCoverage) {
            result.setCoverageReport(CoverageReport.status(CoverageStatus.NOT_RUN));
            if (result.getWorkflowReport().getFirstReadyMillis() < 0) result.getWorkflowReport().setFirstReadyMillis(result.getWorkflowReport().getDurationMillis());
            emit(progress, new BatchTaskProgress(measureCoverage ? BatchTaskPhase.MEASURING : BatchTaskPhase.FINISHED,
                    CoverageStatus.NOT_RUN, null, null, result.getRuntimeValidationReport().getRuntimeRepairRounds(), 0,
                    measureCoverage ? "完整 JUnit 通过，可立即审阅；正在后台测量覆盖率。" : "完整 JUnit 通过；覆盖率尚未测量。", result));
            if (measureCoverage) {
                result = com.casc.unittestagent.service.CandidateMeasurementService.measure(service, coverageConfig, project, source,
                        result, cancellation, (text, fraction) -> emit(progress, BatchTaskProgress.stage(BatchTaskPhase.MEASURING, text)));
                ensureCurrent(target);
            }
            emit(progress, stage(result, target, BatchTaskPhase.FINISHED, result.getCoverageReport().getMessage()));
            return result;
        }
        var runtimeHistory = result.getRuntimeValidationReport();
        var remaining = coverageConfig.copy();
        remaining.setMaxRepairRounds(Math.max(0, coverageConfig.getMaxRepairRounds() - runtimeHistory.getRuntimeRepairRounds()));
        service.withCoverageConfig(remaining);
        GenerationResult coverageResult = result;
        emit(progress, stage(result, target, BatchTaskPhase.MEASURING, "正在采集覆盖率并自动补测。"));
        try {
            result = service.runCoverageLoop(project, source, result, result.getGeneratedTestFile().getContent(), cancellation,
                    (text, fraction) -> {
                        coverageResult.getCoverageReport().setWorkflowRepairRounds(runtimeHistory.getRuntimeRepairRounds()
                                + coverageResult.getCoverageReport().getRepairRounds());
                        emit(progress, stage(coverageResult, target, phase(text, BatchTaskPhase.MEASURING), text));
                    });
        } finally { service.withCoverageConfig(coverageConfig); }
        result.getCoverageReport().setWorkflowRepairRounds(runtimeHistory.getRuntimeRepairRounds() + result.getCoverageReport().getRepairRounds());
        operation.checkCancelled(); ensureCurrent(target);
        bindFinalRuntimeEvidence(result, runtimeHistory, target);
        emit(progress, stage(result, target, BatchTaskPhase.FINISHED, result.getCoverageReport().getMessage()));
        return result;
    }

    private static synchronized java.util.concurrent.locks.ReentrantLock exportLock(Project project) {
        return EXPORT_LOCKS.computeIfAbsent(project, ignored -> new java.util.concurrent.locks.ReentrantLock());
    }

    private void recordUnavailableCoverage(GenerationResult result) {
        var runtime = result.getRuntimeValidationReport();
        var report = new CoverageReport();
        report.setLineThreshold(coverageConfig.getLineThreshold()); report.setBranchThreshold(coverageConfig.getBranchThreshold());
        report.setWorkflowRepairRounds(runtime.getRuntimeRepairRounds());
        report.setCodeHash(com.casc.unittestagent.util.CodeFingerprint.sha256(result.getGeneratedTestFile().getContent()));
        report.setSourceHash(runtime.getSourceHash()); report.setCandidateEvidence(runtime.getCandidateEvidence());
        switch (runtime.getStatus()) {
            case CANCELLED -> { report.setStatus(CoverageStatus.CANCELLED); report.setStopReason(CoverageStopReason.CANCELLED); }
            case STALE -> report.setStatus(CoverageStatus.STALE);
            case NEEDS_REVIEW -> { report.setStatus(CoverageStatus.NEEDS_REVIEW); report.setStopReason(CoverageStopReason.ORACLE_INCONCLUSIVE); }
            case SUSPECTED_SUT_BUG -> { report.setStatus(CoverageStatus.SUSPECTED_SUT_BUG); report.setStopReason(CoverageStopReason.SUSPECTED_SUT_BUG); }
            case ENVIRONMENT_ERROR -> { report.setStatus(CoverageStatus.ENVIRONMENT_ERROR); report.setStopReason(CoverageStopReason.ENVIRONMENT_ERROR); }
            case NOT_RUN -> report.setStatus(CoverageStatus.NOT_RUN);
            default -> { report.setStatus(CoverageStatus.TEST_FAILED); report.setStopReason(CoverageStopReason.TEST_FAILURE); }
        }
        report.setMessage("JUnit 未通过，覆盖率不可作为有效测量：" + runtime.getMessage());
        result.setCoverageReport(report);
    }

    /** The Jacoco run executes all declared tests; reuse its exact final candidate proof, never another candidate's pass. */
    private void bindFinalRuntimeEvidence(GenerationResult result, ClassJUnitRepairReport initial, BatchTarget target) {
        var coverage = result.getCoverageReport(); var snapshot = coverage.getGenerated();
        var file = result.getGeneratedTestFile();
        String hash = com.casc.unittestagent.util.CodeFingerprint.sha256(file == null ? "" : file.getContent());
        var evidence = snapshot.getCandidateEvidence();
        boolean current = snapshot.isAvailable() && snapshot.getExecution().isFullySuccessful()
                && evidence != null && evidence.matches(hash, target.sourceHash())
                && coverage.getSourceHash().equals(target.sourceHash())
                && CandidateEvidenceFactory.isCurrent(project, evidence);
        if (current) {
            var finalReport = new ClassJUnitRepairReport(); finalReport.setStatus(ClassJUnitStatus.PASSED);
            finalReport.setStopReason(initial.getRuntimeRepairRounds() + coverage.getRepairRounds() + initial.getMechanicalCleanupRounds() > 0
                    ? ClassJUnitStopReason.REPAIRED : ClassJUnitStopReason.INITIAL_PASS);
            finalReport.setCodeHash(hash); finalReport.setSourceHash(target.sourceHash());
            finalReport.setFinalExecution(snapshot.getExecution()); finalReport.setCandidateEvidence(evidence);
            finalReport.setRuntimeConfigurationOrigin(coverage.getRuntimeConfigurationOrigin());
            finalReport.setMessage("最终候选的完整 JUnit 与覆盖率运行已通过；合并写入时仍需最终文件验证。");
            if (result.getRuntimeValidationReport() != initial) finalReport.includeRepairHistory(result.getRuntimeValidationReport());
            finalReport.includeRepairHistory(initial);
            result.setRuntimeValidationReport(finalReport);
        } else {
            if (snapshot.isAvailable()) {
                coverage.setStatus(CoverageStatus.STALE);
                coverage.setMessage("最终候选或执行环境与覆盖率证据不一致，测量已失效，需重新验证。");
            }
            var report = result.getRuntimeValidationReport();
            if (report.getStatus() == ClassJUnitStatus.PASSED
                    && (!report.isPassedFor(hash, target.sourceHash()) || report.getCandidateEvidence() == null
                    || !CandidateEvidenceFactory.isCurrent(project, report.getCandidateEvidence()))) {
                report.setStatus(ClassJUnitStatus.STALE); report.setMessage("最终候选缺少匹配的完整运行证据，需人工审阅。");
            }
        }
    }

    private static BatchTaskPhase phase(String text, BatchTaskPhase fallback) {
        if (text.contains("修复") || text.contains("补测") || text.contains("大模型")) return BatchTaskPhase.REPAIRING;
        if (text.contains("编译")) return BatchTaskPhase.COMPILING;
        return fallback;
    }
    private static BatchTaskProgress stage(GenerationResult result, BatchTarget target, BatchTaskPhase phase, String message) {
        var coverage = result.getCoverageReport(); var measured = coverage.getGenerated();
        String hash = result.getGeneratedTestFile() == null ? "" : com.casc.unittestagent.util.CodeFingerprint.sha256(result.getGeneratedTestFile().getContent());
        boolean available = measured.isAvailable() && measured.getExecution().isFullySuccessful()
                && measured.getCandidateEvidence() != null && measured.getCandidateEvidence().matches(hash, target.sourceHash());
        return new BatchTaskProgress(phase, coverage.getStatus(),
                available && measured.getLine().isApplicable() ? measured.getLine().getRate() : null,
                available && measured.getBranch().isApplicable() ? measured.getBranch().getRate() : null,
                coverage.getWorkflowRepairRounds() >= 0 ? coverage.getWorkflowRepairRounds()
                        : result.getRuntimeValidationReport().getRuntimeRepairRounds() + coverage.getRepairRounds(),
                coverage.getExplorationRounds(), message);
    }
    private static void emit(Consumer<BatchTaskProgress> progress, BatchTaskProgress event) {
        if (progress != null) try { progress.accept(event); } catch (RuntimeException ignored) { }
    }

    private static final class CheckedProcessFailure extends RuntimeException {
        private final Exception original;
        private CheckedProcessFailure(Exception original) { super(original); this.original = original; }
    }

    private void ensureCurrent(BatchTarget target) throws BatchStaleSourceException {
        if (!BatchTargetCollector.isCurrent(project, target))
            throw new BatchStaleSourceException("源码已改变，旧任务结果失效，请重新收集目标：" + target.displayName());
    }
}
