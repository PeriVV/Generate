package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CompiledTestArtifact;
import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.coverage.CoverageLoopPolicy;
import com.casc.unittestagent.coverage.CoverageRunResult;
import com.casc.unittestagent.coverage.MockitoRuntimeDiagnosticEnricher;
import com.casc.unittestagent.coverage.MockitoNoInteractionsContradictionGuard;
import com.casc.unittestagent.coverage.ProjectTestEnvironment;
import com.casc.unittestagent.coverage.Slf4jMockVerificationGuard;
import com.casc.unittestagent.coverage.MissingFixtureDependencyDetector;
import com.casc.unittestagent.coverage.FixtureLifecycleAnalyzer;
import com.casc.unittestagent.coverage.MockWiringAnalyzer;
import com.casc.unittestagent.coverage.FixturePreparationAnalyzer;
import com.casc.unittestagent.coverage.SharedStubAnalyzer;
import com.casc.unittestagent.coverage.UnusedStubCleanup;
import com.casc.unittestagent.coverage.SpringFixtureAnalyzer;
import com.casc.unittestagent.coverage.RunnableTestSelector;
import com.casc.unittestagent.model.RunnableTestSelectionReport;
import com.casc.unittestagent.generator.GeneratedTestCodePostProcessor;
import com.casc.unittestagent.generator.SourceImportPreflight;
import com.casc.unittestagent.generator.ClassRuntimeRepairStabilizer;
import com.casc.unittestagent.generator.RuntimeOracleGate;
import com.casc.unittestagent.generator.SourceBackedArrangeRepair;
import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoveragePhase;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.CoverageStopReason;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.ClassGenerationResult;
import com.casc.unittestagent.model.ClassJUnitRepairAttempt;
import com.casc.unittestagent.model.ClassJUnitRepairReport;
import com.casc.unittestagent.model.ClassJUnitRepairScope;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.ClassJUnitStopReason;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.OracleAuthority;
import com.casc.unittestagent.model.OracleDecision;
import com.casc.unittestagent.model.RuntimeRepairDisposition;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.TestExecutionSummary;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.intellij.openapi.application.PathManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import com.casc.unittestagent.service.UnitTestGenerationService.*;

/**
 * JUnit validation, focused runtime repair, runnable selection and final-file regression.
 */
final class RuntimeValidationService {

    private final GenerationSupport support;

    private final CompileRepairService compilation;

    RuntimeValidationService(GenerationSupport support, CompileRepairService compilation) {
        this.support = support;
        this.compilation = compilation;
    }

    /**
     * 对已经聚合且编译通过的整类测试执行最终 JUnit，并在独立预算内做单调运行修复。
     * 本闭环不计算类级覆盖率；任何候选只有在保护既有通过测试且减少失败集合时才会被接纳。
     */
    ClassGenerationResult runFinalClassJUnitRepair(Project project, PsiFile psiFile, ClassGenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress) {
        runJUnitValidation(project, psiFile, result, currentCode, cancelled, progress, true);
        result.setClassJUnitRepairReport(result.getRuntimeValidationReport());
        return result;
    }

    /**
     * 只做编译、真实执行和分类修复，不启动覆盖率探索或检查覆盖率阈值。
     */
    GenerationResult runRuntimeValidation(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runJUnitValidation(project, psiFile, result, code, cancelled, progress, true);
    }

    /**
     * Environment proof is separate from the future generated candidate.
     */
    boolean preflightEnvironment(Project project, PsiFile source, GenerationResult result, BooleanSupplier cancelled, CoverageProgressListener progress) {
        progress.update("正在预检生产源码与 JUnit 运行环境...", 0.02);
        var environment = support.resolveExecutionEnvironment(project, source, cancelled);
        if (environment.isUsable())
            result.getWorkflowReport().setEnvironmentHash(com.casc.unittestagent.coverage.CandidateEvidenceFactory.capture(environment, "").identity().environmentHash());
        var validation = new com.casc.unittestagent.coverage.EnvironmentPreflightService(support.sandboxCompiler, support.coverageExecutor).verify(environment, support.targetClassName(result), support.effectiveCoverageConfig(), cancelled);
        if (validation.getStatus() != ValidationStatus.ENVIRONMENT_ERROR)
            return true;
        result.setValidationResult(validation);
        String message = validation.getDiagnostics().isEmpty() ? "测试执行环境预检失败。" : validation.getDiagnostics().get(0).getMessage();
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.ENVIRONMENT_ERROR);
        runtime.setStopReason(ClassJUnitStopReason.ENVIRONMENT_ERROR);
        runtime.setMessage(message);
        result.setRuntimeValidationReport(runtime);
        support.addWarnings(result, List.of("生成前环境预检未通过，尚未请求模型：" + message));
        return false;
    }

    /**
     * Explicitly retain passing test method groups; never invokes a model or weakens assertions.
     */
    GenerationResult retainRunnableTests(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return retainRunnableTests(project, psiFile, result, code, cancelled, progress, true);
    }

    GenerationResult retainRunnableTests(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress, boolean measureCoverage) {
        return retainRunnableTests(project, psiFile, result, code, cancelled, progress, measureCoverage, null);
    }

    GenerationResult retainRunnableTests(Project project, PsiFile psiFile, GenerationResult result, String code,
                                         BooleanSupplier cancelled, CoverageProgressListener progress, boolean measureCoverage,
                                         Set<String> removableMembers) {
        long started = System.currentTimeMillis();
        String original = code == null ? "" : code;
        var priorExclusions = result.getRunnableTestSelectionReport().getActiveExclusionOrigins();
        var selection = new RunnableTestSelectionReport();
        selection.setOriginalCode(original);
        selection.inheritExclusions(priorExclusions);
        result.setFinalTestFileReport(new com.casc.unittestagent.model.FinalTestFileReport());
        selection.setStatus(RunnableTestSelectionReport.Status.RUNNING);
        result.setRunnableTestSelectionReport(selection);
        result.setRuntimeValidationReport(ClassJUnitRepairReport.status(ClassJUnitStatus.NOT_RUN));
        if (result instanceof ClassGenerationResult classResult)
            classResult.setClassJUnitRepairReport(result.getRuntimeValidationReport());
        result.setValidationResult(ValidationResult.status(ValidationStatus.NOT_RUN));
        CoverageReport coverage = CoverageReport.status(CoverageStatus.NOT_RUN);
        result.setCoverageReport(coverage);
        try {
            if (psiFile == null || result.getMethodModel() == null || result.getGeneratedTestFile() == null || original.isBlank())
                throw new IllegalArgumentException("缺少被测源码或待筛选的测试代码");
            String source = ReadAction.compute(psiFile::getText);
            String sourceHash = CodeFingerprint.sha256(source);
            selection.setSourceHash(sourceHash);
            coverage.setSourceHash(sourceHash);
            // Persist before the first execution; the .txt extension cannot enter Java compilation.
            Path base = Path.of(PathManager.getSystemPath(), "unitmind", "test-selections");
            Files.createDirectories(base);
            Path archive = Files.createTempDirectory(base, "selection-");
            Path originalPath = archive.resolve("OriginalTest.java.txt");
            Files.writeString(originalPath, original, StandardCharsets.UTF_8);
            selection.setArchivePath(originalPath.toString());
            var environment = support.resolveExecutionEnvironment(project, psiFile, cancelled);
            if (!environment.isUsable())
                throw new IllegalStateException(environment.getDiagnostics().stream().findFirst().map(com.casc.unittestagent.model.CompileDiagnostic::getMessage).orElse("无法复用项目执行环境"));
            coverage.setRuntimeConfigurationOrigin(environment.getRuntimeConfiguration().getOrigin());
            CoverageConfig config = support.effectiveCoverageConfig();
            GeneratedTestFile template = result.getGeneratedTestFile();
            var sourceImports = SourceImportPreflight.prepare(project, psiFile, original);
            var selected = new RunnableTestSelector().select(sourceImports.code(),
                    (candidate, measure) -> executeSelectionCandidate(environment, template, candidate,
                            support.targetClassName(result), result.getMethodModel(), source, config, measure, cancelled),
                    cancelled, progress, measureCoverage, removableMembers);
            var completed = selected.report();
            completed.setOriginalCode(original);
            completed.inheritExclusions(priorExclusions);
            if (sourceImports.changed())
                completed.setMessage(completed.getMessage() + " 已依据生产源码补齐类型导入：" + String.join(", ", sourceImports.imports()));
            completed.setSourceHash(sourceHash);
            completed.setArchivePath(originalPath.toString());
            selection = completed;
            result.setRunnableTestSelectionReport(completed);
            var details = new JSONObject().put("status", completed.getStatus().name()).put("runtimeConfigurationOrigin", environment.getRuntimeConfiguration().getOrigin()).put("sourceHash", sourceHash).put("originalCodeHash", CodeFingerprint.sha256(original)).put("selectedCodeHash", CodeFingerprint.sha256(completed.getSelectedCode())).put("originalMethodGroups", completed.getOriginalMethods()).put("executions", completed.getExecutions()).put("runtimeEvidenceArchives", completed.getRuntimeEvidenceArchives()).put("retainedTests", completed.getRetainedTests()).put("removedHelpers", completed.getRemovedHelpers()).put("message", completed.getMessage());
            if (selected.finalProbe() != null) {
                var snapshot = selected.finalProbe().run().getSnapshot();
                details.put("coverage", new JSONObject().put("available", snapshot.isAvailable()).put("scope", snapshot.getMeasurementScope()).put("measuredMethods", snapshot.getMeasuredMethods()).put("lineCovered", snapshot.getLine().getCovered()).put("lineMissed", snapshot.getLine().getMissed()).put("branchCovered", snapshot.getBranch().getCovered()).put("branchMissed", snapshot.getBranch().getMissed()).put("engineRevision", GenerationSupport.COVERAGE_ENGINE_REVISION).put("testsPassed", snapshot.getExecution().getSucceeded()).put("lineRate", snapshot.isAvailable() ? snapshot.getLine().getRate() : JSONObject.NULL).put("branchRate", snapshot.isAvailable() && snapshot.getBranch().isApplicable() ? snapshot.getBranch().getRate() : JSONObject.NULL));
            }
            var exclusions = new JSONArray();
            completed.getExcludedTests().forEach(item -> exclusions.put(new JSONObject().put("testId", item.testId()).put("reason", item.reason())));
            details.put("excludedTests", exclusions);
            details.put("inheritedExcludedTests", priorExclusions.stream().flatMap(o -> o.tests().stream()).map(RunnableTestSelectionReport.ExcludedTest::testId).distinct().toList());
            Files.writeString(archive.resolve("selection-summary.json"), details.toString(2));
            if (completed.getStatus() == RunnableTestSelectionReport.Status.PASSED) {
                String retained = completed.getSelectedCode();
                Files.writeString(archive.resolve("RetainedTest.java.txt"), retained);
                result.setGeneratedTestFile(support.copyWithContent(template, retained));
                result.setValidationResult(selected.finalProbe().validation());
                var execution = selected.finalProbe().run().getSnapshot().getExecution();
                var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED);
                runtime.setCodeHash(CodeFingerprint.sha256(retained));
                runtime.setSourceHash(sourceHash);
                runtime.setRuntimeConfigurationOrigin(environment.getRuntimeConfiguration().getOrigin());
                runtime.setInitialExecution(execution);
                runtime.setFinalExecution(execution);
                runtime.setCandidateEvidence(selected.finalProbe().validation().getCandidateEvidence());
                runtime.setDurationMillis(System.currentTimeMillis() - started);
                runtime.setStopReason(ClassJUnitStopReason.INITIAL_PASS);
                runtime.setMessage(completed.getMessage());
                result.setRuntimeValidationReport(runtime);
                if (result instanceof ClassGenerationResult classResult)
                    classResult.setClassJUnitRepairReport(runtime);
                if (!measureCoverage) {
                    coverage.setMessage("保留集合完整 JUnit 回归通过；覆盖率可按需测量。未交付场景及原始失败代码已保留。");
                    return result;
                }
                coverage.setCodeHash(CodeFingerprint.sha256(retained));
                coverage.setGenerated(selected.finalProbe().run().getSnapshot());
                coverage.setGaps(selected.finalProbe().run().getGaps());
                coverage.setHistory(List.of(coverage.getGenerated()));
                boolean available = coverage.getGenerated().isAvailable();
                coverage.setVisitedPhases(available ? List.of(CoveragePhase.PREPARING, CoveragePhase.COMPILING, CoveragePhase.EXECUTING, CoveragePhase.ANALYZING) : List.of(CoveragePhase.PREPARING, CoveragePhase.COMPILING, CoveragePhase.EXECUTING));
                coverage.setPhase(CoveragePhase.COMPLETED);
                coverage.setProgressFraction(1d);
                coverage.setProgressMessage(available ? "保留集合完整回归通过，覆盖率采集完成。" : "保留集合回归通过；覆盖率不可用。");
                coverage.setStatus(!available ? CoverageStatus.ENVIRONMENT_ERROR : CoverageLoopPolicy.reached(coverage.getGenerated(), config) ? CoverageStatus.PASSED : CoverageStatus.BELOW_THRESHOLD);
                coverage.setStopReason(!available ? CoverageStopReason.ENVIRONMENT_ERROR : coverage.getStatus() == CoverageStatus.PASSED ? CoverageStopReason.TARGET_REACHED : CoverageStopReason.NONE);
                coverage.setMessage(completed.getMessage() + " 当前报告为筛选后集合对所选被测方法的覆盖率，未执行自动补测。" + "未通过用例的业务预期仍需人工检查，排除不代表这些预期无效。");
            } else {
                coverage.setStatus(completed.getStatus() == RunnableTestSelectionReport.Status.CANCELLED ? CoverageStatus.CANCELLED : CoverageStatus.NOT_RUN);
                coverage.setMessage(completed.getMessage());
            }
        } catch (com.intellij.openapi.progress.ProcessCanceledException ex) {
            selection.setStatus(RunnableTestSelectionReport.Status.CANCELLED);
            selection.setMessage("筛选已取消，原代码保留。");
            coverage.setStatus(CoverageStatus.CANCELLED);
            coverage.setMessage(selection.getMessage());
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            selection.setStatus(RunnableTestSelectionReport.Status.BLOCKED);
            selection.setMessage("筛选未完成，原代码保留：" + support.safeMessage(ex));
            coverage.setStatus(CoverageStatus.NOT_RUN);
            coverage.setMessage(selection.getMessage());
        } finally {
            coverage.setDurationMillis(System.currentTimeMillis() - started);
        }
        return result;
    }

    RunnableTestSelector.Probe executeSelectionCandidate(ProjectTestEnvironment environment, GeneratedTestFile template, String code, String targetClassName, MethodModel method, String source, CoverageConfig config, boolean measure, BooleanSupplier cancelled) {
        return executeSelectionCandidate(environment, template, code, targetClassName, method, source, config, measure, false, cancelled);
    }

    private RunnableTestSelector.Probe executeSelectionCandidate(ProjectTestEnvironment environment, GeneratedTestFile template,
            String code, String targetClassName, MethodModel method, String source, CoverageConfig config,
            boolean measure, boolean includeClassGaps, BooleanSupplier cancelled) {
        long started = System.currentTimeMillis();
        if (!CodeFingerprint.sha256(environment.getSourceText()).equals(CodeFingerprint.sha256(source))) {
            throw new IllegalStateException("编译环境与验证请求的源码快照不一致，请重新验证。");
        }
        try (var artifact = support.sandboxCompiler.compile(environment, support.copyWithContent(template, code), code, targetClassName, cancelled)) {
            var validation = ValidationResult.status(artifact.isSuccessful() ? ValidationStatus.PASSED : artifact.getDiagnostics().stream().anyMatch(d -> !d.isRepairable()) ? ValidationStatus.ENVIRONMENT_ERROR : ValidationStatus.FAILED);
            validation.setCodeHash(CodeFingerprint.sha256(code));
            validation.setCandidateEvidence(artifact.getCandidateEvidence());
            validation.setDiagnostics(new ArrayList<>(artifact.getDiagnostics()));
            validation.setDurationMillis(System.currentTimeMillis() - started);
            validation.setTestEnvironmentNote(environment.getTestEnvironmentNote());
            CoverageRunResult run;
            if (!artifact.isSuccessful()) run = new CoverageRunResult();
            else if (!measure) run = support.coverageExecutor.executeTestsOnly(artifact, config, cancelled);
            else if (includeClassGaps) run = support.coverageExecutor.execute(artifact, method, source, config, cancelled, true);
            else run = support.coverageExecutor.execute(artifact, method, source, config, cancelled);
            return new RunnableTestSelector.Probe(validation, run);
        }
    }

    /**
     * 合并后执行完整测试类；不自动修改最终文本或已有测试。
     */
    GenerationResult runFinalTestRegression(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runJUnitValidation(project, psiFile, result, code, cancelled, progress, false);
    }

    /**
     * Pure measurement: exact code, real JUnit/JaCoCo, no generation or repair requests.
     */
    GenerationResult measureCoverage(Project project, PsiFile source, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        runFinalTestRegressionWithCoverage(project, source, result, code, "", cancelled, progress);
        result.setCoverageReport(result.getFinalTestFileReport().getMethodCoverage());
        return result;
    }

    /**
     * Executes and measures the exact final file, without repairs, selection or coverage exploration.
     */
    GenerationResult runFinalTestRegressionWithCoverage(Project project, PsiFile psiFile, GenerationResult result, String code, String targetPath, BooleanSupplier cancelled, CoverageProgressListener progress) {
        long started = System.currentTimeMillis();
        var priorRuntime = result.getRuntimeValidationReport();
        var priorValidation = result.getValidationResult();
        var finalFile = new com.casc.unittestagent.model.FinalTestFileReport();
        finalFile.setTargetPath(targetPath);
        result.setFinalTestFileReport(finalFile);
        var coverage = finalFile.getMethodCoverage();
        coverage.setCodeHash(CodeFingerprint.sha256(code));
        coverage.setStatus(CoverageStatus.RUNNING);
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.RUNNING);
        result.setRuntimeValidationReport(runtime);
        if (result instanceof ClassGenerationResult classResult)
            classResult.setClassJUnitRepairReport(runtime);
        var listener = progress == null ? CoverageProgressListener.NONE : progress;
        try {
            if (code == null || code.isBlank() || result.getMethodModel() == null || result.getGeneratedTestFile() == null) {
                throw new IllegalArgumentException("缺少最终完整测试代码或被测方法。");
            }
            result.setGeneratedTestFile(support.copyWithContent(result.getGeneratedTestFile(), code));
            String source = ReadAction.compute(psiFile::getText);
            runtime.setSourceHash(CodeFingerprint.sha256(source));
            runtime.setCodeHash(CodeFingerprint.sha256(code));
            coverage.setSourceHash(runtime.getSourceHash());
            var environment = support.resolveExecutionEnvironment(project, psiFile, cancelled);
            runtime.setRuntimeConfigurationOrigin(environment.getRuntimeConfiguration().getOrigin());
            coverage.setRuntimeConfigurationOrigin(runtime.getRuntimeConfigurationOrigin());
            if (!environment.isUsable()) {
                result.setValidationResult(ValidationResult.status(ValidationStatus.ENVIRONMENT_ERROR));
                runtime.setStatus(ClassJUnitStatus.ENVIRONMENT_ERROR);
                throw new IllegalStateException("最终文件测试执行环境不可用。");
            }
            var config = support.effectiveCoverageConfig();
            coverage.setLineThreshold(config.getLineThreshold());
            coverage.setBranchThreshold(config.getBranchThreshold());
            listener.update("正在执行最终完整文件的独立 JUnit 回归...", 0.1);
            boolean reuse = priorValidation.isPassedFor(runtime.getCodeHash()) && priorRuntime.isPassedFor(runtime.getCodeHash(), runtime.getSourceHash()) && priorRuntime.getCandidateEvidence() != null && priorValidation.getCandidateEvidence() != null && priorRuntime.getCandidateEvidence().identity().equals(priorValidation.getCandidateEvidence().identity()) && com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(project, priorRuntime.getCandidateEvidence());
            var previousRun = new CoverageRunResult();
            previousRun.getSnapshot().setExecution(priorRuntime.getFinalExecution());
            var baseline = reuse ? new RunnableTestSelector.Probe(priorValidation, previousRun) : executeSelectionCandidate(environment, result.getGeneratedTestFile(), code, support.targetClassName(result), result.getMethodModel(), source, config, false, cancelled);
            result.setValidationResult(baseline.validation());
            var initial = baseline.run().getSnapshot().getExecution();
            requireDeclaredTestEvidence(code, initial);
            runtime.setInitialExecution(initial);
            runtime.setFinalExecution(initial);
            if (reuse) {
                runtime.includeRepairHistory(priorRuntime);
                runtime.setSourceBugAnalysis(priorRuntime.getSourceBugAnalysis());
            }
            runtime.setCandidateEvidence(baseline.validation().getCandidateEvidence());
            coverage.setCandidateEvidence(baseline.validation().getCandidateEvidence());
            if (baseline.run().isCancelled() || support.isCancelled(cancelled))
                throw new com.intellij.openapi.progress.ProcessCanceledException();
            if (baseline.validation().getStatus() != ValidationStatus.PASSED || !runtimeExecutionPassed(initial)) {
                MockitoRuntimeDiagnosticEnricher.enrich(initial.getDiagnostics(), code);
                MockWiringAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), code, initial.getDiagnostics());
                SpringFixtureAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), initial.getDiagnostics());
                com.casc.unittestagent.coverage.RuntimeEvidenceArchive.preserveSourceAnalysis(initial);
                MissingFixtureDependencyDetector.inspect(project, source, code, initial.getDiagnostics());
                runtime.setStatus(baseline.run().isEnvironmentError() || baseline.validation().getStatus() == ValidationStatus.ENVIRONMENT_ERROR ? ClassJUnitStatus.ENVIRONMENT_ERROR : ClassJUnitStatus.TEST_FAILED);
                runtime.setStopReason(ClassJUnitStopReason.TEST_DESIGN_ERROR);
                runtime.setMessage("最终合并文件未通过完整回归，已阻止写入：" + baseline.run().getSnapshot().getMessage() + finalFileFailureEvidence(baseline.validation(), initial));
                coverage.setStatus(CoverageStatus.TEST_FAILED);
                coverage.setMessage(runtime.getMessage());
                return result;
            }
            runtime.setStatus(ClassJUnitStatus.PASSED);
            runtime.setStopReason(runtime.getRuntimeRepairRounds() + runtime.getCompileRepairRounds() + runtime.getMechanicalCleanupRounds() > 0 ? ClassJUnitStopReason.REPAIRED : ClassJUnitStopReason.INITIAL_PASS);
            runtime.setMessage("最终完整文件独立 JUnit 回归通过。");
            listener.update("正在对最终完整文件采集覆盖率...", 0.55);
            if (support.isCancelled(cancelled))
                throw new com.intellij.openapi.progress.ProcessCanceledException();
            boolean includeClassGaps = result.getGenerationScope() == com.casc.unittestagent.model.GenerationScope.CLASS;
            var probe = executeSelectionCandidate(environment, result.getGeneratedTestFile(), code, support.targetClassName(result),
                    result.getMethodModel(), source, config, true, includeClassGaps, cancelled);
            if (probe.run().isCancelled() || support.isCancelled(cancelled))
                throw new com.intellij.openapi.progress.ProcessCanceledException();
            result.setValidationResult(probe.validation());
            if (runtime.getCandidateEvidence() == null || probe.validation().getCandidateEvidence() == null || !runtime.getCandidateEvidence().identity().equals(probe.validation().getCandidateEvidence().identity()) || !com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(project, runtime.getCandidateEvidence())) {
                runtime.setStatus(ClassJUnitStatus.STALE);
                coverage.setStatus(CoverageStatus.STALE);
                coverage.setMessage("最终两次验证之间执行环境已变化，请重新验证。");
                return result;
            }
            var run = probe.run();
            var execution = run.getSnapshot().getExecution();
            requireDeclaredTestEvidence(code, execution);
            com.casc.unittestagent.validation.JUnitExecutionEvidence.requireSameInventory(initial, execution);
            if (probe.validation().getStatus() != ValidationStatus.PASSED || execution.getFound() > 0 && !runtimeExecutionPassed(execution) || !run.isEnvironmentError() && !runtimeExecutionPassed(execution)) {
                runtime.setStatus(ClassJUnitStatus.TEST_FAILED);
                runtime.setFinalExecution(execution);
                runtime.setStopReason(ClassJUnitStopReason.TEST_DESIGN_ERROR);
                runtime.setMessage("最终文件在覆盖率运行中未通过，已阻止写入：" + run.getSnapshot().getMessage() + finalFileFailureEvidence(probe.validation(), execution));
                coverage.setStatus(CoverageStatus.TEST_FAILED);
                coverage.setMessage(runtime.getMessage());
                return result;
            }
            if (!run.getSnapshot().isAvailable())
                throw new IllegalStateException(run.getSnapshot().getMessage());
            boolean currentSource = com.casc.unittestagent.util.ProjectReadActions.inSmartMode(project,
                    com.casc.unittestagent.util.OperationContext.capture(cancelled), () -> {
                if (!source.equals(psiFile.getText())) return false;
                if (!run.getClassGaps().isEmpty() && psiFile instanceof com.intellij.psi.PsiJavaFile javaFile) {
                    com.casc.unittestagent.parser.ClassCoverageGapRouter.assign(javaFile, result.getMethodModel(), run.getClassGaps());
                }
                return true;
            });
            if (!currentSource) {
                runtime.setStatus(ClassJUnitStatus.STALE);
                coverage.setStatus(CoverageStatus.STALE);
                coverage.setMessage("最终覆盖率运行期间源码已变更，请重新验证。");
                return result;
            }
            runtime.setFinalExecution(execution);
            coverage.setGenerated(run.getSnapshot());
            coverage.setGaps(run.getGaps());
            coverage.setHistory(List.of(run.getSnapshot()));
            finalFile.setClassCoverage(run.getClassSnapshot());
            finalFile.setClassGaps(run.getClassGaps());
            finalFile.getClassCoverage().setCandidateEvidence(runtime.getCandidateEvidence());
            coverage.setStatus(CoverageLoopPolicy.reached(run.getSnapshot(), config) ? CoverageStatus.PASSED : CoverageStatus.BELOW_THRESHOLD);
            coverage.setMessage("实际执行最终完整测试文件（包含已有测试与保留用例）获得的覆盖率；" + "所选方法与所选业务类分别统计，不代表整个项目覆盖率。");
            listener.update("最终文件完整回归及覆盖率采集完成。", 1d);
        } catch (com.intellij.openapi.progress.ProcessCanceledException ex) {
            runtime.setStatus(ClassJUnitStatus.CANCELLED);
            runtime.setStopReason(ClassJUnitStopReason.CANCELLED);
            runtime.setMessage("最终验证已取消，未写入。");
            coverage.setStatus(CoverageStatus.CANCELLED);
            coverage.setMessage("最终验证已取消，未写入。");
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            // A missing agent/report never turns into 0%; independent JUnit proof is retained.
            coverage.setStatus(CoverageStatus.ENVIRONMENT_ERROR);
            coverage.setMessage("最终文件覆盖率不可用：" + support.safeMessage(ex));
            if (runtime.getStatus() == ClassJUnitStatus.RUNNING) {
                runtime.setStatus(ClassJUnitStatus.ENVIRONMENT_ERROR);
                runtime.setMessage(coverage.getMessage());
            }
        } finally {
            runtime.setDurationMillis(System.currentTimeMillis() - started);
            coverage.setDurationMillis(System.currentTimeMillis() - started);
            coverage.setPhase(CoveragePhase.COMPLETED);
            coverage.setProgressFraction(1d);
            var measured = coverage.getGenerated();
            var type = finalFile.getClassCoverage();
            GenerationSupport.LOG.info("UnitMind final file verification: engineRevision=" + GenerationSupport.COVERAGE_ENGINE_REVISION + ", codeHash=" + coverage.getCodeHash() + ", sourceHash=" + coverage.getSourceHash() + ", runtime=" + runtime.getStatus() + ", coverage=" + coverage.getStatus() + ", tests=" + runtime.getFinalExecution().getSucceeded() + "/" + runtime.getFinalExecution().getFound() + ", scope=" + measured.getMeasurementScope() + ", methods=" + measured.getMeasuredMethods() + ", methodLines=" + measured.getLine().getCovered() + "/" + measured.getLine().getTotal() + ", methodBranches=" + measured.getBranch().getCovered() + "/" + measured.getBranch().getTotal() + ", classLines=" + type.getLine().getCovered() + "/" + type.getLine().getTotal() + ", classBranches=" + type.getBranch().getCovered() + "/" + type.getBranch().getTotal());
        }
        return result;
    }

    static String finalFileFailureEvidence(ValidationResult validation, TestExecutionSummary execution) {
        String runtime = execution.getDiagnostics().stream().limit(3).map(d -> d.getTestId() + ": " + d.getMessage()).collect(Collectors.joining("；"));
        String compile = validation.getDiagnostics().stream().limit(3).map(d -> "L" + d.getLine() + ": " + d.getMessage()).collect(Collectors.joining("；"));
        String evidence = runtime.isBlank() ? compile : runtime;
        return evidence.isBlank() ? "" : "\n" + evidence.substring(0, Math.min(2000, evidence.length()));
    }

    /**
     * Shared by normal validation, repaired candidates and final-file regression.
     */
    static void requireDeclaredTestEvidence(String code, TestExecutionSummary execution) {
        com.casc.unittestagent.validation.JUnitExecutionEvidence.requireDeclaredTests(code, execution);
    }

    static boolean runtimeExecutionPassed(TestExecutionSummary execution) {
        return execution != null && execution.isFullySuccessful();
    }

    GenerationResult runJUnitValidation(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress, boolean allowRepair) {
        return runJUnitValidation(project, psiFile, result, currentCode, cancelled, progress, allowRepair, Integer.MAX_VALUE);
    }

    GenerationResult runJUnitValidation(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress, boolean allowRepair, int remainingRepairBudget) {
        long started = System.currentTimeMillis();
        CoverageProgressListener listener = progress == null ? CoverageProgressListener.NONE : progress;
        ClassJUnitRepairReport report = ClassJUnitRepairReport.status(ClassJUnitStatus.RUNNING);
        RuntimeRepairCoordinator repairBranch = null;
        result.setRuntimeValidationReport(report);
        if (result instanceof ClassGenerationResult) {
            ((ClassGenerationResult) result).setClassJUnitRepairReport(report);
        }
        try {
            if (support.isCancelled(cancelled)) {
                return stopClassJUnit(result, report, ClassJUnitStatus.CANCELLED, ClassJUnitStopReason.CANCELLED, "JUnit 运行验证已取消。");
            }
            if (result.getMethodModel() == null || result.getGeneratedTestFile() == null) {
                return stopClassJUnit(result, report, ClassJUnitStatus.ENVIRONMENT_ERROR, ClassJUnitStopReason.ENVIRONMENT_ERROR, "缺少整类生成结果或最终测试代码。");
            }
            String sourceText = ReadAction.compute(psiFile::getText);
            report.setSourceHash(CodeFingerprint.sha256(sourceText));
            ProjectTestEnvironment environment = support.resolveExecutionEnvironment(project, psiFile, cancelled);
            if (!CodeFingerprint.sha256(sourceText).equals(CodeFingerprint.sha256(environment.getSourceText()))) {
                throw new IllegalStateException("被测源码在环境解析期间已修改，请重新验证。");
            }
            report.setRuntimeConfigurationOrigin(environment.getRuntimeConfiguration().getOrigin());
            if (!environment.isUsable()) {
                String message = environment.getDiagnostics().isEmpty() ? "无法解析测试执行环境。" : environment.getDiagnostics().get(0).getMessage();
                return stopClassJUnit(result, report, ClassJUnitStatus.ENVIRONMENT_ERROR, ClassJUnitStopReason.ENVIRONMENT_ERROR, message);
            }
            CoverageConfig executionConfig = support.effectiveCoverageConfig();
            int maxRuntimeRepairs = Math.max(0, Math.min(executionConfig.getMaxRepairRounds(), remainingRepairBudget));
            GeneratedTestFile template = result.getGeneratedTestFile();
            String acceptedCode = currentCode == null || currentCode.isBlank() ? template.getContent() : currentCode;
            result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
            boolean pluginOwnedCandidate = allowRepair && GenerationRepairPolicy.testCodeFingerprint(acceptedCode).equals(GenerationRepairPolicy.testCodeFingerprint(template.getContent()));
            Slf4jMockVerificationGuard.Result loggerPreflight = Slf4jMockVerificationGuard.inspectAndRepair(sourceText, acceptedCode, List.of(), pluginOwnedCandidate);
            if (loggerPreflight.isChanged()) {
                acceptedCode = loggerPreflight.getCode();
                result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                support.addWarnings(result, List.of(loggerPreflight.repairMessage()));
            }
            MockitoNoInteractionsContradictionGuard.Result interactionPreflight = MockitoNoInteractionsContradictionGuard.inspectAndRepair(acceptedCode, pluginOwnedCandidate);
            if (interactionPreflight.isChanged()) {
                acceptedCode = interactionPreflight.getCode();
                result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                support.addWarnings(result, List.of(interactionPreflight.message()));
            }
            String targetClassName = support.targetClassName(result);
            listener.update("正在执行整类初始 JUnit...", 0.08d);
            ClassRunCandidate initial = executeClassCandidate(environment, template, acceptedCode, targetClassName, executionConfig, cancelled);
            if (allowRepair && initial.validation.getStatus() == ValidationStatus.FAILED && initial.validation.hasRepairableErrors() && support.effectiveLlmConfig().isEnabled()) {
                listener.update("正在修复当前候选的编译失败...", 0.1);
                boolean previousGuard = support.preserveCompileOracle;
                boolean previousOrigin = result.isGeneratedByLlm();
                support.preserveCompileOracle = true;
                result.setGeneratedByLlm(true);
                try {
                    GeneratedTestFile fixed = compilation.validateAndRepair(project, psiFile, result, support.copyWithContent(template, acceptedCode), limitedCompileRepairConfig(support.effectiveLlmConfig(), 2), false, cancelled);
                    report.addCompileRepairRounds(result.getValidationResult().getRepairAttempts());
                    acceptedCode = fixed.getContent();
                    result.setGeneratedTestFile(fixed);
                } finally {
                    support.preserveCompileOracle = previousGuard;
                    result.setGeneratedByLlm(previousOrigin);
                }
                initial = executeClassCandidate(environment, template, acceptedCode, targetClassName, executionConfig, cancelled);
            }
            result.setValidationResult(initial.validation);
            report.setInitialExecution(initial.execution);
            report.setFinalExecution(initial.execution);
            if (initial.cancelled || support.isCancelled(cancelled)) {
                return stopClassJUnit(result, report, ClassJUnitStatus.CANCELLED, ClassJUnitStopReason.CANCELLED, "整类 JUnit 执行已取消。");
            }
            if (initial.environmentError) {
                return stopClassJUnit(result, report, ClassJUnitStatus.ENVIRONMENT_ERROR, ClassJUnitStopReason.ENVIRONMENT_ERROR, initial.message);
            }
            if (initial.validation.getStatus() != ValidationStatus.PASSED) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.COMPILE_REPAIR_EXHAUSTED, initial.message);
            }
            TestExecutionSummary acceptedExecution = initial.execution;
            ValidationResult acceptedValidation = initial.validation;
            MockitoRuntimeDiagnosticEnricher.enrich(acceptedExecution.getDiagnostics(), acceptedCode);
            MockWiringAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), acceptedCode, acceptedExecution.getDiagnostics());
            SpringFixtureAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), acceptedExecution.getDiagnostics());
            com.casc.unittestagent.coverage.RuntimeEvidenceArchive.preserveSourceAnalysis(acceptedExecution);
            MissingFixtureDependencyDetector.inspect(project, sourceText, acceptedCode, acceptedExecution.getDiagnostics());
            Slf4jMockVerificationGuard.Result loggerFailure = Slf4jMockVerificationGuard.inspectAndRepair(sourceText, acceptedCode, acceptedExecution.getDiagnostics(), false);
            report.setInitialExecution(acceptedExecution);
            report.setFinalExecution(acceptedExecution);
            if (!acceptedExecution.getEvidenceFailures().isEmpty()) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.NO_TESTS_FOUND, "JUnit 执行证据不完整，已阻止写入：" + String.join("；", acceptedExecution.getEvidenceFailures()));
            }
            if (runtimeExecutionPassed(acceptedExecution)) {
                return stopClassJUnit(result, report, ClassJUnitStatus.PASSED, ClassJUnitStopReason.INITIAL_PASS, "完整测试类首次 JUnit 执行通过。");
            }
            if (acceptedExecution.isTimedOut()) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.TIMEOUT, "JUnit 运行验证超时，已阻止正常写入。");
            }
            if (acceptedExecution.getFound() == 0 || acceptedExecution.getSucceeded() == 0 && acceptedExecution.getFailed() == 0) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.NO_TESTS_FOUND, "未执行任何成功测试（零测试或全部跳过），已阻止正常写入。");
            }
            if (loggerFailure.hasBlockedMethods() && GenerationRepairPolicy.hasRuntimeCategory(acceptedExecution.getDiagnostics(), "MOCKITO_VERIFY_WRONG_INSTANCE")) {
                result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.TEST_DESIGN_ERROR, loggerFailure.blockedMessage());
            }
            if (acceptedExecution.getSkipped() > 0) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.TEST_DESIGN_ERROR, "存在未执行的跳过测试，完整运行门禁未通过。");
            }
            // Real unused-stub line evidence can be handled for all failing tests together.
            // This bounded mechanical pass does not spend model repair rounds or alter Oracles.
            if (allowRepair && maxRuntimeRepairs > 0) {
                repairBranch = new RuntimeRepairCoordinator(acceptedCode, acceptedValidation, acceptedExecution);
                for (int cleanup = 0; cleanup < 6 && !support.isCancelled(cancelled); cleanup++) {
                    var patch = UnusedStubCleanup.propose(acceptedCode, acceptedExecution.getDiagnostics(), GenerationRepairPolicy.methodNames(GenerationRepairPolicy.failingTestNames(acceptedExecution)));
                    if (!patch.available())
                        break;
                    var keep = new OracleAssessment();
                    keep.setDisposition(RuntimeRepairDisposition.REPAIR_TEST);
                    keep.setDecision(OracleDecision.KEEP);
                    keep.setAuthority(OracleAuthority.NONE);
                    Set<String> allTests = new LinkedHashSet<>(GenerationRepairPolicy.methodNames(GenerationRepairPolicy.failingTestNames(acceptedExecution)));
                    allTests.addAll(GenerationRepairPolicy.methodNames(GenerationRepairPolicy.passedTestNames(acceptedExecution)));
                    try {
                        support.runtimeOracleGate.validateRepair(keep, acceptedCode, patch.code(), allTests);
                    } catch (RuntimeException unsafe) {
                        break;
                    }
                    listener.update("正在批量清理已定位的无用 stub，并执行完整测试类回归...", 0.1d);
                    var candidate = executeClassCandidate(environment, template, patch.code(), targetClassName, executionConfig, cancelled);
                    var attempt = new ClassJUnitRepairAttempt();
                    attempt.setRound(0);
                    attempt.setFocusedTestIds(new ArrayList<>(GenerationRepairPolicy.failingTestNames(acceptedExecution)));
                    attempt.setRepairScope(patch.shared() ? ClassJUnitRepairScope.SHARED_FIXTURE : ClassJUnitRepairScope.METHOD_ONLY);
                    attempt.setDiagnosis("MECHANICAL_UNUSED_STUB_CLEANUP");
                    attempt.setCandidateCode(patch.code());
                    attempt.setCandidateHash(GenerationRepairPolicy.testCodeFingerprint(patch.code()));
                    attempt.setChangedTestIds(patch.tests());
                    attempt.setFixtureChanged(patch.shared());
                    attempt.setCompileResult(candidate.validation);
                    attempt.setExecution(candidate.execution);
                    report.incrementMechanicalCleanupRounds();
                    boolean regressionFree = !candidate.cancelled && !candidate.environmentError && candidate.validation.getStatus() == ValidationStatus.PASSED && candidate.execution.getEvidenceFailures().isEmpty() && !candidate.execution.isTimedOut() && candidate.execution.getFound() == acceptedExecution.getFound() && candidate.execution.getSkipped() == 0 && candidate.execution.getFailed() <= acceptedExecution.getFailed() && RuntimeRepairCoordinator.preservesPassedInvocations(acceptedExecution, candidate.execution) && GenerationRepairPolicy.passedTestNames(candidate.execution).containsAll(GenerationRepairPolicy.passedTestNames(acceptedExecution)) && GenerationRepairPolicy.failingTestNames(acceptedExecution).containsAll(GenerationRepairPolicy.failingTestNames(candidate.execution));
                    if (!regressionFree) {
                        attempt.setRejectionReason("无用 stub 清理未通过完整编译、测试集合或已通过用例回归检查，已保留原候选。");
                        report.getAttempts().add(attempt);
                        break;
                    }
                    MockWiringAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), patch.code(), candidate.execution.getDiagnostics());
                    SpringFixtureAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), candidate.execution.getDiagnostics());
                    MissingFixtureDependencyDetector.inspect(project, sourceText, patch.code(), candidate.execution.getDiagnostics());
                    com.casc.unittestagent.coverage.RuntimeEvidenceArchive.preserveSourceAnalysis(candidate.execution);
                    attempt.setAccepted(true);
                    report.getAttempts().add(attempt);
                    support.addWarnings(result, patch.evidence());
                    acceptedCode = patch.code();
                    acceptedExecution = candidate.execution;
                    acceptedValidation = candidate.validation;
                    repairBranch.acceptMechanicalCleanup(acceptedCode, acceptedValidation, acceptedExecution);
                    report.setFinalExecution(acceptedExecution);
                    result.setValidationResult(acceptedValidation);
                    result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                    if (runtimeExecutionPassed(acceptedExecution))
                        return stopClassJUnit(result, report, ClassJUnitStatus.PASSED, ClassJUnitStopReason.REPAIRED, "已根据真实报错批量清理无用 stub，完整测试类回归通过；未消耗模型修复轮次。");
                }
            }
            LlmConfig llmConfig = support.effectiveLlmConfig();
            if (!allowRepair || !llmConfig.isEnabled() || maxRuntimeRepairs == 0) {
                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.REPAIR_BUDGET_EXHAUSTED, !allowRepair ? "最终合并测试类回归未通过，已保留原测试且阻止正常写入。" : llmConfig.isEnabled() ? "JUnit 修复预算为 0。" : "大模型未启用，已保留首次执行结果。");
            }
            LlmClient client = support.llmClientFactory.create(llmConfig, cancelled);
            if (repairBranch == null)
                repairBranch = new RuntimeRepairCoordinator(acceptedCode, acceptedValidation, acceptedExecution);
            Set<String> seenCode = new LinkedHashSet<>();
            seenCode.add(GenerationRepairPolicy.testCodeFingerprint(acceptedCode));
            String previousAttempt = "";
            boolean acceptedAnyRepair = false;
            support.ensureSymbolSnapshot(project, psiFile, result);
            List<String> arrangeProductionSources = GenerationRepairPolicy.sourceBackedArrangeSources(project, result.getSymbolSnapshot(), sourceText);
            for (int round = 1; round <= maxRuntimeRepairs; round++) {
                if (support.isCancelled(cancelled)) {
                    return stopClassJUnit(result, report, ClassJUnitStatus.CANCELLED, ClassJUnitStopReason.CANCELLED, "整类 JUnit 修复已取消。");
                }
                Set<String> passedIds = GenerationRepairPolicy.passedTestNames(acceptedExecution);
                Set<String> failingIds = GenerationRepairPolicy.failingTestNames(acceptedExecution);
                List<RuntimeDiagnostic> focusedDiagnostics = GenerationRepairPolicy.focusRuntimeDiagnostics(acceptedExecution.getDiagnostics());
                Set<String> focusedFailingIds = GenerationRepairPolicy.failingTestNames(focusedDiagnostics);
                if (focusedFailingIds.isEmpty() && !failingIds.isEmpty()) {
                    focusedFailingIds = Set.of(failingIds.iterator().next());
                }
                // 非聚焦失败测试的 Oracle 不在本轮授权范围内：指纹门禁必须保护它们，
                // 否则 SHARED_FIXTURE 候选可静默掏空其断言（stabilizer 只恢复 passed 集合）。
                Set<String> protectedFailingIds = new LinkedHashSet<>(failingIds);
                protectedFailingIds.removeAll(focusedFailingIds);
                var arrangeProof = SourceBackedArrangeRepair.analyze(result.getMethodModel(), result.getSymbolSnapshot(), arrangeProductionSources, acceptedCode, focusedDiagnostics, GenerationRepairPolicy.methodNames(focusedFailingIds));
                var preparationProof = FixturePreparationAnalyzer.analyze(result.getMethodModel(), arrangeProductionSources, acceptedCode, focusedDiagnostics);
                var sharedStubProof = SharedStubAnalyzer.analyze(acceptedCode, focusedDiagnostics);
                boolean provenSharedPreparation = preparationProof.proven() || sharedStubProof.proven();
                boolean staticInitializationRepair = hasStaticInitializationEvidence(focusedDiagnostics);
                ClassJUnitRepairScope suggestedScope = staticInitializationRepair || SpringFixtureAnalyzer.allowsPropertyRepair(focusedDiagnostics) || MockWiringAnalyzer.allowsWiringRepair(focusedDiagnostics, acceptedCode) || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focusedDiagnostics) || focusedDiagnostics.stream().anyMatch(item -> "FIXTURE_DEPENDENCY_MISSING".equals(item.getCategory())) ? ClassJUnitRepairScope.SHARED_FIXTURE : ClassJUnitRepairScope.METHOD_ONLY;
                if (provenSharedPreparation || arrangeProof.proven() && !arrangeProof.sharedHelperNames().isEmpty())
                    suggestedScope = ClassJUnitRepairScope.SHARED_FIXTURE;
                listener.update("正在修复整类 JUnit 失败（" + round + " / " + maxRuntimeRepairs + "，当前测试 " + focusedFailingIds + "）...", 0.12d + 0.78d * round / Math.max(1, maxRuntimeRepairs));
                LlmGenerationRequest request = classRepairRequest(project, psiFile, result, sourceText, acceptedCode, focusedDiagnostics, passedIds, failingIds, focusedFailingIds, round, suggestedScope, previousAttempt);
                GenerationRepairPolicy.configureSourceBackedArrange(request, arrangeProof);
                var preparationEvidence = new ArrayList<>(preparationProof.evidence());
                preparationEvidence.addAll(sharedStubProof.evidence());
                request.setSharedFixtureRepairEvidence(preparationEvidence);
                LlmGenerationResponse response = null;
                // 与覆盖率闭环对齐：瞬时网络失败（429/超时等）做有界重试，重试不消耗修复轮次。
                for (int transportAttempt = 0; ; transportAttempt++) {
                    report.incrementModelRequests();
                    try {
                        response = client.repairClassTest(request);
                        break;
                    } catch (ProcessCanceledException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        if (ex instanceof ProcessCanceledException cancellation)
                            throw cancellation;
                        if (transportAttempt < GenerationSupport.MAX_COVERAGE_TRANSPORT_RETRIES && GenerationRepairPolicy.isRetryableCoverageFailure(ex)) {
                            GenerationSupport.LOG.warn("UnitMind class repair: transient model failure, runtimeRound=" + round + ", transportRetry=" + (transportAttempt + 1) + ", errorType=" + ex.getClass().getSimpleName());
                            try {
                                Thread.sleep(250L * (transportAttempt + 1));
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.MODEL_ERROR, "整类 JUnit 修复模型调用被中断：" + support.safeMessage(interrupted));
                            }
                            continue;
                        }
                        return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.MODEL_ERROR, "整类 JUnit 修复模型调用失败：" + support.safeMessage(ex));
                    }
                }
                report.incrementRuntimeRepairRounds();
                OracleAssessment oracleAssessment;
                try {
                    oracleAssessment = support.runtimeOracleGate.assessment(response, focusedDiagnostics);
                } catch (IllegalArgumentException ex) {
                    return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.MODEL_ERROR, "整类运行修复缺少合法 Oracle 仲裁结果：" + support.safeMessage(ex));
                }
                GenerationRepairPolicy.reconcileLifecycleAssessment(oracleAssessment, focusedDiagnostics);
                GenerationRepairPolicy.reconcileWiringAssessment(oracleAssessment, focusedDiagnostics);
                GenerationRepairPolicy.reconcileSpringAssessment(oracleAssessment, focusedDiagnostics);
                boolean sourceBackedRepair = GenerationRepairPolicy.applySourceBackedArrange(oracleAssessment, arrangeProof);
                if (provenSharedPreparation && oracleAssessment.getDecision() == OracleDecision.KEEP) {
                    oracleAssessment.setAuthority(OracleAuthority.NONE);
                    oracleAssessment.setAuthorityRef("NONE");
                    oracleAssessment.setRootCauseCategory(preparationProof.proven() ? "FIXTURE_PUBLIC_INITIALIZATION_MISSING" : "MOCKITO_UNNECESSARY_STUBBING");
                    preparationEvidence.forEach(e -> oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), e)));
                }
                report.setOracleAssessment(oracleAssessment);
                if (oracleAssessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG && !oracleAssessment.getAuthority().permitsAutomaticOracleCorrection()) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), "疑似 SUT Bug 缺少独立契约证据。"));
                }
                if (!GenerationRepairPolicy.oracleAuthorityReferenceSupported(request, oracleAssessment)) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    String scopeNote = GenerationRepairPolicy.evidenceScopeRejectionNote(request, oracleAssessment);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), scopeNote.isBlank() ? "oracleAuthorityRef 未引用本轮上下文中真实存在的同类型证据：" + oracleAssessment.getAuthorityRef() : scopeNote));
                }
                if (!sourceBackedRepair && !provenSharedPreparation)
                    GenerationRepairPolicy.normalizeUnsupportedFixtureClassification(oracleAssessment, focusedDiagnostics);
                if (oracleAssessment.getDisposition() == RuntimeRepairDisposition.REPAIR_TEST && oracleAssessment.getDecision() == OracleDecision.KEEP && GenerationRepairPolicy.hasOracleSensitiveFailure(focusedDiagnostics) && !sourceBackedRepair && !provenSharedPreparation && !GenerationRepairPolicy.isProvenFixtureRepair(oracleAssessment, focusedDiagnostics)) {
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    oracleAssessment.setEvidence(GenerationRepairPolicy.appendEvidence(oracleAssessment.getEvidence(), "当前交互或断言失败尚无充分装配证据，不能判定是测试装配错误或生产行为不符；已阻止通过改 Arrange 绕过失败。"));
                }
                boolean initializationRepair = staticInitializationRepair || SpringFixtureAnalyzer.allowsPropertyRepair(focusedDiagnostics) || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focusedDiagnostics) || MockWiringAnalyzer.allowsWiringRepair(focusedDiagnostics, acceptedCode) || provenSharedPreparation;
                ClassJUnitRepairScope scope = initializationRepair ? ClassJUnitRepairScope.SHARED_FIXTURE : classRepairScope(response.getRepairScope(), suggestedScope);
                if (sourceBackedRepair)
                    scope = arrangeProof.sharedHelperNames().isEmpty() ? ClassJUnitRepairScope.METHOD_ONLY : ClassJUnitRepairScope.SHARED_FIXTURE;
                if (scope == ClassJUnitRepairScope.SHARED_FIXTURE && !initializationRepair && !sourceBackedRepair && !GenerationRepairPolicy.isProvenFixtureRepair(oracleAssessment, focusedDiagnostics)) {
                    scope = ClassJUnitRepairScope.METHOD_ONLY;
                }
                if (scope == ClassJUnitRepairScope.SHARED_FIXTURE)
                    report.incrementFixtureRepairRounds();
                ClassJUnitRepairAttempt attempt = new ClassJUnitRepairAttempt();
                attempt.setRound(round);
                attempt.setRepairScope(scope);
                attempt.setFocusedTestIds(new ArrayList<>(focusedFailingIds));
                attempt.setDiagnosis(response.getDiagnosisRootCauseCategory());
                if (oracleAssessment.getDisposition() != RuntimeRepairDisposition.REPAIR_TEST) {
                    attempt.setRejectionReason(GenerationRepairPolicy.oracleStopMessage(oracleAssessment, new ArrayList<>(GenerationRepairPolicy.methodNames(focusedFailingIds))));
                    report.getAttempts().add(attempt);
                    if ((arrangeProof.proven() || provenSharedPreparation) && oracleAssessment.getDisposition() == RuntimeRepairDisposition.INCONCLUSIVE && oracleAssessment.getDecision() == OracleDecision.KEEP && round < maxRuntimeRepairs) {
                        previousAttempt = "确定性源码证明仍支持仅修复输入，不授权改 Oracle。上一响应未给出可执行修复；" + String.join("；", arrangeProof.evidence()) + String.join("；", preparationEvidence);
                        continue;
                    }
                    result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                    report.setFinalExecution(acceptedExecution);
                    if (GenerationRepairPolicy.shouldAnalyzePossibleSourceFailure(oracleAssessment)) {
                        listener.update("正在分析疑似生产代码缺陷的可能位置...", 0.94d);
                        report.incrementModelRequests();
                        report.setSourceBugAnalysis(support.analyzeSuspectedSutBug(client, request, oracleAssessment));
                    }
                    return stopClassJUnit(result, report, GenerationRepairPolicy.classStatusForOracle(oracleAssessment), GenerationRepairPolicy.classStopReasonForOracle(oracleAssessment), GenerationRepairPolicy.oracleStopMessage(oracleAssessment, new ArrayList<>(GenerationRepairPolicy.methodNames(focusedFailingIds))));
                }
                boolean strictOracleGate = support.effectiveCoverageConfig().isStrictOracleGate();
                if (RuntimeOracleGate.automaticOracleCorrectionBlocked(oracleAssessment, strictOracleGate)) {
                    boolean strictOnly = strictOracleGate && oracleAssessment.getAuthority().permitsAutomaticOracleCorrection();
                    oracleAssessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
                    attempt.setRejectionReason(strictOnly ? RuntimeOracleGate.strictOracleGateMessage(oracleAssessment) : GenerationRepairPolicy.unsafeAuthorityMessage(oracleAssessment));
                    report.getAttempts().add(attempt);
                    result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                    report.setFinalExecution(acceptedExecution);
                    // 严格门禁停止也按分类路由：结构/环境类失败的终态不得占用 Oracle 待确认语义。
                    return stopClassJUnit(result, report, GenerationRepairPolicy.classStatusForOracle(oracleAssessment), GenerationRepairPolicy.classStopReasonForOracle(oracleAssessment), attempt.getRejectionReason());
                }
                try {
                    attempt.setCandidateHash(GenerationRepairPolicy.testCodeFingerprint(response.getTestCode()));
                    GeneratedTestCodePostProcessor.ProcessedCode processed = support.generatedCodePostProcessor.processRepair(response.getTestCode(), result.getMethodModel(), acceptedCode);
                    support.addWarnings(result, response.getWarnings());
                    support.addWarnings(result, processed.getWarnings());
                    ClassRuntimeRepairStabilizer.Result stabilized = support.classRuntimeRepairStabilizer.stabilize(acceptedCode, processed.getCode(), scope, passedIds, focusedFailingIds);
                    if (staticInitializationRepair || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focusedDiagnostics) || SpringFixtureAnalyzer.allowsPropertyRepair(focusedDiagnostics))
                        support.classRuntimeRepairStabilizer.validateInitializationRepair(acceptedCode, stabilized.getCode());
                    MockWiringAnalyzer.validateWiringRepair(acceptedCode, stabilized.getCode(), focusedDiagnostics);
                    SpringFixtureAnalyzer.validatePropertyRepair(acceptedCode, stabilized.getCode(), focusedDiagnostics);
                    FixturePreparationAnalyzer.validate(preparationProof, acceptedCode, stabilized.getCode());
                    SharedStubAnalyzer.validate(sharedStubProof, acceptedCode, stabilized.getCode(), result.getSymbolSnapshot());
                    String candidateCode = stabilized.getCode();
                    if (sourceBackedRepair)
                        SourceBackedArrangeRepair.validate(arrangeProof, acceptedCode, candidateCode, GenerationRepairPolicy.methodNames(focusedFailingIds));
                    attempt.setCandidateHash(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                    if (!sourceBackedRepair && !GenerationRepairPolicy.isProvenNoInteractionsContradictionRepair(acceptedCode, candidateCode, focusedDiagnostics)) {
                        support.runtimeOracleGate.validateRepair(oracleAssessment, acceptedCode, candidateCode, GenerationRepairPolicy.methodNames(focusedFailingIds), GenerationRepairPolicy.methodNames(protectedFailingIds));
                    }
                    attempt.setChangedTestIds(stabilized.getChangedTestIds());
                    attempt.setFixtureChanged(stabilized.isFixtureChanged());
                    String hash = GenerationRepairPolicy.testCodeFingerprint(candidateCode);
                    attempt.setCandidateHash(hash);
                    if (!seenCode.add(hash)) {
                        attempt.setRejectionReason("模型返回了已执行过的历史候选。");
                        report.getAttempts().add(attempt);
                        return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.REPEATED_CODE, attempt.getRejectionReason());
                    }
                    // 运行修复可能引入编译问题；使用现有完整类编译修复，但限制为最多三轮，
                    // 并在修复后再次执行类级 AST 范围门禁。
                    LlmConfig compileConfig = limitedCompileRepairConfig(llmConfig, 3);
                    GeneratedTestFile candidateFile = support.copyWithContent(template, candidateCode);
                    GeneratedTestFile compileRepaired = compilation.validateAndRepair(project, psiFile, result, candidateFile, compileConfig, result.getMethodModel() != null, cancelled);
                    ValidationResult compileValidation = result.getValidationResult();
                    report.addCompileRepairRounds(compileValidation == null ? 0 : compileValidation.getRepairAttempts());
                    if (compileRepaired != null && !GenerationRepairPolicy.testCodeFingerprint(candidateCode).equals(GenerationRepairPolicy.testCodeFingerprint(compileRepaired.getContent()))) {
                        stabilized = support.classRuntimeRepairStabilizer.stabilize(acceptedCode, compileRepaired.getContent(), scope, passedIds, focusedFailingIds);
                        if (staticInitializationRepair || FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(focusedDiagnostics) || SpringFixtureAnalyzer.allowsPropertyRepair(focusedDiagnostics))
                            support.classRuntimeRepairStabilizer.validateInitializationRepair(acceptedCode, stabilized.getCode());
                        MockWiringAnalyzer.validateWiringRepair(acceptedCode, stabilized.getCode(), focusedDiagnostics);
                        SpringFixtureAnalyzer.validatePropertyRepair(acceptedCode, stabilized.getCode(), focusedDiagnostics);
                        FixturePreparationAnalyzer.validate(preparationProof, acceptedCode, stabilized.getCode());
                        SharedStubAnalyzer.validate(sharedStubProof, acceptedCode, stabilized.getCode(), result.getSymbolSnapshot());
                        candidateCode = stabilized.getCode();
                        if (sourceBackedRepair)
                            SourceBackedArrangeRepair.validate(arrangeProof, acceptedCode, candidateCode, GenerationRepairPolicy.methodNames(focusedFailingIds));
                        if (!sourceBackedRepair && !GenerationRepairPolicy.isProvenNoInteractionsContradictionRepair(acceptedCode, candidateCode, focusedDiagnostics)) {
                            support.runtimeOracleGate.validateRepair(oracleAssessment, acceptedCode, candidateCode, GenerationRepairPolicy.methodNames(focusedFailingIds), GenerationRepairPolicy.methodNames(protectedFailingIds));
                        }
                        attempt.setChangedTestIds(stabilized.getChangedTestIds());
                        attempt.setFixtureChanged(stabilized.isFixtureChanged());
                        attempt.setCandidateHash(GenerationRepairPolicy.testCodeFingerprint(candidateCode));
                    }
                    ClassRunCandidate candidate = executeClassCandidate(environment, template, candidateCode, targetClassName, executionConfig, cancelled);
                    attempt.setCandidateCode(candidateCode);
                    attempt.setCompileResult(candidate.validation);
                    attempt.setExecution(candidate.execution);
                    if (candidate.cancelled || support.isCancelled(cancelled)) {
                        report.getAttempts().add(attempt);
                        return stopClassJUnit(result, report, ClassJUnitStatus.CANCELLED, ClassJUnitStopReason.CANCELLED, "整类 JUnit 修复已取消。");
                    }
                    if (candidate.environmentError) {
                        report.getAttempts().add(attempt);
                        return stopClassJUnit(result, report, ClassJUnitStatus.ENVIRONMENT_ERROR, ClassJUnitStopReason.ENVIRONMENT_ERROR, candidate.message);
                    }
                    if (candidate.validation.getStatus() != ValidationStatus.PASSED) {
                        attempt.setRejectionReason("修复候选在编译预算内仍未通过：" + candidate.message);
                        report.getAttempts().add(attempt);
                        previousAttempt = attempt.getRejectionReason();
                        result.setValidationResult(acceptedValidation);
                        continue;
                    }
                    if (!candidate.execution.getEvidenceFailures().isEmpty()) {
                        attempt.setRejectionReason("修复候选缺少完整运行证据：" + String.join("；", candidate.execution.getEvidenceFailures()));
                        report.getAttempts().add(attempt);
                        result.setValidationResult(acceptedValidation);
                        return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, ClassJUnitStopReason.TEST_DESIGN_ERROR, attempt.getRejectionReason());
                    }
                    MockitoRuntimeDiagnosticEnricher.enrich(candidate.execution.getDiagnostics(), candidateCode);
                    MockWiringAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), candidateCode, candidate.execution.getDiagnostics());
                    SpringFixtureAnalyzer.enrich(MockWiringAnalyzer.sources(psiFile), candidate.execution.getDiagnostics());
                    com.casc.unittestagent.coverage.RuntimeEvidenceArchive.preserveSourceAnalysis(candidate.execution);
                    MissingFixtureDependencyDetector.inspect(project, sourceText, candidateCode, candidate.execution.getDiagnostics());
                    Set<String> newPassed = GenerationRepairPolicy.passedTestNames(candidate.execution);
                    Set<String> newFailed = GenerationRepairPolicy.failingTestNames(candidate.execution);
                    if (!newPassed.containsAll(passedIds) || !failingIds.containsAll(newFailed)) {
                        attempt.setRejectionReason("修复候选使已通过/已跳过测试发生回归或引入新失败。");
                        report.incrementRegressionRejections();
                        report.getAttempts().add(attempt);
                        previousAttempt = attempt.getRejectionReason();
                        result.setValidationResult(acceptedValidation);
                        continue;
                    }
                    // skipped 不变量：失败测试被改成 assumption 跳过会让 failed 数下降甚至
                    // isSuccessful 为真，但那不是修复——skipped 名单不得扩大。
                    if (!GenerationRepairPolicy.skippedTestNames(acceptedExecution).containsAll(GenerationRepairPolicy.skippedTestNames(candidate.execution))) {
                        attempt.setRejectionReason("修复候选把测试改为跳过（skipped/assumption）以伪造通过。");
                        report.incrementRegressionRejections();
                        report.getAttempts().add(attempt);
                        previousAttempt = attempt.getRejectionReason();
                        result.setValidationResult(acceptedValidation);
                        continue;
                    }
                    if (!candidate.execution.isFullySuccessful() && candidate.execution.getFailed() >= acceptedExecution.getFailed()) {
                        if (oracleAssessment.getDecision() == OracleDecision.KEEP && round < maxRuntimeRepairs && repairBranch.advanceDiagnostic(acceptedCode, candidateCode, focusedDiagnostics, acceptedExecution, candidate.execution)) {
                            attempt.setDiagnosticOnly(true);
                            attempt.setRejectionReason("机械初始化问题已消除，失败数不变；仅用于下一轮诊断，未替换可用候选。");
                            report.getAttempts().add(attempt);
                            acceptedCode = candidateCode;
                            acceptedExecution = candidate.execution;
                            acceptedValidation = candidate.validation;
                            previousAttempt = attempt.getRejectionReason();
                            continue;
                        }
                        attempt.setRejectionReason("修复候选未严格减少失败测试集合。");
                        report.getAttempts().add(attempt);
                        previousAttempt = attempt.getRejectionReason();
                        result.setValidationResult(acceptedValidation);
                        continue;
                    }
                    attempt.setAccepted(true);
                    acceptedAnyRepair = true;
                    report.getAttempts().add(attempt);
                    acceptedCode = candidateCode;
                    acceptedExecution = candidate.execution;
                    acceptedValidation = candidate.validation;
                    repairBranch.accept(candidateCode, candidate.validation, candidate.execution);
                    report.setFinalExecution(acceptedExecution);
                    result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
                    result.setValidationResult(candidate.validation);
                    previousAttempt = "";
                    if (runtimeExecutionPassed(acceptedExecution)) {
                        return stopClassJUnit(result, report, ClassJUnitStatus.PASSED, ClassJUnitStopReason.REPAIRED, "完整测试类已在 " + round + " 轮 JUnit 修复后通过。");
                    }
                } catch (ProcessCanceledException ex) {
                    throw ex;
                } catch (RepairCandidateRejectedException ex) {
                    var rejection = GenerationRepairPolicy.candidateRejection(ex.getStage().name(), attempt.getCandidateHash(), ex.getMessage(), focusedDiagnostics);
                    report.recordCandidateRejection(rejection);
                    report.incrementRegressionRejections();
                    attempt.setRejectionReason(GenerationRepairPolicy.candidateRejectionFeedback(rejection));
                    report.getAttempts().add(attempt);
                    previousAttempt = attempt.getRejectionReason();
                    result.setValidationResult(acceptedValidation);
                } catch (Exception ex) {
                    if (ex instanceof ProcessCanceledException cancellation)
                        throw cancellation;
                    attempt.setRejectionReason("整类修复候选被范围或编译门禁拒绝：" + support.safeMessage(ex));
                    report.getAttempts().add(attempt);
                    previousAttempt = attempt.getRejectionReason();
                    result.setValidationResult(acceptedValidation);
                }
            }
            result.setGeneratedTestFile(support.copyWithContent(template, acceptedCode));
            report.setFinalExecution(acceptedExecution);
            result.setValidationResult(acceptedValidation);
            if (!report.getCandidateRejections().isEmpty())
                report.setOracleAssessment(GenerationRepairPolicy.rejectedCandidateAssessment(acceptedExecution.getDiagnostics(), previousAttempt));
            return stopClassJUnit(result, report, ClassJUnitStatus.TEST_FAILED, acceptedAnyRepair ? ClassJUnitStopReason.REPAIR_BUDGET_EXHAUSTED : ClassJUnitStopReason.NO_PROGRESS, acceptedAnyRepair ? "整类 JUnit 修复预算已用完，已保留最佳可编译候选。" : "整类 JUnit 修复未取得单调进展，已保留初始可编译候选。");
        } catch (ProcessCanceledException ex) {
            stopClassJUnit(result, report, ClassJUnitStatus.CANCELLED, ClassJUnitStopReason.CANCELLED, "JUnit 运行验证已取消。");
            throw ex;
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            return stopClassJUnit(result, report, ClassJUnitStatus.ENVIRONMENT_ERROR, ClassJUnitStopReason.ENVIRONMENT_ERROR, support.safeMessage(ex));
        } finally {
            if (repairBranch != null) {
                repairBranch.restore(result, report);
                report.setCandidateEvidence(result.getValidationResult().getCandidateEvidence());
            }
            report.setCodeHash(CodeFingerprint.sha256(result.getGeneratedTestFile() == null ? "" : result.getGeneratedTestFile().getContent()));
            report.setDurationMillis(System.currentTimeMillis() - started);
        }
    }

    LlmGenerationRequest classRepairRequest(Project project, PsiFile psiFile, GenerationResult result, String sourceText, String currentCode, List<RuntimeDiagnostic> focusedDiagnostics, Set<String> passedIds, Set<String> allFailingIds, Set<String> focusedFailingIds, int round, ClassJUnitRepairScope suggestedScope, String previousAttempt) {
        MethodModel contextMethod = result.getMethodModel();
        LlmGenerationRequest request = ReadAction.compute(() -> support.buildLlmRequest(project, contextMethod, support.executableScenarios(result.getScenarios()), contextMethod.getMethodBodyText(), result.getSymbolSnapshot()));
        support.applyGenerationScope(request, result, contextMethod);
        request.setClassSourceCode(sourceText);
        request.setExistingTestCodeSummary(currentCode);
        request.setRuntimeDiagnostics(focusedDiagnostics == null ? List.of() : new ArrayList<>(focusedDiagnostics));
        request.setFocusTestIds(new ArrayList<>(focusedFailingIds));
        request.setFailingTestIds(new ArrayList<>(allFailingIds));
        request.setPassedTestIds(new ArrayList<>(passedIds));
        request.setRepairAttempt(round);
        request.setPreviousAttemptSummary(previousAttempt);
        request.setMockUsagePolicy(support.mockPolicyForExistingCode(currentCode));
        request.setUserInstruction("本轮已按失败测试隔离：只处理 focusTestIds=" + focusedFailingIds + "，不得修改 allFailingTestIds 中的其他测试。建议修复范围=" + suggestedScope.name() + "。只有确定证明的共享 fixture 缺失才可使用 SHARED_FIXTURE。");
        support.configureMockitoSupport(request, project, psiFile);
        return request;
    }

    boolean hasStaticInitializationEvidence(List<RuntimeDiagnostic> diagnostics) {
        return diagnostics != null && !diagnostics.isEmpty() && diagnostics.stream().allMatch(d -> "RUNTIME_STATIC_INIT_FAILURE".equals(d.getCategory())) && diagnostics.stream().anyMatch(d -> d.getFailureDetails().contains("<clinit>"));
    }

    ClassJUnitRepairScope suggestedClassRepairScope(TestExecutionSummary execution, int round, String previousAttempt) {
        if (round > 1 && previousAttempt != null && !previousAttempt.isBlank()) {
            return ClassJUnitRepairScope.SHARED_FIXTURE;
        }
        if (execution == null || execution.getDiagnostics().size() < 2) {
            return ClassJUnitRepairScope.METHOD_ONLY;
        }
        long fixtureSignals = execution.getDiagnostics().stream().filter(item -> {
            String evidence = (item.getExceptionType() + " " + item.getMessage() + " " + item.getFailureDetails()).toLowerCase(Locale.ROOT);
            return evidence.contains("nullpointerexception") || evidence.contains("injectmocks") || evidence.contains("beforeeach") || evidence.contains("zero interactions with this mock") || evidence.contains("failed to release mocks");
        }).count();
        return fixtureSignals >= 2 ? ClassJUnitRepairScope.SHARED_FIXTURE : ClassJUnitRepairScope.METHOD_ONLY;
    }

    ClassJUnitRepairScope classRepairScope(String value, ClassJUnitRepairScope fallback) {
        try {
            return ClassJUnitRepairScope.valueOf(value == null ? "" : value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback == null ? ClassJUnitRepairScope.METHOD_ONLY : fallback;
        }
    }

    LlmConfig limitedCompileRepairConfig(LlmConfig source, int maxRounds) {
        LlmConfig config = source == null ? new LlmConfig() : source.copy();
        if (source == null)
            return config;
        config.setMaxCompileRepairRounds(Math.min(Math.max(0, maxRounds), source.getMaxCompileRepairRounds()));
        return config;
    }

    ClassRunCandidate executeClassCandidate(ProjectTestEnvironment environment, GeneratedTestFile template, String code, String targetClassName, CoverageConfig config, BooleanSupplier cancelled) {
        long started = System.currentTimeMillis();
        try (CompiledTestArtifact artifact = support.sandboxCompiler.compile(environment, support.copyWithContent(template, code), code, targetClassName, cancelled)) {
            ValidationResult validation = ValidationResult.status(artifact.isSuccessful() ? ValidationStatus.PASSED : artifact.getDiagnostics().stream().anyMatch(item -> !item.isRepairable()) ? ValidationStatus.ENVIRONMENT_ERROR : ValidationStatus.FAILED);
            validation.setCodeHash(CodeFingerprint.sha256(code));
            validation.setCandidateEvidence(artifact.getCandidateEvidence());
            validation.setTestEnvironmentNote(environment.getTestEnvironmentNote());
            validation.setDiagnostics(new ArrayList<>(artifact.getDiagnostics()));
            validation.setDurationMillis(System.currentTimeMillis() - started);
            if (!artifact.isSuccessful()) {
                String message = artifact.getDiagnostics().isEmpty() ? "整类测试编译失败。" : artifact.getDiagnostics().get(0).getCode() + " - " + artifact.getDiagnostics().get(0).getMessage();
                return new ClassRunCandidate(validation, new TestExecutionSummary(), false, validation.getStatus() == ValidationStatus.ENVIRONMENT_ERROR, message);
            }
            CoverageRunResult run = support.coverageExecutor.executeTestsOnly(artifact, config, cancelled);
            TestExecutionSummary execution = run.getSnapshot() == null ? new TestExecutionSummary() : run.getSnapshot().getExecution();
            requireDeclaredTestEvidence(code, execution);
            MockitoRuntimeDiagnosticEnricher.enrich(execution.getDiagnostics(), code);
            String message = run.getSnapshot() == null ? "整类 JUnit 未返回结果。" : run.getSnapshot().getMessage();
            return new ClassRunCandidate(validation, execution, run.isCancelled(), run.isEnvironmentError(), message);
        }
    }

    GenerationResult stopClassJUnit(GenerationResult result, ClassJUnitRepairReport report, ClassJUnitStatus status, ClassJUnitStopReason reason, String message) {
        if (result.getValidationResult() != null)
            report.setCandidateEvidence(result.getValidationResult().getCandidateEvidence());
        report.setStatus(status);
        report.setStopReason(reason);
        report.setMessage(message);
        result.setRuntimeValidationReport(report);
        return result;
    }

    /**
     * Interactive evidence recovery reruns JUnit only; coverage remains an explicit operation.
     */
    GenerationResult resumeRuntimeWithEvidence(Project project, PsiFile psiFile, GenerationResult result, String code, String evidence, BooleanSupplier cancelled, CoverageProgressListener progress) {
        if (result == null || result.getMethodModel() == null || result.getGeneratedTestFile() == null)
            throw new IllegalArgumentException("缺少候选测试，无法续修。");
        var runtime = result.getRuntimeValidationReport();
        var stopped = result.getCoverageReport();
        boolean runtimeStop = runtime.getStatus() == ClassJUnitStatus.NEEDS_REVIEW && runtime.getStopReason() == ClassJUnitStopReason.ORACLE_INCONCLUSIVE;
        if (!runtimeStop && stopped.getStopReason() != CoverageStopReason.ORACLE_INCONCLUSIVE)
            throw new IllegalArgumentException("当前结果不是期望依据待确认状态。");
        if (evidence == null || evidence.isBlank())
            throw new IllegalArgumentException("请填写具体输入、期望及来源。");
        if (!GenerationRepairPolicy.evidenceResumeAllowed(result.getEvidenceResumeCount(), support.effectiveCoverageConfig()))
            throw new IllegalArgumentException("补充证据续修次数已达上限。");
        var failed = runtimeStop ? new ArrayList<>(GenerationRepairPolicy.methodNames(GenerationRepairPolicy.failingTestNames(runtime.getFinalExecution()))) : stopped.getFailingTestNamesAtStop();
        result.getScenarios().add(GenerationRepairPolicy.buildEvidenceScenario(evidence.strip(), failed, result.getEvidenceResumeCount() + 1));
        result.setEvidenceResumeCount(result.getEvidenceResumeCount() + 1);
        return runRuntimeValidation(project, psiFile, result, code, cancelled, progress);
    }
}
