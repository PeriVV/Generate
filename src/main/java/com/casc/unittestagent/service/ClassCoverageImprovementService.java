package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CandidateEvidenceFactory;
import com.casc.unittestagent.coverage.CoverageLoopPolicy;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.coverage.MockitoStaticMockSupport;
import com.casc.unittestagent.generator.IncrementalCandidateGuard;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.OperationContext;
import com.casc.unittestagent.util.WorkflowBudget;
import com.casc.unittestagent.validation.JUnitExecutionEvidence;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Extends an exact validated delivery preview using the class coverage counters from full regressions. */
final class ClassCoverageImprovementService {
    private final GenerationSupport support;
    private final CoverageLoopService coverage;
    private final RuntimeValidationService runtime;

    ClassCoverageImprovementService(GenerationSupport support, CoverageLoopService coverage, RuntimeValidationService runtime) {
        this.support = support;
        this.coverage = coverage;
        this.runtime = runtime;
    }

    UnitTestGenerationService.ClassCoverageImprovement improve(Project project, PsiFile source, GenerationResult verified,
                                                               BooleanSupplier cancelled, CoverageProgressListener progress) {
        String production = ReadAction.compute(source::getText);
        String sourceHash = CodeFingerprint.sha256(production);
        if (!isVerified(verified, sourceHash)
                || !CandidateEvidenceFactory.isCurrent(project, verified.getRuntimeValidationReport().getCandidateEvidence()))
            throw new IllegalStateException("覆盖率或执行环境已变化，请重新验证合并预览。");
        var llm = support.effectiveLlmConfig();
        var config = support.effectiveCoverageConfig();
        if (!llm.isEnabled() || config.getMaxRounds() == 0)
            return new UnitTestGenerationService.ClassCoverageImprovement(verified, 0, 0, "请启用大模型并设置补测轮次。");

        var operation = OperationContext.capture(cancelled);
        var listener = progress == null ? CoverageProgressListener.NONE : progress;
        var budget = new UnitTestGenerationService.CoverageAttemptBudget();
        var report = CoverageReport.status(CoverageStatus.RUNNING);
        report.setLineThreshold(config.getLineThreshold());
        report.setBranchThreshold(config.getBranchThreshold());
        Map<String, GenerationResult> entries = new HashMap<>();
        Set<String> tried = new HashSet<>();
        Set<String> declined = new HashSet<>();
        GenerationResult best = verified;
        String message = "已用完本次类级补测轮次。";
        try {
            var environment = support.resolveExecutionEnvironment(project, source, cancelled);
            if (!environment.isUsable()) throw new IllegalStateException("类级补测执行环境不可用。");
            var mockito = MockitoStaticMockSupport.detect(environment.getRuntimeClasspath());
            var client = support.llmClientFactory.create(llm, cancelled);
            for (int round = 0; round < config.getMaxRounds(); round++) {
                operation.checkCancelled();
                var measured = best.getFinalTestFileReport();
                report.setGenerated(measured.getClassCoverage());
                report.setPreferredGaps(List.of());
                report.setGaps(measured.getClassGaps().stream().filter(gap -> gap.getEntryPoint() != null).toList());
                var targets = CoverageLoopPolicy.focusedGaps(report, declined.size() + 1).stream()
                        .filter(gap -> !declined.contains(CoverageLoopPolicy.gapKey(gap))).limit(1).toList();
                if (targets.isEmpty()) {
                    if (!declined.isEmpty()) message = "模型未能为当前可达缺口追加测试，已停止重复请求。";
                    else message = measured.getClassGaps().isEmpty() ? "整类已无覆盖缺口。" : "剩余缺口暂无可确认的测试入口。";
                    break;
                }
                var target = targets.get(0);
                report.setPreferredGaps(targets);
                String entryId = target.getEntryPoint().methodId();
                var entry = entries.computeIfAbsent(entryId, id -> support.sourceAnalysisService.analyzeTargetMethod(project, source, id));
                if (!sourceHash.equals(entry.getMethodModel().getAnalyzedSourceHash()))
                    throw new IllegalStateException("补测入口的业务源码已变化，请重新验证。");
                String original = best.getGeneratedTestFile().getContent();
                double start = (double) round / config.getMaxRounds();
                listener.update("正在为第 " + target.getLineNumber() + " 行生成补测，经 " + entryId + " 进入…",
                        start);
                var proposal = coverage.improveCoverageCandidate(project, entry, report, original, List.of(), List.of(), Set.of(), Set.of(),
                        budget, UnitTestGenerationService.CoverageAttemptKind.EXPLORATION, config, client, mockito, production,
                        "提升最终合并测试对业务类的覆盖率。通过缺口的 entryMethod 和 callPath 执行目标路径。"
                                + "只在外层类追加独立的 @Test 与必要的私有辅助方法，保留原有测试和装配。");
                if (proposal.unchanged) {
                    declined.add(CoverageLoopPolicy.gapKey(target));
                    continue;
                }
                if (!tried.add(proposal.normalizedHash)) {
                    report.incrementNoProgressCandidates();
                    continue;
                }
                try {
                    IncrementalCandidateGuard.validate(original, proposal.code);
                } catch (IllegalArgumentException | com.github.javaparser.ParseProblemException rejected) {
                    report.incrementNoProgressCandidates();
                    continue;
                }
                var candidate = GenerationSnapshotFactory.runtimeCandidate(best, proposal.code);
                runtime.runFinalTestRegressionWithCoverage(project, source, candidate, proposal.code, measured.getTargetPath(), cancelled,
                        (text, fraction) -> listener.update(text, start + fraction / config.getMaxRounds()));
                operation.checkCancelled();
                if (!isVerified(candidate, sourceHash)
                        || !JUnitExecutionEvidence.retainsInventory(best.getRuntimeValidationReport().getFinalExecution(),
                            candidate.getRuntimeValidationReport().getFinalExecution())
                        || !CoverageLoopPolicy.improved(measured.getClassCoverage(), measured.getClassGaps(),
                            candidate.getFinalTestFileReport().getClassCoverage(), candidate.getFinalTestFileReport().getClassGaps())) {
                    report.incrementNoProgressCandidates();
                    continue;
                }
                best = candidate;
                // The accepted tests change the model's context, so previously declined gaps can be tried again.
                declined.clear();
                if (CoverageLoopPolicy.perfect(best.getFinalTestFileReport().getClassCoverage())) {
                    message = "整类已达到满覆盖。";
                    break;
                }
            }
        } catch (UnitTestGenerationService.CoverageModelException failed) {
            message = "补测模型请求中止。原因是 " + support.safeMessage(failed);
        } catch (WorkflowBudget.Exceeded exhausted) {
            message = exhausted.reason();
        }
        if (!sourceHash.equals(ReadAction.compute(() -> CodeFingerprint.sha256(source.getText())))
                || !CandidateEvidenceFactory.isCurrent(project, best.getRuntimeValidationReport().getCandidateEvidence()))
            throw new IllegalStateException("补测期间业务源码或执行环境已变化，请重新验证合并预览。");
        if (best == verified && report.getModelRequests() > 0) message += " 已保留通过回归的版本，本次覆盖无增益。";
        return new UnitTestGenerationService.ClassCoverageImprovement(best, report.getExplorationRounds(), report.getModelRequests(), message);
    }

    private boolean isVerified(GenerationResult result, String sourceHash) {
        String codeHash = CodeFingerprint.sha256(result.getGeneratedTestFile().getContent());
        var classCoverage = result.getFinalTestFileReport().getClassCoverage();
        return result.getValidationResult().isPassedFor(codeHash) && result.getRuntimeValidationReport().isPassedFor(codeHash, sourceHash)
                && classCoverage.isAvailable() && classCoverage.getCandidateEvidence() != null
                && classCoverage.getCandidateEvidence().matches(codeHash, sourceHash);
    }
}
