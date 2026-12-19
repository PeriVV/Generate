package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.FixtureLifecycleAnalyzer;
import com.casc.unittestagent.coverage.MockWiringAnalyzer;
import com.casc.unittestagent.coverage.SpringFixtureAnalyzer;
import com.casc.unittestagent.generator.GeneratedTestCodePostProcessor;
import com.casc.unittestagent.generator.ConstructorFixturePreflight;
import com.casc.unittestagent.generator.SourceImportPreflight;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.ClassGenerationResult;
import com.casc.unittestagent.model.MethodGenerationItem;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.RuntimeRepairDisposition;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.model.ValidationStage;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import com.casc.unittestagent.service.UnitTestGenerationService.*;

/**
 * Candidate compilation, fixture preflight and bounded compile repair; preserves rollback and assertion gates.
 */
final class CompileRepairService {

    private final GenerationSupport support;

    CompileRepairService(GenerationSupport support) {
        this.support = support;
    }

    /**
     * 验证候选测试代码；供生成闭环、手工重新校验和写入门禁复用。
     */
    ValidationResult validateCode(Project project, PsiFile psiFile, GeneratedTestFile generatedFile, String code) {
        return validateCode(project, psiFile, generatedFile, code, support.taskCancellation);
    }

    ValidationResult validateCode(Project project, PsiFile psiFile, GeneratedTestFile generatedFile, String code, BooleanSupplier cancelled) {
        ValidationResult validation = support.testCodeValidator.validate(project, psiFile, generatedFile, code, cancelled);
        GenerationSupport.LOG.info("UnitMind validation: status=" + validation.getStatus() + ", errors=" + validation.getDiagnostics().size() + ", durationMs=" + validation.getDurationMillis());
        if (validation.getStatus() != ValidationStatus.PASSED) {
            support.logValidationDiagnostics("validation", validation.getDiagnostics());
        }
        return validation;
    }

    GeneratedTestFile validateAndRepair(Project project, PsiFile psiFile, GenerationResult result, GeneratedTestFile initialFile, LlmConfig llmConfig) {
        // Class assembly probes have no method model. Runtime repair candidates retain their own scope gates.
        return validateAndRepair(project, psiFile, result, initialFile, llmConfig, result != null && result.getMethodModel() == null);
    }

    ConstructorFixturePreflight.Result prepareGenerationFixtures(Project project, PsiFile psiFile, GenerationResult result, String code) {
        var imported = SourceImportPreflight.prepare(project, psiFile, code);
        code = imported.code();
        var policy = new LlmGenerationRequest();
        MockStrategy strategy = support.selectedMockStrategy(result);
        support.applySelectedMockPolicy(policy, strategy);
        boolean allowMocks = "SELECTED_ONLY".equals(policy.getMockUsagePolicy()) || strategy == null && GenerationSupport.MOCKITO_USAGE.matcher(code).find() && !(support.mockitoAvailabilityOverride != null && !support.mockitoAvailabilityOverride);
        var fixture = ConstructorFixturePreflight.prepare(project, psiFile, code, allowMocks);
        if (imported.changed()) {
            var warnings = new ArrayList<>(fixture.warnings());
            warnings.add("已依据当前模块生产源码的真实类型绑定补齐导入：" + String.join(", ", imported.imports()));
            fixture = new ConstructorFixturePreflight.Result(fixture.code(), fixture.changes() + imported.imports().size(), warnings, fixture.diagnostics());
        }
        if (psiFile != null) {
            var lifecycleDiagnostics = new ArrayList<>(FixtureLifecycleAnalyzer.preflight(ReadAction.compute(psiFile::getText), fixture.code()));
            lifecycleDiagnostics.addAll(MockWiringAnalyzer.preflight(MockWiringAnalyzer.sources(psiFile), fixture.code()));
            lifecycleDiagnostics.addAll(SpringFixtureAnalyzer.preflight(MockWiringAnalyzer.sources(psiFile), fixture.code()));
            if (!lifecycleDiagnostics.isEmpty()) {
                var allDiagnostics = new ArrayList<>(fixture.diagnostics());
                allDiagnostics.addAll(lifecycleDiagnostics);
                fixture = new ConstructorFixturePreflight.Result(fixture.code(), fixture.changes(), fixture.warnings(), allDiagnostics);
            }
        }
        support.addWarnings(result, fixture.warnings());
        if (fixture.changes() > 0 || !fixture.diagnostics().isEmpty())
            GenerationSupport.LOG.info("UnitMind generation preflight: imports=" + imported.imports().size() + ", constructorFills=" + (fixture.changes() - imported.imports().size()) + ", unresolved=" + fixture.diagnostics().size());
        return fixture;
    }

    static ValidationResult fixtureValidation(ConstructorFixturePreflight.Result fixture) {
        var validation = ValidationResult.status(ValidationStatus.FAILED);
        validation.setCodeHash(CodeFingerprint.sha256(fixture.code()));
        fixture.diagnostics().forEach(d -> d.setValidationStage(ValidationStage.SOURCE_PREFLIGHT));
        validation.setDiagnostics(fixture.diagnostics());
        return validation;
    }

    GeneratedTestFile validateAndRepair(Project project, PsiFile psiFile, GenerationResult result, GeneratedTestFile initialFile, LlmConfig llmConfig, boolean prepareFixtures) {
        return validateAndRepair(project, psiFile, result, initialFile, llmConfig, prepareFixtures, support.taskCancellation);
    }

    GeneratedTestFile validateAndRepair(Project project, PsiFile psiFile, GenerationResult result, GeneratedTestFile initialFile, LlmConfig llmConfig, boolean prepareFixtures, BooleanSupplier cancelled) {
        var operation = com.casc.unittestagent.util.OperationContext.capture(cancelled);
        GeneratedTestFile candidate = initialFile;
        int repairAttempts = 0;
        Set<String> seenFailures = new HashSet<>();
        GeneratedTestFile repairParent = null;
        ValidationResult repairParentValidation = null;
        String rejectedRepairFeedback = "";
        boolean allowRepair = llmConfig != null && llmConfig.isEnabled() && result.isGeneratedByLlm();
        LlmClient repairClient = allowRepair ? support.llmClientFactory.create(llmConfig, cancelled) : null;
        while (true) {
            operation.checkCancelled();
            if (!prepareFixtures) {
                var imported = SourceImportPreflight.prepare(project, psiFile, candidate.getContent());
                if (imported.changed()) {
                    candidate = support.copyWithContent(candidate, imported.code());
                    support.addWarnings(result, List.of("已依据生产源码类型绑定补齐导入：" + String.join(", ", imported.imports())));
                }
            }
            var fixture = prepareFixtures ? prepareGenerationFixtures(project, psiFile, result, candidate.getContent()) : null;
            if (fixture != null && fixture.changes() > 0)
                candidate = support.copyWithContent(candidate, fixture.code());
            ValidationResult validation = fixture != null && !fixture.diagnostics().isEmpty() ? fixtureValidation(fixture) : validateCode(project, psiFile, candidate, candidate.getContent(), cancelled);
            validation.setRepairAttempts(repairAttempts);
            result.setValidationResult(validation);
            if (repairParent != null && repairParentValidation != null) {
                if (isCompileRegression(repairParentValidation, validation)) {
                    String regression = compileRegressionSummary(repairParentValidation, validation);
                    GenerationSupport.LOG.warn("UnitMind validation: rejected regressive compile repair, " + regression);
                    result.getWarnings().add("第 " + repairAttempts + " 轮编译修复使诊断恶化，已回滚：" + regression);
                    candidate = repairParent;
                    validation = repairParentValidation;
                    validation.setRepairAttempts(repairAttempts);
                    result.setValidationResult(validation);
                    rejectedRepairFeedback = "上一修复候选已被质量门禁回滚：" + regression + "。必须从 currentTestCode 重新做更小修改，不得重复该候选。";
                } else {
                    rejectedRepairFeedback = "";
                }
                repairParent = null;
                repairParentValidation = null;
            }
            if (validation.getStatus() == ValidationStatus.PASSED) {
                result.setLlmMessage(repairAttempts == 0 ? result.getLlmMessage() : "大模型生成完成，并根据编译诊断自动修复 " + repairAttempts + " 轮。");
                return candidate;
            }
            if (!allowRepair || validation.getStatus() == ValidationStatus.ENVIRONMENT_ERROR || !validation.hasRepairableErrors() || repairAttempts >= llmConfig.getMaxCompileRepairRounds()) {
                support.addValidationWarning(result, validation);
                return candidate;
            }
            String failureFingerprint = validation.getCodeHash() + "|" + support.diagnosticFingerprint(validation.getDiagnostics()) + "|" + rejectedRepairFeedback;
            if (!seenFailures.add(failureFingerprint)) {
                result.getWarnings().add("编译修复未取得进展，已提前停止重复请求。");
                support.addValidationWarning(result, validation);
                return candidate;
            }
            try {
                repairAttempts++;
                GenerationResult repairContext = repairContext(result, validation, candidate.getContent());
                MethodModel methodModel = repairContext.getMethodModel();
                ProjectSymbolSnapshot snapshot = repairContext.getSymbolSnapshot();
                LlmGenerationRequest repairRequest = ReadAction.compute(() -> support.buildLlmRequest(project, methodModel, support.executableScenarios(repairContext.getScenarios()), methodModel.getMethodBodyText(), snapshot));
                support.applyGenerationScope(repairRequest, result, methodModel);
                support.configureMockitoSupport(repairRequest, project, psiFile);
                support.applySelectedMockPolicy(repairRequest, support.selectedMockStrategy(repairContext));
                repairRequest.setExistingTestCodeSummary(candidate.getContent());
                repairRequest.setCompilerDiagnostics(validation.getDiagnostics());
                repairRequest.setRepairAttempt(repairAttempts);
                repairRequest.setUserInstruction("只修复编译错误，保持当前用户选择的 Mock 策略。\n" + rejectedRepairFeedback + (rejectedRepairFeedback.isBlank() ? "" : "\n") + affectedMethodSummary(result, validation, candidate.getContent()) + support.selectedMockStrategySummary(support.selectedMockStrategy(repairContext)));
                GenerationSupport.LOG.info("UnitMind validation: repair attempt=" + repairAttempts + ", diagnosticCount=" + validation.getDiagnostics().size());
                LlmGenerationResponse repaired = repairClient.repairUnitTest(repairRequest);
                GeneratedTestCodePostProcessor.ProcessedCode processed = support.generatedCodePostProcessor.processRepair(repaired.getTestCode(), methodModel, candidate.getContent());
                String repairedCode = processed.getCode();
                String assertionLoss = com.casc.unittestagent.validation.CompileRepairAssertionGuard.loss(candidate.getContent(), repairedCode);
                if (!assertionLoss.isBlank()) {
                    result.getWarnings().add(assertionLoss + " 已保留原候选，继续有界修复。");
                    rejectedRepairFeedback = assertionLoss + " 请使用符号快照中的真实 API 修复装配和调用，保留测试与行为断言。";
                    validation.setRepairAttempts(repairAttempts);
                    continue;
                }
                if (support.preserveCompileOracle) {
                    var inventory = com.casc.unittestagent.validation.JUnitTestInventory.methods(candidate.getContent());
                    var proposed = com.casc.unittestagent.validation.JUnitTestInventory.methods(repairedCode);
                    var ids = inventory.stream().map(com.casc.unittestagent.validation.JUnitTestInventory.Method::id).collect(Collectors.toSet());
                    if (!ids.equals(proposed.stream().map(com.casc.unittestagent.validation.JUnitTestInventory.Method::id).collect(Collectors.toSet())))
                        throw new IllegalArgumentException("编译修复不得增删测试或更改测试签名。");
                    var keep = new OracleAssessment();
                    keep.setDisposition(RuntimeRepairDisposition.REPAIR_TEST);
                    support.runtimeOracleGate.validateRepair(keep, candidate.getContent(), repairedCode, inventory.stream().map(com.casc.unittestagent.validation.JUnitTestInventory.Method::name).collect(Collectors.toSet()));
                }
                if (result instanceof ClassGenerationResult) {
                    repairedCode = support.coverageTestClassStabilizer.preserveTestsDuringRepair(candidate.getContent(), repairedCode);
                }
                GenerationSupport.LOG.info("UnitMind validation: repairResponse diagnosis=" + support.safeLogValue(repaired.getDiagnosisRootCauseCategory()) + ", evidenceCount=" + repaired.getDiagnosisEvidence().size() + ", editTargets=" + repaired.getEdits().stream().map(edit -> support.safeLogValue(edit.getTargetMethod())).toList() + ", semanticEdits=" + support.safeLogValue(GenerationRepairPolicy.semanticEditSummary(candidate.getContent(), repairedCode)));
                repairParent = candidate;
                repairParentValidation = validation;
                candidate = support.copyWithContent(candidate, repairedCode);
                support.addWarnings(result, repaired.getWarnings());
                support.addWarnings(result, processed.getWarnings());
            } catch (Exception ex) {
                if (ex instanceof ProcessCanceledException cancellation)
                    throw cancellation;
                result.getWarnings().add("自动编译修复失败：" + support.safeMessage(ex));
                ValidationResult lastValidation = result.getValidationResult();
                lastValidation.setRepairAttempts(repairAttempts);
                return candidate;
            }
        }
    }

    static boolean isCompileRegression(ValidationResult parent, ValidationResult candidate) {
        if (parent == null || candidate == null)
            return false;
        if (candidate.getStatus() == ValidationStatus.ENVIRONMENT_ERROR && parent.getStatus() != ValidationStatus.ENVIRONMENT_ERROR)
            return true;
        return isCompileDiagnosticRegression(parent.getDiagnostics(), candidate.getDiagnostics());
    }

    static boolean isCompileDiagnosticRegression(List<CompileDiagnostic> parent, List<CompileDiagnostic> candidate) {
        List<CompileDiagnostic> before = parent == null ? List.of() : parent;
        List<CompileDiagnostic> after = candidate == null ? List.of() : candidate;
        long beforeNonRepairable = before.stream().filter(item -> !item.isRepairable()).count();
        long afterNonRepairable = after.stream().filter(item -> !item.isRepairable()).count();
        if (afterNonRepairable > beforeNonRepairable)
            return true;
        if (!before.isEmpty() && !after.isEmpty() && before.stream().allMatch(d -> d.getValidationStage() == ValidationStage.SOURCE_PREFLIGHT) && after.stream().allMatch(d -> d.getValidationStage() == ValidationStage.JAVA_COMPILATION && d.isRepairable() && "TEST_SOURCE".equals(d.getSourceOrigin())))
            return false;
        // javac stops before flow analysis when symbol attribution fails. Fixing an import can
        // therefore expose MORE checked-exception errors without introducing a regression.
        // Only accept this known phase transition; unrelated/new resolution errors still use
        // the normal regression gate, and target-source/environment errors never qualify.
        if (!before.isEmpty() && !after.isEmpty() && before.stream().allMatch(item -> item.isRepairable() && "TEST_SOURCE".equals(item.getSourceOrigin()) && Set.of("CANNOT_FIND_SYMBOL", "PACKAGE_NOT_FOUND").contains(item.getCode())) && after.stream().allMatch(item -> item.isRepairable() && "TEST_SOURCE".equals(item.getSourceOrigin()) && "UNREPORTED_EXCEPTION".equals(item.getCode())))
            return false;
        return after.size() > before.size();
    }

    static String compileRegressionSummary(ValidationResult parent, ValidationResult candidate) {
        return compileRegressionSummary(parent == null ? List.of() : parent.getDiagnostics(), candidate == null ? List.of() : candidate.getDiagnostics());
    }

    static String compileRegressionSummary(List<CompileDiagnostic> parent, List<CompileDiagnostic> candidate) {
        Set<String> beforeCodes = diagnosticCodes(parent);
        Set<String> afterCodes = diagnosticCodes(candidate);
        Set<String> introduced = new LinkedHashSet<>(afterCodes);
        introduced.removeAll(beforeCodes);
        Set<String> unresolved = new LinkedHashSet<>(beforeCodes);
        unresolved.retainAll(afterCodes);
        return "errors " + (parent == null ? 0 : parent.size()) + " -> " + (candidate == null ? 0 : candidate.size()) + ", introduced=" + introduced + ", unresolved=" + unresolved;
    }

    static Set<String> diagnosticCodes(List<CompileDiagnostic> diagnostics) {
        Set<String> codes = new LinkedHashSet<>();
        if (diagnostics == null)
            return codes;
        for (CompileDiagnostic diagnostic : diagnostics) {
            if (diagnostic != null)
                codes.add(diagnostic.getCode());
        }
        return codes;
    }

    /**
     * 整类修复时根据编译诊断行选择对应的方法场景和 PSI 符号快照。
     */
    GenerationResult repairContext(GenerationResult result, ValidationResult validation, String currentCode) {
        if (!(result instanceof ClassGenerationResult) || validation == null)
            return result;
        ClassGenerationResult classResult = (ClassGenerationResult) result;
        for (CompileDiagnostic diagnostic : validation.getDiagnostics()) {
            if (diagnostic.getLine() <= 0)
                continue;
            MethodGenerationItem owner = methodOwnerAtLine(classResult, diagnostic.getLine(), currentCode);
            if (owner != null && owner.getResult() != null)
                return owner.getResult();
        }
        for (MethodGenerationItem item : classResult.getMethodItems()) {
            if (item.getResult() != null && item.getResult().getMethodModel() != null)
                return item.getResult();
        }
        return result;
    }

    String affectedMethodSummary(GenerationResult result, ValidationResult validation, String currentCode) {
        if (!(result instanceof ClassGenerationResult) || validation == null)
            return "";
        ClassGenerationResult classResult = (ClassGenerationResult) result;
        Set<String> affected = new LinkedHashSet<>();
        for (CompileDiagnostic diagnostic : validation.getDiagnostics()) {
            MethodGenerationItem owner = methodOwnerAtLine(classResult, diagnostic.getLine(), currentCode);
            if (owner != null)
                affected.add(owner.getMethodId());
        }
        if (affected.isEmpty()) {
            return "当前是整类测试修复，必须保留其他方法已生成的测试。\n";
        }
        return "编译诊断涉及的方法为 " + String.join(", ", affected) + "。必须返回完整测试类并保留其他方法已通过的测试。\n";
    }

    boolean containsGeneratedLine(MethodGenerationItem item, long line) {
        return item != null && line > 0 && item.getGeneratedStartLine() > 0 && item.getGeneratedStartLine() <= line && line <= item.getGeneratedEndLine();
    }

    /**
     * 修复后的整类代码行号可能已改变，优先使用聚合器植入并要求 LLM 保留的 methodId 标记。
     * 标记被外部模型删除时，再回退到首轮 AST 记录的行范围。
     */
    MethodGenerationItem methodOwnerAtLine(ClassGenerationResult result, long line, String code) {
        String markerId = methodMarkerAtLine(code, line);
        if (!markerId.isBlank()) {
            for (MethodGenerationItem item : result.getMethodItems()) {
                if (markerId.equals(item.getMethodId()))
                    return item;
            }
        }
        for (MethodGenerationItem item : result.getMethodItems()) {
            if (containsGeneratedLine(item, line))
                return item;
        }
        return null;
    }

    String methodMarkerAtLine(String code, long diagnosticLine) {
        if (code == null || code.isBlank() || diagnosticLine <= 0)
            return "";
        String[] lines = code.split("\\R", -1);
        int limit = (int) Math.min(lines.length, diagnosticLine);
        String owner = "";
        for (int index = 0; index < limit; index++) {
            int marker = lines[index].indexOf("UnitMind method:");
            if (marker >= 0)
                owner = lines[index].substring(marker + "UnitMind method:".length()).trim();
        }
        return owner;
    }
}
