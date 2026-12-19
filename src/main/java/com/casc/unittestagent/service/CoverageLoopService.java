package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CompiledTestArtifact;
import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.coverage.CoverageLoopPolicy;
import com.casc.unittestagent.coverage.CoverageRunResult;
import com.casc.unittestagent.coverage.MockitoStaticMockSupport;
import com.casc.unittestagent.coverage.MockitoRuntimeDiagnosticEnricher;
import com.casc.unittestagent.coverage.MockitoNoInteractionsContradictionGuard;
import com.casc.unittestagent.coverage.ProjectTestEnvironment;
import com.casc.unittestagent.coverage.ReflectiveAssertionNormalizer;
import com.casc.unittestagent.coverage.Slf4jMockVerificationGuard;
import com.casc.unittestagent.coverage.MissingFixtureDependencyDetector;
import com.casc.unittestagent.coverage.FixtureLifecycleAnalyzer;
import com.casc.unittestagent.coverage.MockWiringAnalyzer;
import com.casc.unittestagent.coverage.FixturePreparationAnalyzer;
import com.casc.unittestagent.coverage.SharedStubAnalyzer;
import com.casc.unittestagent.coverage.UnusedStubCleanup;
import com.casc.unittestagent.coverage.SpringFixtureAnalyzer;
import com.casc.unittestagent.coverage.SpringRuntimeFailureAnalyzer;
import com.casc.unittestagent.generator.GeneratedTestCodePostProcessor;
import com.casc.unittestagent.generator.IncrementalCandidateGuard;
import com.casc.unittestagent.generator.CoverageTestClassStabilizer;
import com.casc.unittestagent.generator.RuntimeOracleGate;
import com.casc.unittestagent.generator.SourceBackedArrangeRepair;
import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.llm.LlmResponseFormatException;
import com.casc.unittestagent.llm.LlmOutputTruncatedException;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoveragePhase;
import com.casc.unittestagent.model.CoverageSnapshot;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.CoverageStopReason;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.ClassJUnitRepairReport;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.OracleDecision;
import com.casc.unittestagent.model.RuntimeRepairDisposition;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.SourceBugAnalysis;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.WorkflowBudget;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import com.casc.unittestagent.service.UnitTestGenerationService.*;

/**
 * Measured coverage exploration and candidate selection, with separate exploration and repair budgets.
 */
final class CoverageLoopService {
    private static final String NO_ADDITIONS = "NO_ADDITIONS";

    private final GenerationSupport support;

    private final CompileRepairService compilation;

    private final RuntimeValidationService runtime;

    CoverageLoopService(GenerationSupport support, CompileRepairService compilation, RuntimeValidationService runtime) {
        this.support = support;
        this.compilation = compilation;
        this.runtime = runtime;
    }

    /**
     * 执行候选测试、分析当前方法覆盖率，并在共享轮次预算内调用大模型补测。
     */
    GenerationResult runCoverageLoop(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runCoverageLoop(project, psiFile, result, currentCode, cancelled, progress, List.of());
    }

    GenerationResult runCoverageLoop(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress, List<com.casc.unittestagent.model.CoverageGap> preferredGaps) {
        long started = System.currentTimeMillis();
        CoverageConfig config = support.effectiveCoverageConfig();
        CoverageProgressListener listener = progress == null ? CoverageProgressListener.NONE : progress;
        CoverageReport report = CoverageReport.status(CoverageStatus.RUNNING);
        report.setLineThreshold(config.getLineThreshold());
        report.setBranchThreshold(config.getBranchThreshold());
        report.setPreferredGaps(preferredGaps);
        AcceptedCoverageCandidate bestAccepted = null;
        GeneratedTestFile coverageTemplate = null;
        result.setCoverageReport(report);
        try {
            updateCoverageProgress(report, listener, config, CoveragePhase.PREPARING, 1, "正在解析项目 JDK 和测试 classpath...", 0.03d);
            if (result.getMethodModel() == null || result.getGeneratedTestFile() == null) {
                return stopCoverage(result, report, CoverageStatus.ENVIRONMENT_ERROR, CoverageStopReason.ENVIRONMENT_ERROR, "缺少被测方法或候选测试代码。");
            }
            MethodModel method = result.getMethodModel();
            support.ensureSymbolSnapshot(project, psiFile, result);
            String sourceText = ReadAction.compute(psiFile::getText);
            String sourceHash = CodeFingerprint.sha256(sourceText);
            report.setSourceHash(sourceHash);
            List<String> coverageArrangeSources = GenerationRepairPolicy.sourceBackedArrangeSources(project, result.getSymbolSnapshot(), sourceText);
            ProjectTestEnvironment environment = support.resolveExecutionEnvironment(project, psiFile, cancelled);
            if (!CodeFingerprint.sha256(sourceText).equals(CodeFingerprint.sha256(environment.getSourceText()))) {
                throw new IllegalStateException("被测源码在环境解析期间已修改，请重新验证。");
            }
            report.setRuntimeConfigurationOrigin(environment.getRuntimeConfiguration().getOrigin());
            if (!environment.isUsable()) {
                String message = environment.getDiagnostics().isEmpty() ? "无法解析测试执行环境。" : environment.getDiagnostics().get(0).getMessage();
                return stopCoverage(result, report, CoverageStatus.ENVIRONMENT_ERROR, CoverageStopReason.ENVIRONMENT_ERROR, message);
            }
            MockitoStaticMockSupport mockitoSupport = MockitoStaticMockSupport.detect(environment.getRuntimeClasspath());
            String targetClassName = support.targetClassName(result);
            GeneratedTestFile template = result.getGeneratedTestFile();
            coverageTemplate = template;
            String candidateCode = currentCode == null ? "" : currentCode;
            ReflectiveAssertionNormalizer.Result initialNormalization = ReflectiveAssertionNormalizer.normalize(candidateCode);
            if (initialNormalization.isChanged()) {
                candidateCode = initialNormalization.getCode();
                support.addWarnings(result, List.of("已在覆盖率候选入口解包 " + initialNormalization.getChanges() + " 处 Method.invoke 的 InvocationTargetException，保留原目标异常断言。"));
            }
            Set<String> seenCode = new HashSet<>();
            seenCode.add(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
            Map<String, Integer> repeatedRepairTransitions = new HashMap<>();
            Map<String, String> candidateFailureMemory = new HashMap<>();
            String pendingCompileCycleInstruction = "";
            String pendingRuntimeCycleInstruction = "";
            String lastRuntimeFailureSignature = "";
            String lastRuntimeFailedCode = "";
            String lastCompileFailedCode = "";
            List<CompileDiagnostic> lastCompileDiagnostics = new ArrayList<>();
            CoverageAttemptBudget attemptBudget = new CoverageAttemptBudget();
            List<CompileDiagnostic> compilerDiagnosticHistory = new ArrayList<>();
            List<RuntimeDiagnostic> runtimeDiagnosticHistory = new ArrayList<>();
            LlmConfig llmConfig = support.effectiveLlmConfig();
            LlmClient coverageClient = llmConfig.isEnabled() ? support.llmClientFactory.create(llmConfig, cancelled) : null;
            boolean pluginOwnedCandidate = GenerationRepairPolicy.testCodeFingerprint(candidateCode).equals(GenerationRepairPolicy.testCodeFingerprint(template.getContent()));
            boolean generationPreflightNeeded = false;
            while (true) {
                if (support.isCancelled(cancelled)) {
                    restoreAcceptedCandidate(result, report, template, bestAccepted);
                    return stopCoverage(result, report, CoverageStatus.CANCELLED, CoverageStopReason.CANCELLED, "覆盖率执行已取消。");
                }
                Slf4jMockVerificationGuard.Result loggerPreflight = Slf4jMockVerificationGuard.inspectAndRepair(sourceText, candidateCode, List.of(), pluginOwnedCandidate);
                if (loggerPreflight.isChanged()) {
                    candidateCode = loggerPreflight.getCode();
                    seenCode.add(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                    if (bestAccepted == null) result.setGeneratedTestFile(support.copyWithContent(template, candidateCode));
                    support.addWarnings(result, List.of(loggerPreflight.repairMessage()));
                }
                MockitoNoInteractionsContradictionGuard.Result interactionPreflight = MockitoNoInteractionsContradictionGuard.inspectAndRepair(candidateCode, pluginOwnedCandidate);
                if (interactionPreflight.isChanged()) {
                    candidateCode = interactionPreflight.getCode();
                    seenCode.add(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                    if (bestAccepted == null) result.setGeneratedTestFile(support.copyWithContent(template, candidateCode));
                    support.addWarnings(result, List.of(interactionPreflight.message()));
                }
                // All response shapes and subsequent repairs meet here before compilation.
                // Preserve the last passing checkpoint, even when the repair base itself did not compile.
                if (bestAccepted != null && !candidateCode.equals(bestAccepted.code)) {
                    try {
                        IncrementalCandidateGuard.validate(bestAccepted.code, candidateCode);
                    } catch (IllegalArgumentException | com.github.javaparser.ParseProblemException rejected) {
                        var rejection = GenerationRepairPolicy.candidateRejection("REPAIR_SCOPE",
                                GenerationRepairPolicy.testCodeFingerprint(candidateCode), rejected.getMessage(), List.of());
                        report.recordCandidateRejection(rejection);
                        report.incrementNoProgressCandidates();
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        if (!canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION))
                            return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config),
                                    CoverageStopReason.NO_PROGRESS, "补测改变了已验证测试或装配，已保留通过版本：" + rejected.getMessage());
                        var alternative = improveCoverageCandidate(project, result, report, bestAccepted.code, List.of(), List.of(),
                                Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.EXPLORATION, config, coverageClient,
                                mockitoSupport, sourceText, GenerationRepairPolicy.candidateRejectionFeedback(rejection));
                        if (!seenCode.add(GenerationRepairPolicy.testCodeFingerprint(alternative.code)))
                            return stopAfterRepeatedExploration(result, report, coverageFailureStatus(bestAccepted, config), alternative);
                        candidateCode = alternative.code;
                        generationPreflightNeeded = true;
                        continue;
                    }
                }
                updateCoverageProgress(report, listener, config, CoveragePhase.COMPILING, attemptBudget.totalCalls() + 1, "正在编译第 " + (attemptBudget.totalCalls() + 1) + " 个候选测试...", 0.10d);
                GeneratedTestFile candidateFile = support.copyWithContent(template, candidateCode);
                try (CompiledTestArtifact artifact = generationPreflightNeeded ? support.sandboxCompiler.compileGeneratedCandidate(environment, candidateFile, candidateCode, targetClassName, MockWiringAnalyzer.sources(psiFile), cancelled) : support.sandboxCompiler.compile(environment, candidateFile, candidateCode, targetClassName, cancelled)) {
                    if (!artifact.isSuccessful()) {
                        report.incrementCompileFailures();
                        candidateFailureMemory.put(GenerationRepairPolicy.testCodeFingerprint(candidateCode), GenerationRepairPolicy.compilerFailureSummary(artifact.getDiagnostics()));
                        // Only diagnostics produced by the current candidate are actionable. A runtime
                        // failure from its parent is a regression constraint, not an active error on code
                        // which has not compiled and therefore has not run.
                        runtimeDiagnosticHistory.clear();
                        logCompilerDiagnostics(attemptBudget.totalCalls() + 1, artifact.getDiagnostics());
                        if (!lastCompileFailedCode.isBlank() && !GenerationRepairPolicy.testCodeFingerprint(lastCompileFailedCode).equals(GenerationRepairPolicy.testCodeFingerprint(candidateCode)) && CompileRepairService.isCompileDiagnosticRegression(lastCompileDiagnostics, artifact.getDiagnostics())) {
                            String regression = CompileRepairService.compileRegressionSummary(lastCompileDiagnostics, artifact.getDiagnostics());
                            report.incrementNoProgressCandidates();
                            pendingCompileCycleInstruction = "\n上一编译修复候选已被质量门禁回滚：" + regression + "。必须从 currentTestCode 做更小、不同的修改。";
                            GenerationSupport.LOG.warn("UnitMind coverage: COMPILE_REGRESSION " + regression + ", rejectedEdits=" + support.safeLogValue(GenerationRepairPolicy.semanticEditSummary(lastCompileFailedCode, candidateCode)));
                            candidateCode = lastCompileFailedCode;
                            continue;
                        }
                        lastCompileFailedCode = candidateCode;
                        lastCompileDiagnostics = new ArrayList<>(artifact.getDiagnostics());
                        boolean environmentError = artifact.getDiagnostics().stream().anyMatch(diagnostic -> !diagnostic.isRepairable());
                        if (environmentError) {
                            String message = artifact.getDiagnostics().isEmpty() ? "候选测试编译失败。" : artifact.getDiagnostics().get(0).getCode() + " - " + artifact.getDiagnostics().get(0).getMessage();
                            restoreAcceptedCandidate(result, report, template, bestAccepted);
                            return stopCoverage(result, report, CoverageStatus.ENVIRONMENT_ERROR, CoverageStopReason.ENVIRONMENT_ERROR, message);
                        }
                        rememberCompilerDiagnostics(compilerDiagnosticHistory, artifact.getDiagnostics());
                        if (canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.REPAIR)) {
                            updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "正在根据编译诊断修复候选测试...", 0.25d);
                            String compileRepairInstruction = "只修复当前候选的编译错误，不得改写已通过测试的行为。" + pendingCompileCycleInstruction;
                            pendingCompileCycleInstruction = "";
                            CoverageImprovement improvement = improveCoverageCandidate(project, result, report, candidateCode, compilerDiagnosticHistory, runtimeDiagnosticHistory, Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.REPAIR, config, coverageClient, mockitoSupport, sourceText, compileRepairInstruction);
                            String improved = improvement.code;
                            String improvedHash = GenerationRepairPolicy.testCodeFingerprint(improved);
                            if (improvement.unchanged) {
                                restoreAcceptedCandidate(result, report, template, bestAccepted);
                                return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), CoverageStopReason.REPEATED_CODE, GenerationRepairPolicy.unchangedRepairMessage("Compilation", improvement.unchangedStage, candidateFailureMemory.get(improvedHash)));
                            }
                            if (!seenCode.add(improvedHash)) {
                                String currentHash = GenerationRepairPolicy.testCodeFingerprint(candidateCode);
                                int repeatCount = rememberRepeatedTransition(repeatedRepairTransitions, currentHash, improvedHash);
                                GenerationSupport.LOG.info("UnitMind coverage: historical compile-repaired candidate, currentHash=" + support.shortHash(currentHash) + ", candidateHash=" + support.shortHash(improvedHash) + ", rawModelHash=" + support.shortHash(improvement.rawModelHash) + ", postProcessedHash=" + support.shortHash(improvement.postProcessedHash) + ", stabilizedHash=" + support.shortHash(improvement.stabilizedHash) + ", normalizedHash=" + support.shortHash(improvement.normalizedHash) + ", transitionRepeat=" + repeatCount);
                                if (shouldRetryHistoricalRepair(repeatCount, attemptBudget, config)) {
                                    pendingCompileCycleInstruction = "\n上一轮编译修复处理后回到了已尝试的历史候选。" + "不得恢复该实现；保留 currentTestCode 并针对 compilerDiagnostics 采用不同修复。" + GenerationRepairPolicy.historicalFailureHint(candidateFailureMemory.get(improvedHash)) + "当错误为 REFLECTION_ASSERT_THROWS_WRAPS_CAUSE 时，" + "在 assertThrows lambda 或 helper 中捕获 InvocationTargetException 并抛出 getCause()。";
                                    continue;
                                }
                                if (bestAccepted != null && canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION)) {
                                    restoreAcceptedCandidate(result, report, template, bestAccepted);
                                    compilerDiagnosticHistory.clear();
                                    runtimeDiagnosticHistory.clear();
                                    candidateCode = bestAccepted.code;
                                    continue;
                                }
                                restoreAcceptedCandidate(result, report, template, bestAccepted);
                                boolean repairBudgetExhausted = !attemptBudget.canUse(CoverageAttemptKind.REPAIR, config);
                                return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), repairBudgetExhausted ? CoverageStopReason.REPAIR_BUDGET_EXHAUSTED : CoverageStopReason.REPEATED_CODE, GenerationRepairPolicy.repeatedCompileMessage(repeatCount, repairBudgetExhausted, candidateFailureMemory.get(improvedHash)));
                            }
                            candidateCode = improved;
                            continue;
                        }
                        String message = artifact.getDiagnostics().isEmpty() ? "候选测试编译失败。" : artifact.getDiagnostics().get(0).getCode() + " - " + artifact.getDiagnostics().get(0).getMessage();
                        if (bestAccepted != null && canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION)) {
                            restoreAcceptedCandidate(result, report, template, bestAccepted);
                            compilerDiagnosticHistory.clear();
                            runtimeDiagnosticHistory.clear();
                            updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "修复预算已用完，正在从最佳版本尝试新的覆盖策略...", 0.85d);
                            CoverageImprovement alternative = improveCoverageCandidate(project, result, report, bestAccepted.code, new ArrayList<>(), new ArrayList<>(), Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.EXPLORATION, config, coverageClient, mockitoSupport, sourceText, "上一覆盖候选无法编译（" + message + "），不要修补或复用该候选。" + "从 currentTestCode 重新追加一个更小、不同构造方式的测试，命中主 coverage gap。");
                            String alternativeHash = GenerationRepairPolicy.testCodeFingerprint(alternative.code);
                            if (!seenCode.add(alternativeHash)) {
                                return stopAfterRepeatedExploration(result, report, coverageFailureStatus(bestAccepted, config), alternative);
                            }
                            candidateCode = alternative.code;
                            generationPreflightNeeded = true;
                            continue;
                        }
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), CoverageStopReason.TEST_FAILURE, message);
                    }
                    lastCompileFailedCode = "";
                    lastCompileDiagnostics.clear();
                    updateCoverageProgress(report, listener, config, CoveragePhase.EXECUTING, attemptBudget.totalCalls() + 1, "正在隔离 JVM 中运行候选测试...", 0.45d);
                    generationPreflightNeeded = false;
                    CoverageRunResult run = support.coverageExecutor.execute(artifact, method, sourceText, config, cancelled);
                    report.setGenerated(run.getSnapshot());
                    report.setGaps(run.getGaps());
                    RuntimeValidationService.requireDeclaredTestEvidence(candidateCode, run.getSnapshot().getExecution());
                    if (!run.getSnapshot().getExecution().getEvidenceFailures().isEmpty()) {
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        return stopCoverage(result, report, CoverageStatus.TEST_FAILED, CoverageStopReason.TEST_DESIGN_ERROR, "JUnit 执行证据不完整，已停止自动修复：" + String.join("；", run.getSnapshot().getExecution().getEvidenceFailures()));
                    }
                    if (!RuntimeValidationService.runtimeExecutionPassed(run.getSnapshot().getExecution()))
                        run.getSnapshot().setAvailable(false);
                    report.getHistory().add(run.getSnapshot());
                    report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                    if (run.isCancelled() || support.isCancelled(cancelled)) {
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        return stopCoverage(result, report, CoverageStatus.CANCELLED, CoverageStopReason.CANCELLED, "覆盖率执行已取消。");
                    }
                    if (run.isEnvironmentError()) {
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        return stopCoverage(result, report, CoverageStatus.ENVIRONMENT_ERROR, CoverageStopReason.ENVIRONMENT_ERROR, run.getSnapshot().getMessage());
                    }
                    if (!run.getSnapshot().getExecution().isFullySuccessful()) {
                        report.incrementRuntimeFailures();
                        MockitoRuntimeDiagnosticEnricher.enrich(run.getSnapshot().getExecution().getDiagnostics(), candidateCode);
                        MockWiringAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), candidateCode, run.getSnapshot().getExecution().getDiagnostics());
                        SpringFixtureAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), run.getSnapshot().getExecution().getDiagnostics());
                        com.casc.unittestagent.coverage.RuntimeEvidenceArchive.preserveSourceAnalysis(run.getSnapshot().getExecution());
                        MissingFixtureDependencyDetector.inspect(project, sourceText, candidateCode, run.getSnapshot().getExecution().getDiagnostics());
                        Slf4jMockVerificationGuard.Result loggerFailure = Slf4jMockVerificationGuard.inspectAndRepair(sourceText, candidateCode, run.getSnapshot().getExecution().getDiagnostics(), false);
                        if (loggerFailure.hasBlockedMethods() && GenerationRepairPolicy.hasRuntimeCategory(run.getSnapshot().getExecution().getDiagnostics(), "MOCKITO_VERIFY_WRONG_INSTANCE")) {
                            result.setGeneratedTestFile(support.copyWithContent(template, candidateCode));
                            return stopCoverage(result, report, CoverageStatus.TEST_FAILED, CoverageStopReason.TEST_DESIGN_ERROR, loggerFailure.blockedMessage());
                        }
                        candidateFailureMemory.put(GenerationRepairPolicy.testCodeFingerprint(candidateCode), GenerationRepairPolicy.runtimeFailureSummary(run.getSnapshot().getExecution().getDiagnostics()));
                        // Compilation succeeded, so older compile diagnostics are resolved. Sending them
                        // together with the current runtime failure makes the model repair obsolete code.
                        compilerDiagnosticHistory.clear();
                        List<RuntimeDiagnostic> focusedRuntimeDiagnostics = GenerationRepairPolicy.focusRuntimeDiagnostics(run.getSnapshot().getExecution().getDiagnostics());
                        Set<String> focusedFailingTestNames = GenerationRepairPolicy.rememberRuntimeDiagnostics(runtimeDiagnosticHistory, focusedRuntimeDiagnostics);
                        Set<String> runtimeFailingTestNames = GenerationRepairPolicy.failingTestNames(run.getSnapshot().getExecution());
                        if (runtimeFailingTestNames.isEmpty())
                            runtimeFailingTestNames = focusedFailingTestNames;
                        Set<String> runtimePassedTestNames = GenerationRepairPolicy.passedTestNames(run.getSnapshot().getExecution());
                        logRuntimeDiagnostics(attemptBudget.totalCalls() + 1, run.getSnapshot().getExecution().getDiagnostics());
                        String activeRuntimeSignature = GenerationRepairPolicy.runtimeFailureSignature(run.getSnapshot().getExecution().getDiagnostics());
                        String runtimeRepairBase = candidateCode;
                        if (!lastRuntimeFailureSignature.isBlank() && lastRuntimeFailureSignature.equals(activeRuntimeSignature) && !lastRuntimeFailedCode.isBlank() && !GenerationRepairPolicy.testCodeFingerprint(lastRuntimeFailedCode).equals(GenerationRepairPolicy.testCodeFingerprint(candidateCode))) {
                            String ineffectiveEdits = GenerationRepairPolicy.semanticEditSummary(lastRuntimeFailedCode, candidateCode);
                            report.incrementNoProgressCandidates();
                            report.incrementRuntimeNoProgressCandidates();
                            runtimeRepairBase = lastRuntimeFailedCode;
                            pendingRuntimeCycleInstruction += "\n上一方法补丁仅产生代码变化，" + "但全量运行失败签名完全未变，已回滚。无效修改=" + ineffectiveEdits + "。不得只改断言消息、格式或等价表达式；" + "必须根据 oracleEvidence 改变导致该签名的 Arrange/Act/Assert。";
                            GenerationSupport.LOG.warn("UnitMind coverage: NO_RUNTIME_PROGRESS signature=" + support.shortHash(CodeFingerprint.sha256(activeRuntimeSignature)) + ", rejectedEdits=" + support.safeLogValue(ineffectiveEdits));
                        } else {
                            lastRuntimeFailureSignature = activeRuntimeSignature;
                            lastRuntimeFailedCode = candidateCode;
                        }
                        restoreReportCheckpoint(report, bestAccepted);
                        if (canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.REPAIR)) {
                            var sharedArrangeProof = SourceBackedArrangeRepair.analyze(method, result.getSymbolSnapshot(), coverageArrangeSources, runtimeRepairBase, focusedRuntimeDiagnostics, GenerationRepairPolicy.methodNames(focusedFailingTestNames));
                            if (SpringRuntimeFailureAnalyzer.hasSharedFailure(focusedRuntimeDiagnostics) || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focusedRuntimeDiagnostics) || MockWiringAnalyzer.allowsWiringRepair(focusedRuntimeDiagnostics, runtimeRepairBase) || SharedStubAnalyzer.analyze(runtimeRepairBase, focusedRuntimeDiagnostics).proven() || UnusedStubCleanup.propose(runtimeRepairBase, run.getSnapshot().getExecution().getDiagnostics(), GenerationRepairPolicy.methodNames(runtimeFailingTestNames)).available() || FixturePreparationAnalyzer.analyze(method, coverageArrangeSources, runtimeRepairBase, focusedRuntimeDiagnostics).proven() || sharedArrangeProof.proven() && !sharedArrangeProof.sharedHelperNames().isEmpty()) {
                                // Initialization cannot be repaired inside a test method which has never run.
                                // Reuse the class runtime engine, including its compile re-audit, full
                                // regression, immutable test bodies and shared-fixture scope checks.
                                updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "正在修复测试初始化与共享 Fixture...", 0.65d);
                                var repairResult = bestAccepted == null ? result : GenerationSnapshotFactory.runtimeCandidate(result, runtimeRepairBase);
                                runtime.runJUnitValidation(project, psiFile, repairResult, runtimeRepairBase, cancelled, listener, true, attemptBudget.remainingRepairs(config));
                                ClassJUnitRepairReport fixtureReport = repairResult.getRuntimeValidationReport();
                                for (int used = 0; used < fixtureReport.getRuntimeRepairRounds(); used++) attemptBudget.consume(CoverageAttemptKind.REPAIR, report);
                                for (int request = 0; request < fixtureReport.getModelRequests(); request++) report.incrementModelRequests();
                                fixtureReport.getCandidateRejections().forEach(report::recordCandidateRejection);
                                report.setOracleAssessment(fixtureReport.getOracleAssessment());
                                if (fixtureReport.getStatus() == ClassJUnitStatus.CANCELLED || support.isCancelled(cancelled))
                                    return stopCoverage(result, report, CoverageStatus.CANCELLED, CoverageStopReason.CANCELLED, fixtureReport.getMessage());
                                if (fixtureReport.getStatus() != ClassJUnitStatus.PASSED) {
                                    if (bestAccepted != null) {
                                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                                        return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config),
                                                CoverageStopReason.TEST_DESIGN_ERROR, fixtureReport.getMessage());
                                    }
                                    report.setGenerated(run.getSnapshot());
                                    report.setGaps(run.getGaps());
                                    report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(result.getGeneratedTestFile().getContent()));
                                    return stopCoverage(result, report, fixtureReport.getStatus() == ClassJUnitStatus.ENVIRONMENT_ERROR ? CoverageStatus.ENVIRONMENT_ERROR : CoverageStatus.TEST_FAILED, fixtureReport.getStatus() == ClassJUnitStatus.ENVIRONMENT_ERROR ? CoverageStopReason.ENVIRONMENT_ERROR : CoverageStopReason.TEST_DESIGN_ERROR, fixtureReport.getMessage());
                                }
                                candidateCode = repairResult.getGeneratedTestFile().getContent();
                                seenCode.add(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                                compilerDiagnosticHistory.clear();
                                runtimeDiagnosticHistory.clear();
                                lastRuntimeFailedCode = "";
                                lastRuntimeFailureSignature = "";
                                continue;
                            }
                            updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "正在根据测试运行失败修复候选测试...", 0.65d);
                            String runtimeRepairInstruction = "执行通用运行修复协议。本请求已按 testId 隔离，只诊断和修复 " + focusedFailingTestNames + "；其他失败测试将在后续请求中独立处理。" + "实际异常只是失败证据，不是新的期望；必须保持测试原意。" + "成功/正常/有效场景意外抛异常时，修复 Arrange、输入、fixture、前置条件或依赖 stub，" + "不得改成 assertThrows、捕获异常、删除或弱化断言。" + "若生产源码 branches 可直接证明当前输入命中 action=throw，" + "优先修正参数关系使其满足所有 safeCondition；" + "仅当场景本身就是异常契约时才可据源码改为精确 assertThrows。" + "不得引入反射猜字段，不得在 when/verify 之外使用 Mockito matcher。" + pendingRuntimeCycleInstruction;
                            pendingRuntimeCycleInstruction = "";
                            CoverageImprovement improvement = improveCoverageCandidate(project, result, report, runtimeRepairBase, compilerDiagnosticHistory, runtimeDiagnosticHistory, focusedFailingTestNames, runtimePassedTestNames, attemptBudget, CoverageAttemptKind.REPAIR, config, coverageClient, mockitoSupport, sourceText, runtimeRepairInstruction);
                            if (improvement.oracleAssessment != null && improvement.oracleAssessment.getDisposition() != RuntimeRepairDisposition.REPAIR_TEST) {
                                report.setOracleAssessment(improvement.oracleAssessment);
                                // 绑定停止时仍在失败的测试名单，供证据续修提示与用户权威作用域使用。
                                report.setFailingTestNamesAtStop(new ArrayList<>(focusedFailingTestNames));
                                // restoreReportCheckpoint 只用于继续自动探索。一旦疑似 SUT Bug，
                                // UI 必须保留真正失败的快照和诊断，不能展示上一个绿色检查点。
                                report.setGenerated(run.getSnapshot());
                                report.setCandidateEvidence(run.getSnapshot().getCandidateEvidence());
                                report.setGaps(run.getGaps());
                                report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                                result.setGeneratedTestFile(support.copyWithContent(template, candidateCode));
                                if (GenerationRepairPolicy.shouldAnalyzePossibleSourceFailure(improvement.oracleAssessment)) {
                                    updateCoverageProgress(report, listener, config, CoveragePhase.DIAGNOSING_SUT_BUG, attemptBudget.totalCalls(), "正在分析疑似生产代码缺陷的可能位置...", 0.94d);
                                    beginModelRequest(report);
                                    report.setSourceBugAnalysis(support.analyzeSuspectedSutBug(coverageClient, improvement.analysisRequest, improvement.oracleAssessment));
                                }
                                return stopForOracle(result, report);
                            }
                            String improved = improvement.code;
                            String improvedHash = GenerationRepairPolicy.testCodeFingerprint(improved);
                            if (improvement.unchanged) {
                                restoreAcceptedCandidate(result, report, template, bestAccepted);
                                return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), CoverageStopReason.REPEATED_CODE, GenerationRepairPolicy.unchangedRepairMessage("Runtime", improvement.unchangedStage, candidateFailureMemory.get(improvedHash)));
                            }
                            if (!seenCode.add(improvedHash)) {
                                String currentHash = GenerationRepairPolicy.testCodeFingerprint(candidateCode);
                                int repeatCount = rememberRepeatedTransition(repeatedRepairTransitions, currentHash, improvedHash);
                                GenerationSupport.LOG.info("UnitMind coverage: historical repaired candidate, currentHash=" + support.shortHash(currentHash) + ", candidateHash=" + support.shortHash(improvedHash) + ", rawModelHash=" + support.shortHash(improvement.rawModelHash) + ", postProcessedHash=" + support.shortHash(improvement.postProcessedHash) + ", stabilizedHash=" + support.shortHash(improvement.stabilizedHash) + ", normalizedHash=" + support.shortHash(improvement.normalizedHash) + ", transitionRepeat=" + repeatCount);
                                if (shouldRetryHistoricalRepair(repeatCount, attemptBudget, config)) {
                                    pendingRuntimeCycleInstruction = "\n上一轮修复处理后回到了已尝试且未解决当前错误的历史候选。" + "不得恢复该实现；必须保留 currentTestCode 并采用第三种修复。" + GenerationRepairPolicy.historicalFailureHint(candidateFailureMemory.get(improvedHash)) + "当 expectedExceptionType 与 actualExceptionType 显示反射包装时，" + "在 assertThrows lambda 或 helper 中解包 InvocationTargetException.getCause()。";
                                    continue;
                                }
                                if (bestAccepted != null && canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION)) {
                                    restoreAcceptedCandidate(result, report, template, bestAccepted);
                                    compilerDiagnosticHistory.clear();
                                    runtimeDiagnosticHistory.clear();
                                    candidateCode = bestAccepted.code;
                                    continue;
                                }
                                restoreAcceptedCandidate(result, report, template, bestAccepted);
                                boolean repairBudgetExhausted = !attemptBudget.canUse(CoverageAttemptKind.REPAIR, config);
                                return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), repairBudgetExhausted ? CoverageStopReason.REPAIR_BUDGET_EXHAUSTED : CoverageStopReason.REPEATED_CODE, GenerationRepairPolicy.repeatedRuntimeMessage(candidateCode, improvedHash, run.getSnapshot().getExecution().getDiagnostics(), repeatCount, repairBudgetExhausted, candidateFailureMemory.get(improvedHash)));
                            }
                            candidateCode = improved;
                            continue;
                        }
                        if (bestAccepted != null && canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION)) {
                            restoreAcceptedCandidate(result, report, template, bestAccepted);
                            compilerDiagnosticHistory.clear();
                            runtimeDiagnosticHistory.clear();
                            updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "修复预算已用完，正在绕过失败候选继续探索...", 0.85d);
                            CoverageImprovement alternative = improveCoverageCandidate(project, result, report, bestAccepted.code, new ArrayList<>(), new ArrayList<>(), Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.EXPLORATION, config, coverageClient, mockitoSupport, sourceText, "上一覆盖候选运行失败，不要修补或复用该候选。" + "从 currentTestCode 使用不同输入、fixture 或 stub 策略重新命中主 coverage gap。");
                            String alternativeHash = GenerationRepairPolicy.testCodeFingerprint(alternative.code);
                            if (!seenCode.add(alternativeHash)) {
                                return stopAfterRepeatedExploration(result, report, coverageFailureStatus(bestAccepted, config), alternative);
                            }
                            candidateCode = alternative.code;
                            generationPreflightNeeded = true;
                            continue;
                        }
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        return stopCoverage(result, report, coverageFailureStatus(bestAccepted, config), CoverageStopReason.TEST_FAILURE, run.getSnapshot().getMessage());
                    }
                    // This candidate proves that all earlier compile/runtime defects are fixed. Do not send stale
                    // failures into a pure coverage-gap improvement prompt.
                    compilerDiagnosticHistory.clear();
                    runtimeDiagnosticHistory.clear();
                    AcceptedCoverageCandidate selected = chooseCoverageCandidate(bestAccepted, candidateCode, run.getSnapshot(), run.getGaps());
                    boolean accepted = selected != bestAccepted;
                    bestAccepted = selected;
                    if (accepted) {
                        acceptCoverageCandidate(result, report, template, bestAccepted);
                        report.incrementAcceptedCandidates();
                    } else
                        restoreReportCheckpoint(report, bestAccepted);
                    updateCoverageProgress(report, listener, config, CoveragePhase.ANALYZING, attemptBudget.totalCalls() + 1, "候选测量完成，正在分析当前方法的行和分支覆盖率...", 0.75d);
                    boolean targetReached = coverageTargetReached(bestAccepted, config);
                    boolean hasActionableGaps = bestAccepted != null && !bestAccepted.gaps.isEmpty();
                    boolean explorationAvailable = canImprove(coverageClient, attemptBudget, config, CoverageAttemptKind.EXPLORATION);
                    if (CoverageLoopPolicy.perfect(bestAccepted == null ? null : bestAccepted.snapshot) || (targetReached && !hasActionableGaps)) {
                        report.setStatus(CoverageStatus.PASSED);
                        report.setStopReason(CoverageStopReason.TARGET_REACHED);
                        report.setMessage(CoverageLoopPolicy.perfect(bestAccepted.snapshot) ? "生成测试已达到满覆盖。" : "生成测试已达到覆盖率目标，且没有可继续处理的覆盖缺口。");
                        break;
                    }
                    if (!accepted) {
                        report.incrementNoProgressCandidates();
                        restoreAcceptedCandidate(result, report, template, bestAccepted);
                        if (CoverageLoopPolicy.shouldContinueImproving(bestAccepted == null ? null : bestAccepted.snapshot, hasActionableGaps, explorationAvailable)) {
                            updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, "本轮无覆盖增益，正在从最佳候选尝试不同输入策略...", 0.85d);
                            CoverageImprovement alternative = improveCoverageCandidate(project, result, report, bestAccepted.code, new ArrayList<>(), new ArrayList<>(), Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.EXPLORATION, config, coverageClient, mockitoSupport, sourceText, "上一候选编译和运行成功但覆盖率没有任何增量，已被回滚。" + "必须保留 currentTestCode，并针对尚未覆盖的单个分支采用不同输入/fixture策略；" + "不要重复上一种反射、Mock 或参数构造方案。");
                            String alternativeHash = GenerationRepairPolicy.testCodeFingerprint(alternative.code);
                            if (!seenCode.add(alternativeHash)) {
                                stopAfterRepeatedExploration(result, report, coverageStatusForBest(bestAccepted, config, CoverageStatus.BELOW_THRESHOLD), alternative);
                                break;
                            }
                            candidateCode = alternative.code;
                            generationPreflightNeeded = true;
                            continue;
                        }
                        report.setStatus(coverageStatusForBest(bestAccepted, config, CoverageStatus.BELOW_THRESHOLD));
                        report.setStopReason(CoverageStopReason.NO_PROGRESS);
                        report.setMessage(targetReached ? "覆盖率已达标；后续候选无增益，已保留本次最佳可用版本。" : "候选测试无覆盖增益，已回滚到本次最佳可用版本。");
                        break;
                    }
                    if (!CoverageLoopPolicy.shouldContinueImproving(bestAccepted.snapshot, hasActionableGaps, explorationAvailable)) {
                        report.setStatus(coverageStatusForBest(bestAccepted, config, CoverageStatus.BELOW_THRESHOLD));
                        report.setStopReason(hasActionableGaps ? CoverageStopReason.MAX_ROUNDS : CoverageStopReason.NO_PROGRESS);
                        report.setMessage(!hasActionableGaps ? "当前覆盖率仍有遗漏，但未识别到可继续处理的覆盖缺口。" : coverageClient == null ? (targetReached ? "覆盖率已达标；大模型未启用，无法继续提高覆盖率。" : "大模型未启用，仅生成覆盖率报告。") : (targetReached ? "覆盖率已达标，并已继续探索至覆盖率补测轮次上限。" : "已达到覆盖率补测轮次上限。"));
                        break;
                    }
                    updateCoverageProgress(report, listener, config, CoveragePhase.IMPROVING, attemptBudget.totalCalls() + 1, targetReached ? "覆盖率已达标，正在使用剩余轮次继续提高覆盖率..." : "正在把未覆盖目标反馈给大模型...", 0.85d);
                    CoverageImprovement improvement = improveCoverageCandidate(project, result, report, candidateCode, new ArrayList<>(), new ArrayList<>(), Set.of(), Set.of(), attemptBudget, CoverageAttemptKind.EXPLORATION, config, coverageClient, mockitoSupport, sourceText, "只新增命中 coverage.gaps 的测试，保持当前已通过且有覆盖贡献的测试不变。");
                    String improved = improvement.code;
                    String improvedHash = GenerationRepairPolicy.testCodeFingerprint(improved);
                    if (!seenCode.add(improvedHash)) {
                        stopAfterRepeatedExploration(result, report, coverageStatusForBest(bestAccepted, config, CoverageStatus.BELOW_THRESHOLD), improvement);
                        break;
                    }
                    candidateCode = improved;
                    generationPreflightNeeded = true;
                }
            }
            GeneratedTestFile finalFile = result.getGeneratedTestFile();
            updateCoverageProgress(report, listener, config, CoveragePhase.VALIDATING, attemptBudget.totalCalls() + 1, "正在校验最终测试代码...", 0.97d);
            ValidationResult validation = compilation.validateCode(project, psiFile, finalFile, finalFile.getContent());
            result.setValidationResult(validation);
            updateCoverageProgress(report, listener, config, CoveragePhase.COMPLETED, attemptBudget.totalCalls() + 1, "覆盖率闭环完成。", 1.0d);
            return result;
        } catch (CoverageModelException ex) {
            restoreAcceptedCandidate(result, report, coverageTemplate, bestAccepted);
            GenerationSupport.LOG.warn("UnitMind coverage: model improvement failed after " + report.getRounds() + " calls", ex);
            CoverageStatus fallback = report.getGenerated().isAvailable() ? CoverageStatus.BELOW_THRESHOLD : CoverageStatus.TEST_FAILED;
            CoverageStatus status = coverageStatusForBest(bestAccepted, config, fallback);
            return stopCoverage(result, report, status, CoverageStopReason.MODEL_ERROR, ex.getMessage());
        } catch (WorkflowBudget.Exceeded exhausted) {
            if (report.getPhase() == CoveragePhase.DIAGNOSING_SUT_BUG) {
                // Optional diagnosis cannot replace the original failing test and oracle decision.
                report.setSourceBugAnalysis(SourceBugAnalysis.failed("源码缺陷归因未完成，" + exhausted.reason()));
                stopForOracle(result, report);
            } else {
                restoreAcceptedCandidate(result, report, coverageTemplate, bestAccepted);
                var budget = WorkflowBudget.current();
                var reason = budget != null && budget.hasTerminalModelFailure()
                        ? CoverageStopReason.MODEL_ERROR : CoverageStopReason.WORKFLOW_BUDGET_EXHAUSTED;
                var status = bestAccepted == null ? CoverageStatus.NEEDS_REVIEW : coverageFailureStatus(bestAccepted, config);
                stopCoverage(result, report, status, reason, exhausted.reason()
                        + (bestAccepted == null ? "，尚未完成覆盖率测量。" : "，已保留通过验证的最佳覆盖率结果。"));
            }
            throw exhausted;
        } catch (ProcessCanceledException ex) {
            // 用户取消必须按取消语义向上传递给 Task.Backgroundable，不能误报环境错误。
            if (report.getPhase() != CoveragePhase.DIAGNOSING_SUT_BUG)
                restoreAcceptedCandidate(result, report, coverageTemplate, bestAccepted);
            stopCoverage(result, report, CoverageStatus.CANCELLED, CoverageStopReason.CANCELLED, "覆盖率执行已取消。");
            throw ex;
        } catch (Exception ex) {
            restoreAcceptedCandidate(result, report, coverageTemplate, bestAccepted);
            GenerationSupport.LOG.warn("UnitMind coverage: loop failed", ex);
            return stopCoverage(result, report, CoverageStatus.ENVIRONMENT_ERROR, CoverageStopReason.ENVIRONMENT_ERROR, support.safeMessage(ex));
        } finally {
            report.setDurationMillis(System.currentTimeMillis() - started);
            logCoverageOutcome(report);
        }
    }

    /**
     * 补充证据续修：把用户在“补充要求”中输入的证据注入为 USER_REQUIREMENT 权威场景，
     * 再从当前测试代码重跑覆盖率闭环。轻量实现——闭环状态每次都从 currentCode 重建，
     * 不做跨调用持久化；续修次数受 {@code unitmind.coverage.maxEvidenceResumes} 限制。
     */
    GenerationResult resumeCoverageLoopWithEvidence(Project project, PsiFile psiFile, GenerationResult result, String currentCode, String evidence, BooleanSupplier cancelled, CoverageProgressListener progress) {
        if (result == null || result.getMethodModel() == null || result.getGeneratedTestFile() == null) {
            throw new IllegalArgumentException("缺少被测方法或候选测试代码，无法续修。");
        }
        CoverageReport stopped = result.getCoverageReport();
        if (stopped == null || stopped.getStopReason() != CoverageStopReason.ORACLE_INCONCLUSIVE) {
            throw new IllegalArgumentException("当前结果不是 Oracle 证据不足停止态，无法补充证据续修。");
        }
        if (evidence == null || evidence.isBlank()) {
            throw new IllegalArgumentException("补充证据不能为空。");
        }
        CoverageConfig config = support.effectiveCoverageConfig();
        if (!GenerationRepairPolicy.evidenceResumeAllowed(result.getEvidenceResumeCount(), config)) {
            throw new IllegalArgumentException("补充证据续修次数已达上限（" + config.getMaxEvidenceResumes() + "）。请人工确认失败测试，或重新生成后再试。");
        }
        result.getScenarios().add(GenerationRepairPolicy.buildEvidenceScenario(evidence.strip(), stopped.getFailingTestNamesAtStop(), result.getEvidenceResumeCount() + 1));
        // 先计数再运行：取消的续修同样消耗额度，倾向保护模型预算而非反复试探。
        result.setEvidenceResumeCount(result.getEvidenceResumeCount() + 1);
        return runCoverageLoop(project, psiFile, result, currentCode, cancelled, progress);
    }

    CoverageImprovement improveCoverageCandidate(Project project, GenerationResult result, CoverageReport report, String currentCode, List<CompileDiagnostic> compilerDiagnostics, List<com.casc.unittestagent.model.RuntimeDiagnostic> runtimeDiagnostics, Set<String> runtimeFailingTestNames, Set<String> runtimePassedTestNames, CoverageAttemptBudget attemptBudget, CoverageAttemptKind attemptKind, CoverageConfig config, LlmClient client, MockitoStaticMockSupport mockitoSupport, String productionClassSource, String instruction) throws CoverageModelException {
        MethodModel method = result.getMethodModel();
        LlmResponseFormatException previousFormatFailure = null;
        int formatRetries = 0;
        int transportRetries = 0;
        int unchangedResponses = 0;
        int declinedTargets = 0;
        String previousAttemptSummary = "";
        if (attemptBudget == null || !attemptBudget.canUse(attemptKind, config)) {
            throw new CoverageModelException("当前类型的覆盖率模型调用预算已用完。", null);
        }
        var arrangeProof = SourceBackedArrangeRepair.analyze(method, result.getSymbolSnapshot(), GenerationRepairPolicy.sourceBackedArrangeSources(project, result.getSymbolSnapshot(), productionClassSource), currentCode, runtimeDiagnostics, GenerationRepairPolicy.methodNames(GenerationRepairPolicy.failingTestNames(runtimeDiagnostics)));
        while (true) {
            int iteration = attemptBudget.totalCalls() + 1;
            LlmGenerationRequest request = ReadAction.compute(() -> support.buildLlmRequest(project, method, support.executableScenarios(result.getScenarios()), method.getMethodBodyText(), result.getSymbolSnapshot()));
            request.setClassSourceCode(productionClassSource);
            support.applyGenerationScope(request, result);
            request.setExistingTestCodeSummary(currentCode);
            request.setCompilerDiagnostics(compilerDiagnostics);
            request.setRuntimeDiagnostics(runtimeDiagnostics);
            request.setCoverageReport(report);
            request.setRepairAttempt(iteration);
            support.applyMockitoSupport(request, mockitoSupport);
            request.setMockUsagePolicy(support.mockPolicyForExistingCode(currentCode));
            request.setFocusTestIds(runtimeDiagnostics == null ? List.of() : runtimeDiagnostics.stream().filter(java.util.Objects::nonNull).map(RuntimeDiagnostic::getTestId).filter(id -> id != null && !id.isBlank()).toList());
            request.setFailingTestIds(runtimeFailingTestNames == null ? List.of() : new ArrayList<>(runtimeFailingTestNames));
            request.setPassedTestIds(runtimePassedTestNames == null ? List.of() : new ArrayList<>(runtimePassedTestNames));
            request.setPreviousAttemptSummary(previousAttemptSummary);
            GenerationRepairPolicy.configureSourceBackedArrange(request, arrangeProof);
            String effectiveInstruction = instruction == null ? "" : instruction;
            if (previousFormatFailure != null) {
                String expected = attemptKind == CoverageAttemptKind.EXPLORATION
                        ? "additionalMethods 应只包含新测试和必要的私有辅助方法。"
                        : runtimeDiagnostics != null && !runtimeDiagnostics.isEmpty()
                        ? "运行修复按当前模式提供 methodPatches 或终止诊断。" : "编译修复请提供完整 testCode。";
                effectiveInstruction += "\n请按当前 taskMode 返回 JSON。" + expected + "上次错误：" + support.safeMessage(previousFormatFailure);
            }
            if (unchangedResponses > 0) {
                effectiveInstruction += attemptKind == CoverageAttemptKind.REPAIR ? "\n上一轮修复返回的 testCode 与 currentTestCode 完全相同，错误仍然存在。" + "先按 testId 在 currentTestCode 中定位完整失败测试，再用 stackTrace、context.methodSourceCode、" + "branches、constraints 和 callContexts 找到使原测试意图未成立的最早原因。" + "sourceSnippet/compilerDiagnostics.snippet 非空时作为精确定位线索；为空时不得因此放弃。" + "这次必须修改失败测试的 Arrange、Act 或 Assert 中与根因对应的代码。" + "若是成功/正常/有效场景的意外异常，必须修复输入、fixture、前置条件或 mock 依赖返回值，" + "不得把实际异常改成 assertThrows，也不得再次原样返回。" : "\n上一轮响应经 AST 增量合并后没有新增任何测试。" + "这次必须追加一个名称唯一、输入或 fixture 策略不同且命中 coverage.gaps[0] 的 @Test，" + "不得再次原样返回。";
            }
            request.setUserInstruction(effectiveInstruction.strip());
            String proposedCandidateHash = "";
            try {
                beginModelRequest(report);
                LlmGenerationResponse response = client.improveCoverage(request);
                if (response.hasAdditionalMethods()) {
                    if (attemptKind != CoverageAttemptKind.EXPLORATION || response.hasMethodPatches()
                            || response.getTestCode() != null && !response.getTestCode().isBlank()
                            || runtimeDiagnostics != null && !runtimeDiagnostics.isEmpty()
                            || compilerDiagnostics != null && !compilerDiagnostics.isEmpty()) {
                        throw new LlmResponseFormatException("additionalMethods 仅适用于独立的覆盖率探索响应。");
                    }
                    var proposal = appendCoverageMethods(currentCode, response, result, report, attemptBudget);
                    if (proposal.unchanged) {
                        // The no-progress counter has rotated the primary gap. Try each eligible
                        // target at most once, subject to the remaining exploration allowance.
                        int remainingRounds = config.getMaxRounds() - attemptBudget.explorationCalls;
                        if (++declinedTargets < CoverageLoopPolicy.focusedGaps(report, remainingRounds).size()) {
                            previousFormatFailure = null;
                            previousAttemptSummary = "上一个主缺口没有可追加的测试，请尝试本轮的主缺口。";
                            continue;
                        }
                    }
                    return proposal;
                }
                proposedCandidateHash = response.hasMethodPatches() ? CodeFingerprint.sha256(response.getMethodPatches().stream().filter(java.util.Objects::nonNull).map(com.casc.unittestagent.llm.LlmMethodPatch::getMethodCode).collect(java.util.stream.Collectors.joining("\n"))) : GenerationRepairPolicy.testCodeFingerprint(response.getTestCode());
                boolean runtimeRepair = runtimeDiagnostics != null && !runtimeDiagnostics.isEmpty();
                // 响应形态契约必须先于仲裁枚举解析检查：否则形态违约（如运行修复返回整类
                // testCode、disposition 为空）会以普通 IllegalArgumentException 终止闭环，
                // 而不是进入下面的格式重试。终止类 disposition（无补丁）是合法形态，须放行。
                boolean terminalDisposition = "SUSPECTED_SUT_BUG".equalsIgnoreCase(response.getRepairDisposition()) || "INCONCLUSIVE".equalsIgnoreCase(response.getRepairDisposition());
                if (runtimeRepair && !response.hasMethodPatches() && !terminalDisposition) {
                    throw new LlmResponseFormatException("运行修复必须返回 methodPatches，不接受整类 testCode；diagnosis 必须包含合法 repairDisposition。");
                }
                if (!runtimeRepair && response.hasMethodPatches()) {
                    throw new LlmResponseFormatException("methodPatches 仅适用于运行修复。");
                }
                OracleAssessment oracleAssessment = runtimeRepair ? support.runtimeOracleGate.assessment(response, runtimeDiagnostics) : null;
                boolean sourceBackedRepair = GenerationRepairPolicy.applySourceBackedArrange(oracleAssessment, arrangeProof);
                if (oracleAssessment != null)
                    report.setOracleAssessment(oracleAssessment);
                if (oracleAssessment != null && oracleAssessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG && !oracleAssessment.getAuthority().permitsAutomaticOracleCorrection()) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), "疑似 SUT Bug 缺少独立契约证据。"));
                }
                if (oracleAssessment != null && !GenerationRepairPolicy.oracleAuthorityReferenceSupported(request, oracleAssessment)) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    String scopeNote = GenerationRepairPolicy.evidenceScopeRejectionNote(request, oracleAssessment);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), scopeNote.isBlank() ? "oracleAuthorityRef 未引用本轮上下文中真实存在的同类型证据：" + oracleAssessment.getAuthorityRef() : scopeNote));
                }
                if (oracleAssessment != null) {
                    if (!sourceBackedRepair)
                        GenerationRepairPolicy.normalizeUnsupportedFixtureClassification(oracleAssessment, runtimeDiagnostics);
                    GenerationRepairPolicy.reconcileWiringAssessment(oracleAssessment, runtimeDiagnostics);
                    GenerationRepairPolicy.reconcileSpringAssessment(oracleAssessment, runtimeDiagnostics);
                }
                if (oracleAssessment != null && oracleAssessment.getDisposition() == RuntimeRepairDisposition.REPAIR_TEST && oracleAssessment.getDecision() == OracleDecision.KEEP && GenerationRepairPolicy.hasOracleSensitiveFailure(runtimeDiagnostics) && !sourceBackedRepair && !GenerationRepairPolicy.isProvenFixtureRepair(oracleAssessment, runtimeDiagnostics)) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), "当前交互或断言失败尚无充分装配证据，不能判定是测试装配错误或生产行为不符；已阻止通过改 Arrange 绕过失败。"));
                }
                if (oracleAssessment != null && oracleAssessment.getDisposition() != RuntimeRepairDisposition.REPAIR_TEST) {
                    if (arrangeProof.proven() && oracleAssessment.getDisposition() == RuntimeRepairDisposition.INCONCLUSIVE && oracleAssessment.getDecision() == OracleDecision.KEEP) {
                        attemptBudget.consume(attemptKind, report);
                        if (attemptBudget.canUse(attemptKind, config)) {
                            previousAttemptSummary = "确定性源码证据只授权输入修复，不授权改 Oracle；必须返回局部输入补丁：" + String.join("；", arrangeProof.evidence());
                            continue;
                        }
                    }
                    return CoverageImprovement.terminal(currentCode, oracleAssessment, request);
                }
                if (oracleAssessment != null && RuntimeOracleGate.automaticOracleCorrectionBlocked(oracleAssessment, config.isStrictOracleGate())) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), config.isStrictOracleGate() && oracleAssessment.getAuthority().permitsAutomaticOracleCorrection() ? RuntimeOracleGate.strictOracleGateMessage(oracleAssessment) : GenerationRepairPolicy.unsafeAuthorityMessage(oracleAssessment)));
                    return CoverageImprovement.terminal(currentCode, oracleAssessment, request);
                }
                Set<String> editableTests = runtimeFailingTestNames == null || runtimeFailingTestNames.isEmpty() ? GenerationRepairPolicy.failingTestNames(runtimeDiagnostics) : runtimeFailingTestNames;
                String modelCode = response.hasMethodPatches() ? support.coverageTestClassStabilizer.applyMethodPatches(currentCode, response.getMethodPatches(), editableTests) : response.getTestCode();
                GeneratedTestCodePostProcessor.ProcessedCode processed = support.generatedCodePostProcessor.processRepair(modelCode, method, currentCode);
                String nextCode = processed.getCode();
                String rawModelHash = GenerationRepairPolicy.testCodeFingerprint(modelCode);
                String postProcessedHash = GenerationRepairPolicy.testCodeFingerprint(nextCode);
                String postProcessedCode = nextCode;
                CoverageTestClassStabilizer.CandidateMode candidateMode = runtimeRepair ? CoverageTestClassStabilizer.CandidateMode.RUNTIME_METHOD_PATCH : compilerDiagnostics != null && !compilerDiagnostics.isEmpty() ? CoverageTestClassStabilizer.CandidateMode.COMPILE_REPAIR : CoverageTestClassStabilizer.CandidateMode.COVERAGE_EXPLORATION;
                nextCode = support.coverageTestClassStabilizer.stabilizeCandidate(currentCode, nextCode, candidateMode);
                String stabilizedHash = GenerationRepairPolicy.testCodeFingerprint(nextCode);
                String stabilizedCode = nextCode;
                ReflectiveAssertionNormalizer.Result normalization = ReflectiveAssertionNormalizer.normalize(nextCode);
                if (normalization.isChanged()) {
                    nextCode = normalization.getCode();
                    support.addWarnings(result, List.of("已自动解包 " + normalization.getChanges() + " 处 Method.invoke 的 InvocationTargetException，避免 assertThrows 观察到反射包装异常。"));
                }
                if (runtimeRepair) {
                    proposedCandidateHash = GenerationRepairPolicy.testCodeFingerprint(nextCode);
                    if (sourceBackedRepair)
                        SourceBackedArrangeRepair.validate(arrangeProof, currentCode, nextCode, GenerationRepairPolicy.methodNames(editableTests));
                    if (!sourceBackedRepair && !GenerationRepairPolicy.isProvenNoInteractionsContradictionRepair(currentCode, nextCode, runtimeDiagnostics)) {
                        support.runtimeOracleGate.validateRepair(oracleAssessment, currentCode, nextCode, editableTests);
                    }
                }
                support.addWarnings(result, response.getWarnings());
                support.addWarnings(result, processed.getWarnings());
                GenerationSupport.LOG.info("UnitMind coverage: structuredResponse diagnosis=" + support.safeLogValue(response.getDiagnosisRootCauseCategory()) + ", oracleDecision=" + support.safeLogValue(response.getOracleDecision()) + ", evidenceCount=" + response.getDiagnosisEvidence().size() + ", editTargets=" + response.getEdits().stream().map(edit -> support.safeLogValue(edit.getTargetMethod())).toList() + ", methodPatchCount=" + response.getMethodPatches().size());
                String currentHash = GenerationRepairPolicy.testCodeFingerprint(currentCode);
                String responseHash = GenerationRepairPolicy.testCodeFingerprint(nextCode);
                String unchangedStage = GenerationRepairPolicy.unchangedStage(currentHash, rawModelHash, postProcessedHash, stabilizedHash, responseHash);
                GenerationSupport.LOG.info("UnitMind coverage: model improvement call=" + attemptBudget.totalCalls() + ", kind=" + attemptKind + ", codeChanged=" + !currentHash.equals(responseHash) + ", currentHash=" + support.shortHash(currentHash) + ", rawModelHash=" + support.shortHash(rawModelHash) + ", postProcessedHash=" + support.shortHash(postProcessedHash) + ", stabilizedHash=" + support.shortHash(stabilizedHash) + ", normalizedHash=" + support.shortHash(responseHash) + ", runtimeDiagnostics=" + runtimeDiagnostics.size() + ", compilerDiagnostics=" + compilerDiagnostics.size() + ", rawResponseLength=" + (response.getRawResponse() == null ? 0 : response.getRawResponse().length()));
                if (currentHash.equals(responseHash)) {
                    report.recordUnchangedResponse(unchangedStage);
                    unchangedResponses++;
                    String rejectedCandidate = switch(unchangedStage) {
                        case "POST_PROCESSOR" ->
                            modelCode;
                        case "TEST_PROTECTION" ->
                            postProcessedCode;
                        case "NORMALIZATION" ->
                            stabilizedCode;
                        default ->
                            modelCode;
                    };
                    previousAttemptSummary = GenerationRepairPolicy.previousAttemptSummary(unchangedStage, runtimeFailingTestNames, runtimePassedTestNames, GenerationRepairPolicy.semanticEditSummary(currentCode, rejectedCandidate));
                    if (attemptKind == CoverageAttemptKind.EXPLORATION) {
                        report.incrementNoProgressCandidates();
                    }
                    if (unchangedResponses <= GenerationSupport.MAX_COVERAGE_UNCHANGED_RETRIES) {
                        previousFormatFailure = null;
                        // 不重置格式/传输重试预算：此前每次“无变化”重试都会恢复全部传输与格式
                        // 重试额度，单次改进调用最坏可放大出十余次模型请求且不消耗任何语义轮次。
                        GenerationSupport.LOG.info("UnitMind coverage: unchanged response, retrying with stronger instruction, kind=" + attemptKind + ", stage=" + unchangedStage + ", unchangedResponses=" + unchangedResponses);
                        continue;
                    }
                    GenerationSupport.LOG.info("UnitMind coverage: unchanged retry limit reached, kind=" + attemptKind + ", stage=" + unchangedStage + ", unchangedResponses=" + unchangedResponses);
                    return new CoverageImprovement(nextCode, rawModelHash, postProcessedHash, stabilizedHash, responseHash, true, unchangedStage);
                }
                attemptBudget.consumeChangedCandidate(attemptKind, report, true);
                return new CoverageImprovement(nextCode, rawModelHash, postProcessedHash, stabilizedHash, responseHash, false, "");
            } catch (RepairCandidateRejectedException ex) {
                var rejection = GenerationRepairPolicy.candidateRejection(ex.getStage().name(), proposedCandidateHash, ex.getMessage(), runtimeDiagnostics);
                report.recordCandidateRejection(rejection);
                // A proposed but unsafe change consumes repair budget. It is never executed,
                // never replaces currentCode, and never becomes a new runtime root cause.
                attemptBudget.consume(attemptKind, report);
                previousAttemptSummary = GenerationRepairPolicy.candidateRejectionFeedback(rejection);
                GenerationSupport.LOG.warn("UnitMind coverage: candidate rejected, stage=" + rejection.stage() + ", observed=" + rejection.observedFailureCategories() + ", hash=" + support.shortHash(proposedCandidateHash));
                if (attemptBudget.canUse(attemptKind, config))
                    continue;
                return CoverageImprovement.terminal(currentCode, GenerationRepairPolicy.rejectedCandidateAssessment(runtimeDiagnostics, previousAttemptSummary + " 修复预算已用完。"));
            } catch (LlmOutputTruncatedException ex) {
                GenerationSupport.LOG.warn("UnitMind coverage: model output truncated, semanticCall=" + iteration + ", error=" + support.safeMessage(ex));
                throw new CoverageModelException("大模型输出达到 token 上限，请缩小本轮补测或修复范围。", ex);
            } catch (LlmResponseFormatException ex) {
                previousFormatFailure = ex;
                if (formatRetries < GenerationSupport.MAX_COVERAGE_FORMAT_RETRIES) {
                    formatRetries++;
                    report.incrementFormatRetries();
                    GenerationSupport.LOG.warn("UnitMind coverage: invalid model response, semanticCall=" + iteration + ", formatRetry=" + formatRetries + ", errorType=" + ex.getClass().getSimpleName() + ", error=" + support.safeMessage(ex));
                    continue;
                }
                throw new CoverageModelException("大模型连续返回空内容或无法解析的格式，已停止补测；" + "格式重试 " + formatRetries + " 次，语义补测轮次未被占用。", ex);
            } catch (Exception ex) {
                if (ex instanceof ProcessCanceledException cancellation)
                    throw cancellation;
                if (GenerationRepairPolicy.isRetryableCoverageFailure(ex) && transportRetries < GenerationSupport.MAX_COVERAGE_TRANSPORT_RETRIES) {
                    transportRetries++;
                    report.incrementTransportRetries();
                    GenerationSupport.LOG.warn("UnitMind coverage: transient model failure, semanticCall=" + iteration + ", transportRetry=" + transportRetries + ", errorType=" + ex.getClass().getSimpleName());
                    try {
                        Thread.sleep(250L * transportRetries);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CoverageModelException("覆盖率补测网络重试被中断。", interrupted);
                    }
                    continue;
                }
                throw new CoverageModelException("覆盖率补测模型调用失败：" + support.safeMessage(ex) + "；已进行 " + transportRetries + " 次瞬时网络重试，当前最佳候选已保留。", ex);
            }
        }
    }

    private static void beginModelRequest(CoverageReport report) {
        var budget = WorkflowBudget.current();
        if (budget != null) budget.checkModelRequestAvailable();
        report.incrementModelRequests();
    }

    private CoverageImprovement appendCoverageMethods(String currentCode, LlmGenerationResponse response, GenerationResult result,
                                                       CoverageReport report, CoverageAttemptBudget budget) {
        String code;
        try {
            code = IncrementalCandidateGuard.appendMethods(currentCode, response.getAdditionalMethods());
        } catch (IllegalArgumentException | com.github.javaparser.ParseProblemException ex) {
            throw new LlmResponseFormatException("无法追加补测方法：" + ex.getMessage(), ex);
        }
        support.addWarnings(result, response.getWarnings());
        boolean unchanged = response.getAdditionalMethods().isEmpty();
        if (unchanged) {
            report.recordUnchangedResponse("MODEL_OUTPUT");
            report.incrementNoProgressCandidates();
        }
        budget.consumeChangedCandidate(CoverageAttemptKind.EXPLORATION, report, !unchanged);
        String hash = GenerationRepairPolicy.testCodeFingerprint(code);
        return new CoverageImprovement(code, hash, hash, hash, hash, unchanged, unchanged ? NO_ADDITIONS : "");
    }

    private GenerationResult stopAfterRepeatedExploration(GenerationResult result, CoverageReport report,
                                                           CoverageStatus status, CoverageImprovement proposal) {
        if (NO_ADDITIONS.equals(proposal.unchangedStage)) {
            return stopCoverage(result, report, status, CoverageStopReason.NO_PROGRESS, "模型未能为本轮覆盖缺口给出可追加的测试。");
        }
        return stopCoverage(result, report, status, CoverageStopReason.REPEATED_CODE, "覆盖率补测返回了已尝试的测试代码。");
    }

    static AcceptedCoverageCandidate chooseCoverageCandidate(AcceptedCoverageCandidate current, String code, CoverageSnapshot snapshot, List<com.casc.unittestagent.model.CoverageGap> gaps) {
        if (snapshot == null || !snapshot.isAvailable() || snapshot.getExecution() == null || !snapshot.getExecution().isFullySuccessful()) {
            return current;
        }
        if (current == null || CoverageLoopPolicy.improved(current.snapshot, current.gaps, snapshot, gaps)
                && com.casc.unittestagent.validation.JUnitExecutionEvidence.retainsInventory(
                        current.snapshot.getExecution(), snapshot.getExecution())) {
            return new AcceptedCoverageCandidate(code, snapshot, gaps);
        }
        return current;
    }

    void acceptCoverageCandidate(GenerationResult result, CoverageReport report, GeneratedTestFile template, AcceptedCoverageCandidate accepted) {
        if (result == null || report == null || template == null || accepted == null)
            return;
        // 会话失效保护：面板 invalidateGeneratedTestCode 会置空 generatedTestFile 表示
        // 用户已编辑输入、结果将按新数据重新生成；此时跳过候选回写，避免被取消的循环
        // 把旧候选写回共享对象（用户主动停止不会置空，最佳候选仍正常保留）。
        if (result.getGeneratedTestFile() == null) {
            report.setGenerated(accepted.snapshot);
            report.setCandidateEvidence(accepted.snapshot.getCandidateEvidence());
            report.setGaps(new ArrayList<>(accepted.gaps));
            report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(accepted.code));
            return;
        }
        result.setGeneratedTestFile(support.copyWithContent(template, accepted.code));
        report.setGenerated(accepted.snapshot);
        report.setCandidateEvidence(accepted.snapshot.getCandidateEvidence());
        report.setGaps(new ArrayList<>(accepted.gaps));
        report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(accepted.code));
    }

    void restoreAcceptedCandidate(GenerationResult result, CoverageReport report, GeneratedTestFile template, AcceptedCoverageCandidate accepted) {
        acceptCoverageCandidate(result, report, template, accepted);
    }

    /**
     * 运行失败会产生一个不可用 snapshot；修复提示仍应看到上一个可运行检查点的缺口。
     */
    void restoreReportCheckpoint(CoverageReport report, AcceptedCoverageCandidate accepted) {
        if (report == null || accepted == null)
            return;
        report.setGenerated(accepted.snapshot);
        report.setCandidateEvidence(accepted.snapshot.getCandidateEvidence());
        report.setGaps(new ArrayList<>(accepted.gaps));
        report.setCodeHash(GenerationRepairPolicy.testCodeFingerprint(accepted.code));
    }

    boolean coverageTargetReached(AcceptedCoverageCandidate accepted, CoverageConfig config) {
        return accepted != null && CoverageLoopPolicy.reached(accepted.snapshot, config);
    }

    /**
     * 继续探索失败时保留最佳检查点的成功语义，不把已经达标的结果降级。
     */
    CoverageStatus coverageStatusForBest(AcceptedCoverageCandidate accepted, CoverageConfig config, CoverageStatus fallback) {
        return coverageTargetReached(accepted, config) ? CoverageStatus.PASSED : fallback;
    }

    CoverageStatus coverageFailureStatus(AcceptedCoverageCandidate accepted, CoverageConfig config) {
        return coverageStatusForBest(accepted, config, accepted == null ? CoverageStatus.TEST_FAILED : CoverageStatus.BELOW_THRESHOLD);
    }

    void logCoverageOutcome(CoverageReport report) {
        if (report == null)
            return;
        CoverageSnapshot generated = report.getGenerated();
        String line = generated != null && generated.isAvailable() ? String.format(Locale.ROOT, "%.4f", generated.getLine().getRate()) : "unavailable";
        String branch = generated != null && generated.isAvailable() && generated.getBranch().isApplicable() ? String.format(Locale.ROOT, "%.4f", generated.getBranch().getRate()) : "n/a";
        GenerationSupport.LOG.info("UnitMind coverage outcome: status=" + report.getStatus() + ", engineRevision=" + GenerationSupport.COVERAGE_ENGINE_REVISION + ", stopReason=" + report.getStopReason() + ", semanticRounds=" + report.getRounds() + ", explorationRounds=" + report.getExplorationRounds() + ", repairRounds=" + report.getRepairRounds() + ", modelRequests=" + report.getModelRequests() + ", transportRetries=" + report.getTransportRetries() + ", formatRetries=" + report.getFormatRetries() + ", acceptedCandidates=" + report.getAcceptedCandidates() + ", compileFailures=" + report.getCompileFailures() + ", runtimeFailures=" + report.getRuntimeFailures() + ", noProgressCandidates=" + report.getNoProgressCandidates() + ", runtimeNoProgressCandidates=" + report.getRuntimeNoProgressCandidates() + ", unchangedResponses=" + report.getUnchangedResponses() + ", modelUnchangedResponses=" + report.getModelUnchangedResponses() + ", discardedChanges=" + report.getDiscardedChanges() + ", candidateRejections=" + report.getCandidateRejections().size() + ", lastUnchangedStage=" + report.getLastUnchangedStage() + ", lineRate=" + line + ", branchRate=" + branch + ", durationMs=" + report.getDurationMillis());
    }

    static int rememberRepeatedTransition(Map<String, Integer> transitions, String currentHash, String candidateHash) {
        if (transitions == null)
            return 1;
        String key = (currentHash == null ? "" : currentHash) + "->" + (candidateHash == null ? "" : candidateHash);
        return transitions.merge(key, 1, Integer::sum);
    }

    static boolean shouldRetryHistoricalRepair(int repeatCount, CoverageAttemptBudget budget, CoverageConfig config) {
        return repeatCount <= GenerationSupport.MAX_HISTORICAL_REPAIR_RETRIES && budget != null && budget.canUse(CoverageAttemptKind.REPAIR, config);
    }

    boolean canImprove(LlmClient client, CoverageAttemptBudget budget, CoverageConfig config, CoverageAttemptKind kind) {
        return client != null && budget != null && budget.canUse(kind, config);
    }

    void rememberCompilerDiagnostics(List<CompileDiagnostic> history, List<CompileDiagnostic> diagnostics) {
        history.clear();
        if (diagnostics == null)
            return;
        Set<String> seen = new LinkedHashSet<>();
        for (CompileDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            String key = diagnostic.getCode() + "|" + diagnostic.getLine() + "|" + diagnostic.getColumn() + "|" + diagnostic.getSourceOrigin() + "|" + diagnostic.getMessage();
            if (seen.add(key))
                history.add(diagnostic);
            if (history.size() >= 12)
                break;
        }
    }

    void logCompilerDiagnostics(int candidate, List<CompileDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty()) {
            GenerationSupport.LOG.info("UnitMind coverage: candidate=" + candidate + " compile failed without diagnostics");
            return;
        }
        int count = Math.min(5, diagnostics.size());
        for (int index = 0; index < count; index++) {
            CompileDiagnostic diagnostic = diagnostics.get(index);
            GenerationSupport.LOG.info("UnitMind coverage: candidate=" + candidate + " compileDiagnostic=" + support.safeLogValue(diagnostic.getCode()) + " line=" + diagnostic.getLine() + " origin=" + support.safeLogValue(diagnostic.getSourceOrigin()) + " message=" + support.safeLogValue(diagnostic.getMessage()));
        }
    }

    void logRuntimeDiagnostics(int candidate, List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty()) {
            GenerationSupport.LOG.info("UnitMind coverage: candidate=" + candidate + " test failed without diagnostics");
            return;
        }
        int count = Math.min(5, diagnostics.size());
        for (int index = 0; index < count; index++) {
            RuntimeDiagnostic diagnostic = diagnostics.get(index);
            GenerationSupport.LOG.info("UnitMind coverage: candidate=" + candidate + " runtimeDiagnostic test=" + support.safeLogValue(diagnostic.getTestId()) + " exception=" + support.safeLogValue(diagnostic.getExceptionType()) + " category=" + support.safeLogValue(diagnostic.getCategory()) + " failurePhase=" + diagnostic.getFailurePhase() + " fixtureField=" + support.safeLogValue(diagnostic.getFixtureField()) + " wiringEvidence=" + support.safeLogValue(diagnostic.getMockWiringEvidence().stream().map(e -> e.category() + ":" + e.subject() + "->" + e.receiver() + "@L" + e.line() + ":test=" + e.testHash() + ":production=" + e.productionHash()).toList().toString()) + " originLocations=" + diagnostic.getOriginLocations().stream().map(origin -> origin.testId() + ":" + origin.sourceLine()).toList() + " expectedValue=" + support.safeLogValue(diagnostic.getExpectedValue()) + " actualValue=" + support.safeLogValue(diagnostic.getActualValue()) + " expectedException=" + support.safeLogValue(diagnostic.getExpectedExceptionType()) + " actualException=" + support.safeLogValue(diagnostic.getActualExceptionType()) + " rootCause=" + support.safeLogValue(diagnostic.getRootCauseType()) + " rootCauseMessage=" + support.safeLogValue(diagnostic.getRootCauseMessage()) + " sharedContext=" + diagnostic.isSharedContextFailure() + " secondary=" + diagnostic.isContextFailureSecondary() + " contextKey=" + diagnostic.getContextKey() + " primaryTest=" + support.safeLogValue(diagnostic.getPrimaryFailureTestId()) + " evidenceArchive=" + support.safeLogValue(diagnostic.getEvidenceArchivePath()) + " message=" + support.safeLogValue(diagnostic.getMessage()));
        }
    }

    void updateCoverageProgress(CoverageReport report, CoverageProgressListener listener, CoverageConfig config, CoveragePhase phase, int candidate, String text, double fraction) {
        double visualFraction = coverageProgressFraction(config, phase, candidate, fraction);
        report.updateProgress(phase, candidate, text, visualFraction);
        listener.update(text, visualFraction);
    }

    /**
     * 把每个候选内部会重复的阶段映射到全局单调进度区间。
     * 候选闭环占 6%-84%，余下区间留给最终校验。
     */
    static double coverageProgressFraction(CoverageConfig config, CoveragePhase phase, int candidate, double fallback) {
        if (phase == CoveragePhase.PREPARING)
            return 0.03d;
        if (phase == CoveragePhase.VALIDATING)
            return 0.96d;
        if (phase == CoveragePhase.COMPLETED)
            return 1.0d;
        if (phase != CoveragePhase.COMPILING && phase != CoveragePhase.EXECUTING && phase != CoveragePhase.ANALYZING && phase != CoveragePhase.IMPROVING) {
            return fallback;
        }
        int maxCandidates = Math.max(1, (config == null ? 10 : config.getMaxRounds() + config.getMaxRepairRounds()) + 1);
        int candidateIndex = Math.max(0, Math.min(maxCandidates - 1, candidate - 1));
        double local = switch(phase) {
            case COMPILING ->
                0.12d;
            case EXECUTING ->
                0.48d;
            case ANALYZING ->
                0.78d;
            case IMPROVING ->
                0.98d;
            default ->
                0d;
        };
        return 0.06d + ((candidateIndex + local) / maxCandidates) * 0.78d;
    }

    private GenerationResult stopForOracle(GenerationResult result, CoverageReport report) {
        var assessment = report.getOracleAssessment();
        return stopCoverage(result, report, GenerationRepairPolicy.coverageStatusForOracle(assessment),
                GenerationRepairPolicy.coverageStopReasonForOracle(assessment),
                GenerationRepairPolicy.oracleStopMessage(assessment, report.getFailingTestNamesAtStop()));
    }

    GenerationResult stopCoverage(GenerationResult result, CoverageReport report, CoverageStatus status, CoverageStopReason reason, String message) {
        report.setStatus(status);
        report.setStopReason(reason);
        report.setMessage(message);
        report.setProgressMessage(message);
        result.setCoverageReport(report);
        return result;
    }
}
