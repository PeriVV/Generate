package com.casc.unittestagent.service;

import com.casc.unittestagent.batch.BatchResultCopies;
import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.generator.IncrementalCandidateGuard;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.*;
import com.casc.unittestagent.validation.JUnitTestInventory;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Publishes only whole passing revisions; failed extensions cannot replace the last passing version. */
public final class IncrementalGenerationService {
    private final UnitTestGenerationService generation;
    public IncrementalGenerationService(UnitTestGenerationService generation) { this.generation = generation; }

    public GenerationResult generate(Project project, PsiFile source, GenerationResult input, BooleanSupplier cancelled,
            CoverageProgressListener progress, Consumer<GenerationResult> ready, boolean artifacts) {
        var all = input.getScenarios().stream().map(TestScenario::copy).toList();
        var executable = all.stream().filter(this::selected).filter(s -> s.getReadiness() != ScenarioReadiness.NEEDS_CONFIRMATION).toList();
        var report = new IncrementalGenerationReport(); report.setEnabled(true);
        report.setRequested(all.stream().filter(this::selected).map(TestScenario::getScenarioId).toList());
        report.setDeferred(all.stream().filter(this::selected).filter(s -> s.getReadiness() == ScenarioReadiness.NEEDS_CONFIRMATION).map(TestScenario::getScenarioId).toList());
        input.setIncrementalReport(report);
        if (executable.isEmpty()) { report.setStopReason("所选场景需要补充输入、唯一测试名称或期望依据。"); input.getWarnings().add(report.getStopReason()); return input; }
        var first = firstBatch(executable);
        input.setScenarios(first.stream().map(TestScenario::copy).toList());
        GenerationResult candidate;
        try {
            candidate = artifacts ? generation.generateArtifacts(project, source, input) : generation.generateTestCode(project, source, input);
            candidate = enforceInitialScope(project, source, candidate, first, report, progress);
        }
        finally { input.setScenarios(new ArrayList<>(all)); }
        candidate.setScenarios(new ArrayList<>(all)); candidate.setIncrementalReport(report);
        if (candidate.getGeneratedTestFile() == null || candidate.getValidationResult().getStatus() != ValidationStatus.PASSED) return candidate;
        try { requireScenarioGroups("",code(candidate),first); }
        catch(IllegalArgumentException mismatch) { return candidate; }
        generation.runRuntimeValidation(project, source, candidate, code(candidate), cancelled, progress);
        if (!passed(project, candidate)) return candidate;
        var done = mapped(first, code(candidate));
        report.setCompleted(done);
        report.setCaseMappings(caseMappings(all,code(candidate)));
        verifyFixture(project, candidate);
        updateMetrics(candidate);
        addRevision(candidate, "", done);
        ready.accept(BatchResultCopies.copy(candidate));
        if (done.size() != first.size()) {
            report.setStopReason("已保留通过版本；模型未使用全部场景指定的测试方法名，未将未映射场景标记完成。");
            return candidate;
        }
        return extend(project, source, candidate, all, cancelled, progress, ready);
    }

    public GenerationResult extend(Project project, PsiFile source, GenerationResult baseline, List<TestScenario> all,
            BooleanSupplier cancelled, CoverageProgressListener progress, Consumer<GenerationResult> ready) {
        if (!passed(project, baseline)) throw new IllegalStateException("请先完整验证当前版本，再继续未完成场景。");
        var plan = baseline.getFixturePlan();
        if (plan == null || !plan.policyHash().equals(GenerationContextPlanner.policyHash(baseline)))
            throw new IllegalStateException("Mock 策略或装配计划已改变，请重新生成并验证。");
        if (source == null || !plan.sourceHash().equals(com.intellij.openapi.application.ReadAction.compute(() -> CodeFingerprint.sha256(source.getText()))))
            throw new IllegalStateException("被测源码已变化，请重新分析后生成。");
        var current = BatchResultCopies.copy(baseline);
        var report = current.getIncrementalReport();
        report.setBlocked(List.of());
        report.setCompleted(mapped(all.stream().filter(this::selected)
                .filter(s -> report.getRequested().contains(s.getScenarioId()) && !report.getDeferred().contains(s.getScenarioId())).toList(), code(current)));
        var seen = new HashSet<String>(); seen.add(CodeFingerprint.sha256(code(current)));
        while (!report.getPending().isEmpty()) {
            if (WorkflowBudget.current() != null && WorkflowBudget.current().isExpired()) {
                try { WorkflowBudget.current().check(); }
                catch (WorkflowBudget.Exceeded exhausted) { report.setStopReason(exhausted.reason()); }
                break;
            }
            OperationContext.capture(cancelled).checkCancelled();
            if (!passed(project, current)) { report.setStopReason("源码或执行环境已变化，已停止扩展，请重新验证。"); break; }
            var batch = all.stream().filter(s -> report.getPending().contains(s.getScenarioId()) && !report.getBlocked().contains(s.getScenarioId())).limit(3).toList();
            if (batch.isEmpty()) { if(report.getBlocked().isEmpty())report.setStopReason("场景计划已变化，请重新分析。"); break; }
            var next = GenerationSnapshotFactory.runtimeCandidate(current, code(current));
            next.setScenarios(batch.stream().map(TestScenario::copy).toList());
            next.setFixturePlan(current.getFixturePlan());
            try {
                progress.update("已有 " + report.getCompleted().size() + " 个场景可审阅，正在扩展 " + batch.size() + " 个场景...", 0.5);
                generation.regenerateWithLlmFeedback(project, source, next, code(current),
                        "本轮仅新增 context.scenarios。每个场景至少一个方法组，名称使用 methodName 或 methodName__具体用例；一个场景允许多个有区分的输入。"
                        + "保留已有类身份、注解、字段、初始化、测试和辅助方法原样；不要重写已通过用例。"
                        + "新测试不得增加生命周期或字段；必要时使用局部对象和无注解的私有辅助方法。"
                        + "新增导入不能改变已有绑定；优先使用全限定名。无法可靠确定期望时在 warnings 说明。" );
                if (!GenerationContextPlanner.policyHash(current).equals(GenerationContextPlanner.policyHash(next)))
                    throw new IllegalArgumentException("增量响应改变了用户已选 Mock 策略。");
                IncrementalCandidateGuard.validate(code(current), code(next));
                requireScenarioGroups(code(current), code(next), batch);
                String hash = CodeFingerprint.sha256(code(next));
                if (!seen.add(hash)) throw new IllegalArgumentException("增量响应重复了历史候选。");
                generation.runRuntimeValidation(project, source, next, code(next), cancelled, progress);
                IncrementalCandidateGuard.validate(code(current), code(next));
                requireScenarioGroups(code(current), code(next), batch);
                if (!passed(project, next)) throw new IllegalArgumentException(next.getRuntimeValidationReport().getMessage());
                var done = mapped(batch, code(next));
                if (done.size() != batch.size()) throw new IllegalArgumentException("新增测试没有完整映射本轮场景名称，未推进完成计数。");
                String parent = CodeFingerprint.sha256(code(current));
                next.setScenarios(new ArrayList<>(all)); next.setIncrementalReport(report);
                var completed = new ArrayList<>(report.getCompleted()); completed.addAll(done); report.setCompleted(completed);
                report.setCaseMappings(caseMappings(all,code(next)));
                verifyFixture(project, next); updateMetrics(next); addRevision(next, parent, completed);
                current = next;
                ready.accept(BatchResultCopies.copy(current));
            } catch (com.intellij.openapi.progress.ProcessCanceledException cancelledTask) {
                if (!(cancelledTask instanceof WorkflowBudget.Exceeded)) throw cancelledTask;
                report.setStopReason(((WorkflowBudget.Exceeded)cancelledTask).reason());
                current.getWorkflowReport().setStopReason(report.getStopReason()); break;
            } catch (Exception rejected) {
                next.setScenarios(new ArrayList<>(all));
                next.getWarnings().add("增量候选未接纳：" + rejected.getMessage());
                if (next.getRuntimeValidationReport().getStatus() == ClassJUnitStatus.PASSED) {
                    next.getRuntimeValidationReport().setStatus(ClassJUnitStatus.TEST_FAILED);
                    next.getRuntimeValidationReport().setStopReason(ClassJUnitStopReason.TEST_DESIGN_ERROR);
                    next.getRuntimeValidationReport().setMessage("增量保护拒绝此候选：" + rejected.getMessage());
                }
                report.setRejectedCandidate(new CandidateRevision(report.getRevisions().size() + 1,
                        CodeFingerprint.sha256(code(current)), batch.stream().map(TestScenario::getScenarioId).toList(), next));
                var blocked=new ArrayList<>(report.getBlocked());blocked.addAll(batch.stream().map(TestScenario::getScenarioId).toList());report.setBlocked(blocked);
                report.setStopReason("部分新增场景受阻，保留最近通过版本；其他独立场景继续：" + rejected.getMessage());
            }
        }
        current.setIncrementalReport(report); current.setScenarios(new ArrayList<>(all));
        return current;
    }

    public static boolean passed(Project project, GenerationResult result) {
        if (result.getGeneratedTestFile() == null || result.getMethodModel() == null) return false;
        String hash = CodeFingerprint.sha256(code(result)); var runtime = result.getRuntimeValidationReport();
        return result.getValidationResult().isPassedFor(hash)
                && runtime.isPassedFor(hash, result.getMethodModel().getAnalyzedSourceHash())
                && runtime.getCandidateEvidence() != null && CandidateEvidenceFactory.isCurrent(project, runtime.getCandidateEvidence());
    }
    private static void updateMetrics(GenerationResult result) {
        var budget = WorkflowBudget.current(); if (budget == null) return;
        var report = result.getWorkflowReport();
        report.setModelRequests(budget.requests()); report.setRequestLimit(budget.requestLimit());
        report.setDurationMillis(budget.elapsedMillis());
        if (report.getFirstReadyMillis() < 0) report.setFirstReadyMillis(budget.elapsedMillis());
    }
    private List<TestScenario> firstBatch(List<TestScenario> values) {
        var normal=values.stream().filter(s -> s.getType().startsWith("NORMAL")).findFirst();
        return List.of(normal.orElseGet(() -> values.stream().min(Comparator.comparingInt(s ->
                s.getReadiness()==ScenarioReadiness.CONTRACT_BACKED?0:"HIGH".equals(s.getOracleConfidence())?1:2)).orElseThrow()));
    }

    private GenerationResult enforceInitialScope(Project project, PsiFile source, GenerationResult candidate,
            List<TestScenario> scenes, IncrementalGenerationReport report, CoverageProgressListener progress) {
        if (candidate.getGeneratedTestFile()==null || candidate.getValidationResult().getStatus()!=ValidationStatus.PASSED)return candidate;
        try { requireScenarioGroups("",code(candidate),scenes);return candidate; }
        catch (IllegalArgumentException mismatch) {
            rejectScope(candidate,report,scenes,mismatch.getMessage());
            progress.update("模型输出包含未选择场景，正在重试指定范围...",0.15);
            GenerationResult scoped=null;
            try {
                String policy=GenerationContextPlanner.policyHash(candidate);
                scoped=GenerationSnapshotFactory.runtimeCandidate(candidate,code(candidate));
                generation.regenerateWithLlmFeedback(project,source,scoped,code(candidate),
                        "SCENARIO_SCOPE：本轮只生成 context.scenarios，且每个场景至少对应一个 JUnit 方法组，名称使用根名或根名__具体用例，根名为 "
                        +scenes.stream().map(TestScenario::getMethodNameEn).toList()+"。同一场景内可保留多个有效输入；请将这些方法绑定到对应根名。与场景无关的行为保留在 warnings 建议中。"
                        +"辅助方法不得带测试或生命周期注解。可以使用参数化测试，但不得把其他场景合并进当前正常场景。"
                        +"这是生成范围校正，尚未执行业务 JUnit，不是根据失败结果删除测试。上一范围诊断："+mismatch.getMessage());
                if(!policy.equals(GenerationContextPlanner.policyHash(scoped)))throw new IllegalArgumentException("范围重试改变了已选 Mock 策略。");
                requireScenarioGroups("",code(scoped),scenes);
                scoped.getWarnings().removeIf(w->w.startsWith("模型输出未满足首批场景范围"));
                scoped.getWarnings().add("模型首次输出超出所选场景，已重试一次；原候选保留供比较。");
                report.setStopReason("");return scoped;
            } catch(com.intellij.openapi.progress.ProcessCanceledException cancelled){throw cancelled;}
            catch(Exception failure){var rejected=scoped!=null&&scoped.getGeneratedTestFile()!=null?scoped:candidate;rejectScope(rejected,report,scenes,failure.getMessage());return rejected;}
        }
    }
    private void rejectScope(GenerationResult candidate, IncrementalGenerationReport report,List<TestScenario> scenes,String reason) {
        String message="模型输出未满足首批场景范围，未执行业务 JUnit："+reason;
        report.setStopReason(message);candidate.getWarnings().add(message);
        candidate.getRuntimeValidationReport().setStatus(ClassJUnitStatus.TEST_FAILED);
        candidate.getRuntimeValidationReport().setStopReason(ClassJUnitStopReason.TEST_DESIGN_ERROR);
        candidate.getRuntimeValidationReport().setMessage(message);
        report.setRejectedCandidate(new CandidateRevision(1,"",scenes.stream().map(TestScenario::getScenarioId).toList(),candidate));
    }
    private static void requireScenarioGroups(String before,String after,List<TestScenario> scenes) {
        var previous=before.isBlank()?Set.<String>of():JUnitTestInventory.methods(before).stream().map(JUnitTestInventory.Method::id).collect(java.util.stream.Collectors.toSet());
        var names=JUnitTestInventory.methods(after).stream().filter(m->!previous.contains(m.id())).map(JUnitTestInventory.Method::name).toList();
        var expected=scenes.stream().map(TestScenario::getMethodNameEn).toList();
        if(new HashSet<>(names).size()!=names.size()
                || expected.stream().anyMatch(root->names.stream().noneMatch(name->matches(root,name)))
                || names.stream().anyMatch(name->expected.stream().filter(root->matches(root,name)).count()!=1))
            throw new IllegalArgumentException("应使用场景根名或根名__具体用例 "+expected+"，实际新增 "+names);
    }
    private List<String> mapped(List<TestScenario> scenes, String code) {
        var names = JUnitTestInventory.methods(code).stream().collect(java.util.stream.Collectors.groupingBy(JUnitTestInventory.Method::name, java.util.stream.Collectors.counting()));
        return scenes.stream().filter(s -> names.entrySet().stream().anyMatch(e->e.getValue()==1 && matches(s.getMethodNameEn(),e.getKey()))).map(TestScenario::getScenarioId).toList();
    }
    private static boolean matches(String root,String name){return root!=null && (root.equals(name)||name.startsWith(root+"__")&&name.length()>root.length()+2);}
    private static Map<String,List<String>> caseMappings(List<TestScenario> scenes,String code){
        var names=JUnitTestInventory.methods(code).stream().map(JUnitTestInventory.Method::name).toList();var mapped=new LinkedHashMap<String,List<String>>();
        for(var scene:scenes){var cases=names.stream().filter(name->matches(scene.getMethodNameEn(),name)).toList();if(!cases.isEmpty())mapped.put(scene.getScenarioId(),cases);}return mapped;
    }
    private void verifyFixture(Project project, GenerationResult result) {
        if (result.getFixturePlan() != null) result.setFixturePlan(result.getFixturePlan().verified(
                IncrementalCandidateGuard.fixtureCode(code(result)), IncrementalCandidateGuard.fixtureHash(code(result)), result.getMethodModel().getMethodId()));
        FixturePlanCache.remember(project,result.getFixturePlan());
    }
    private void addRevision(GenerationResult result, String parent, List<String> done) {
        result.setTestQualityReport(com.casc.unittestagent.validation.TestQualityAnalyzer.assess(result,code(result)));
        var revisions = new ArrayList<>(result.getIncrementalReport().getRevisions());
        revisions.add(new CandidateRevision(revisions.size() + 1, parent, done, result));
        result.getIncrementalReport().setRevisions(revisions);
    }
    private boolean selected(TestScenario scenario) { return scenario.isEnabled() && scenario.getType() != null && !scenario.getType().endsWith("_REASON") && !scenario.getType().equals("USER_EVIDENCE"); }
    private static String code(GenerationResult result) { return result.getGeneratedTestFile() == null ? "" : result.getGeneratedTestFile().getContent(); }
}
