package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.coverage.ProjectTestEnvironment;
import com.casc.unittestagent.generator.GeneratedTestCodePostProcessor;
import com.casc.unittestagent.generator.SourceBackedArrangeRepair;
import com.casc.unittestagent.llm.DefaultLlmClientFactory;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmClientFactory;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmConfigManager;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoveragePhase;
import com.casc.unittestagent.model.CoverageSnapshot;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.CoverageStopReason;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.ClassGenerationResult;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.ClassJUnitStopReason;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestExecutionSummary;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.OperationContext;
import com.casc.unittestagent.util.ProjectReadActions;
import com.casc.unittestagent.util.WorkflowBudget;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.casc.unittestagent.validation.TestCodeValidator;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Stable workflow API. Delegates compilation, execution and coverage to per-worker services.
 */
public class UnitTestGenerationService {

    private final GenerationSupport support;

    private final CompileRepairService compilation;

    private final RuntimeValidationService runtime;

    private final CoverageLoopService coverage;

    /**
     * Per-worker configuration snapshot; never writes the IDE's global model settings.
     */
    public UnitTestGenerationService withLlmConfig(LlmConfig config) {
        support.frozenLlmConfig = config == null ? null : config.copy();
        return this;
    }

    public void limitInteractiveRepairs() {
        var llm = support.effectiveLlmConfig();
        llm.setMaxCompileRepairRounds(Math.min(2, llm.getMaxCompileRepairRounds()));
        withLlmConfig(llm);
        var coverage = support.effectiveCoverageConfig();
        coverage.setMaxRepairRounds(Math.min(2, coverage.getMaxRepairRounds()));
        withCoverageConfig(coverage);
    }

    public boolean isModelGenerationEnabled() {
        return (support.frozenLlmConfig == null ? LlmConfigManager.loadSettings() : support.frozenLlmConfig).isEnabled();
    }

    public boolean isIncrementalGenerationEnabled() {
        return (support.frozenLlmConfig == null ? LlmConfigManager.loadSettings() : support.frozenLlmConfig).isIncrementalGeneration();
    }

    WorkflowBudget newWorkflowBudget() {
        var settings = support.frozenLlmConfig == null ? LlmConfigManager.loadSettings() : support.frozenLlmConfig;
        return new WorkflowBudget(settings.getWorkflowMaxModelRequests(), settings.getWorkflowTimeoutSeconds());
    }

    public UnitTestGenerationService withCoverageConfig(CoverageConfig config) {
        support.frozenCoverageConfig = config == null ? null : config.copy();
        return this;
    }

    /**
     * Serialize shared build-tool configuration export, while generation and isolated JVMs stay parallel.
     */
    public UnitTestGenerationService withRuntimeEnvironmentLock(java.util.concurrent.locks.Lock lock) {
        support.runtimeEnvironmentLock = lock;
        return this;
    }

    public UnitTestGenerationService() {
        this((BooleanSupplier) null);
    }

    public UnitTestGenerationService(BooleanSupplier cancelled) {
        this(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), new DefaultLlmClientFactory(), cancelled);
    }

    public UnitTestGenerationService(ProjectSymbolSnapshotBuilder symbolSnapshotBuilder, TestCodeValidator testCodeValidator, LlmClientFactory llmClientFactory) {
        this(symbolSnapshotBuilder, testCodeValidator, llmClientFactory, null);
    }

    public UnitTestGenerationService(ProjectSymbolSnapshotBuilder symbolSnapshotBuilder, TestCodeValidator testCodeValidator, LlmClientFactory llmClientFactory, BooleanSupplier cancelled) {
        this(symbolSnapshotBuilder, testCodeValidator, llmClientFactory, cancelled, TestExecutionServices.defaults());
    }

    public UnitTestGenerationService(ProjectSymbolSnapshotBuilder symbolSnapshotBuilder, TestCodeValidator testCodeValidator, LlmClientFactory llmClientFactory, BooleanSupplier cancelled, TestExecutionServices execution) {
        support = new GenerationSupport(symbolSnapshotBuilder, testCodeValidator, llmClientFactory, cancelled, execution);
        compilation = new CompileRepairService(support);
        runtime = new RuntimeValidationService(support, compilation);
        coverage = new CoverageLoopService(support, compilation, runtime);
    }

    /**
     * 执行单元测试源码生成。
     * 方法把分析模型和场景转换为一个可预览、可写入磁盘的测试文件模型。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param project 当前 IntelliJ 项目上下文，用于消息提示、写命令和对话框归属
     * @param psiFile 当前 PSI 文件，通常是用户正在编辑的 Java 源文件
     * @param editor 当前编辑器，用于读取光标位置并定位优先分析的方法
     * @return 生成流程结果或生成的测试文件模型
     */
    public GenerationResult generate(Project project, PsiFile psiFile, Editor editor) {
        GenerationResult result = analyzeMethod(project, psiFile, editor);
        if (result.getMethodModel() == null) {
            return result;
        }
        return generateArtifacts(project, psiFile, result);
    }

    /**
     * 只执行方法概要与参数约束所需的静态分析。
     * 该入口不读取大模型配置、不发起 HTTP 请求，适合右键打开 UnitMind 后立即执行。
     */
    public GenerationResult analyzeMethod(Project project, PsiFile psiFile, Editor editor) {
        return support.sourceAnalysisService.analyzeMethod(project, psiFile, editor);
    }

    public GenerationResult analyzeTargetMethod(Project project, PsiFile psiFile, String methodId) {
        return support.sourceAnalysisService.analyzeTargetMethod(project, psiFile, methodId);
    }

    /**
     * 基于已完成的静态分析继续生成测试场景、Mock 策略和测试代码。
     * 大模型调用只允许发生在该阶段，不能阻塞方法概要和参数约束分析。
     */
    public GenerationResult generateArtifacts(Project project, PsiFile psiFile, GenerationResult result) {
        if (result.getScenarios().isEmpty())
            result = planScenarios(result);
        if (result.getMockStrategy() == null)
            result = planMockStrategy(result);
        return generateTestCode(project, psiFile, result);
    }

    /**
     * 基于静态分析结果规划测试场景，不调用大模型。
     */
    public GenerationResult planScenarios(GenerationResult result) {
        if (result == null) {
            result = new GenerationResult();
        }
        try {
            MethodModel methodModel = result.getMethodModel();
            if (methodModel == null) {
                throw new IllegalStateException("请先完成方法概要分析。");
            }
            List<TestScenario> scenarios = support.testScenarioPlanner.plan(methodModel, result.getTestStrategies(), result.getSymbolSnapshot());
            GenerationSupport.LOG.info("UnitMind: scenario count = " + scenarios.size());
            result.setScenarios(scenarios);
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            GenerationSupport.LOG.warn("UnitMind: plan scenarios failed, errorType=" + ex.getClass().getSimpleName());
            result.getWarnings().add(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return result;
    }

    /**
     * 基于静态分析结果和规则场景规划 Mock 策略，不调用大模型。
     */
    public GenerationResult planMockStrategy(GenerationResult result) {
        if (result == null) {
            result = new GenerationResult();
        }
        try {
            MethodModel methodModel = result.getMethodModel();
            if (methodModel == null) {
                throw new IllegalStateException("请先完成方法概要分析。");
            }
            if (result.getScenarios().isEmpty()) {
                planScenarios(result);
            }
            MockStrategy ruleMockStrategy = support.mockStrategyPlanner.plan(methodModel, support.executableScenarios(result.getScenarios()));
            int mockCount = ruleMockStrategy.getMockFields() == null ? 0 : ruleMockStrategy.getMockFields().size();
            GenerationSupport.LOG.info("UnitMind: mock count = " + mockCount);
            result.setMockStrategy(ruleMockStrategy);
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            GenerationSupport.LOG.warn("UnitMind: plan mock strategy failed, errorType=" + ex.getClass().getSimpleName());
            result.getWarnings().add(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return result;
    }

    /**
     * 结合用户需求、已选场景和项目源码生成候选 Mock 策略。
     */
    public GenerationResult generateLlmMockStrategy(Project project, PsiFile psiFile, GenerationResult result,
                                                     String mockRequirements) throws Exception {
        if (result == null || result.getMethodModel() == null) {
            throw new IllegalStateException("请先完成方法概要分析。");
        }
        if (mockRequirements == null || mockRequirements.isBlank()) {
            throw new IllegalArgumentException("请填写 Mock 需求。");
        }
        String requirements = mockRequirements.strip();
        var operation = OperationContext.capture(support.taskCancellation);
        operation.checkCancelled();
        LlmConfig llmConfig = support.effectiveLlmConfig();
        if (!llmConfig.isEnabled()) {
            throw new IllegalStateException("大模型未启用，请先在 UnitMind 设置中启用并测试连接。");
        }
        if (result.getScenarios().isEmpty()) {
            planScenarios(result);
        }
        if (result.getMockStrategy() == null) {
            planMockStrategy(result);
        }
        MethodModel methodModel = result.getMethodModel();
        support.ensureSymbolSnapshot(project, psiFile, result);
        LlmGenerationRequest llmRequest = ProjectReadActions.inSmartMode(project, operation, () -> {
            String sourceHash = methodModel.getAnalyzedSourceHash();
            if (psiFile != null && !sourceHash.isBlank() && !sourceHash.equals(CodeFingerprint.sha256(psiFile.getText()))) {
                throw new IllegalStateException("被测源码已修改，请重新分析后生成 Mock 策略。");
            }
            return support.buildLlmRequest(project, methodModel, support.executableScenarios(result.getScenarios()),
                    methodModel.getMethodBodyText(), result.getSymbolSnapshot());
        });
        support.applyGenerationScope(llmRequest, result);
        support.configureMockitoSupport(llmRequest, project, psiFile);
        llmRequest.setMockRequirements(requirements);
        operation.checkCancelled();
        LlmClient llmClient = support.llmClientFactory.create(llmConfig, support.taskCancellation);
        long llmStarted = System.currentTimeMillis();
        LlmGenerationResponse llmResponse = llmClient.generateMockStrategy(llmRequest);
        operation.checkCancelled();
        MockStrategy strategy = llmResponse.getMockStrategy();
        List<String> warnings = llmResponse.getWarnings() == null ? List.of() : llmResponse.getWarnings();
        if (strategy == null || strategy.getStrategyItems() == null || strategy.getStrategyItems().isEmpty()) {
            throw new IllegalStateException(warnings.isEmpty() ? "大模型未返回可展示的 Mock 策略。" : String.join("\n", warnings));
        }
        strategy.setUserRequirements(requirements);
        strategy.setPlanningWarnings(warnings);
        result.setLlmMockStrategy(strategy);
        GenerationSupport.LOG.info("UnitMind LLM: mock strategy completed, durationMs=" + (System.currentTimeMillis() - llmStarted)
                + ", strategyCount=" + strategy.getStrategyItems().size());
        return result;
    }

    /**
     * 基于静态场景和静态 Mock 策略生成测试代码。只有这个阶段允许调用大模型。
     */
    public GenerationResult generateTestCode(Project project, PsiFile psiFile, GenerationResult result) {
        return generateTestCodeInternal(project, psiFile, result, true);
    }

    /**
     * 保留给调用方的快速候选入口；当前整类主流程使用带独立编译门禁的 generateTestCode。
     */
    public GenerationResult generateTestCodeCandidate(Project project, PsiFile psiFile, GenerationResult result) {
        return generateTestCodeInternal(project, psiFile, result, false);
    }

    /**
     * 规则生成器的真实环境接线：注入 classpath 可实例化探针与 Mockito 可用性。
     * 解析失败时保持默认（可用+无探针），不阻塞生成——候选引用 org.mockito 而项目
     * 缺 Mockito 的场景由 ProjectCompileVerifier 的 MOCKITO_UNAVAILABLE 可修复诊断兜底。
     */
    private boolean configureRuleGenerator(Project project, PsiFile psiFile) {
        // 默认按可用处理（兼容无环境上下文的旧流程）；解析成功才覆写。
        support.mockitoAvailabilityOverride = null;
        support.testGenerator.setMockitoAvailable(true);
        support.testGenerator.setTypeInstantiabilityProbe(null);
        if (project == null || psiFile == null)
            return true;
        try {
            ProjectTestEnvironment environment = support.coverageEnvironmentResolver.resolve(project, psiFile);
            if (!environment.isUsable())
                return true;
            List<java.io.File> probeClasspath = new ArrayList<>(environment.getRuntimeClasspath());
            int javaFeature = environment.getLanguageFeature();
            try {
                javaFeature = com.casc.unittestagent.coverage.BundledMockitoRuntime.javaFeature(environment.getJavaExecutable());
            } catch (java.io.IOException versionUnavailable) {
                // The source level remains a conservative fallback for selecting multi-release entries.
            }
            var typeClasspath = new ArrayList<>(probeClasspath);
            typeClasspath.addAll(environment.getPlatformClasspath());
            support.testGenerator.setTypeInstantiabilityProbe(com.casc.unittestagent.generator.ClasspathTypeProbe.from(typeClasspath, javaFeature, support.taskCancellation));
            boolean available = probeClasspath.stream().anyMatch(file -> file != null && file.getName().startsWith("mockito-core"));
            support.testGenerator.setMockitoAvailable(available);
            support.mockitoAvailabilityOverride = available;
            return available;
        } catch (Exception | Error resolveFailure) {
            if (resolveFailure instanceof ProcessCanceledException cancellation)
                throw cancellation;
            GenerationSupport.LOG.warn("UnitMind: rule generator environment probe failed, keep defaults: " + resolveFailure.getClass().getSimpleName());
            return true;
        }
    }

    private GenerationResult generateTestCodeInternal(Project project, PsiFile psiFile, GenerationResult result, boolean validateCandidate) {
        if (result == null) {
            result = new GenerationResult();
        }
        try {
            GenerationSupport.LOG.info("UnitMind: start generate test code");
            MethodModel methodModel = result.getMethodModel();
            if (methodModel == null) {
                throw new IllegalStateException("请先完成方法概要分析。");
            }
            if (result.getScenarios().isEmpty()) {
                planScenarios(result);
            }
            if (result.getMockStrategy() == null) {
                planMockStrategy(result);
            }
            List<TestScenario> scenarios = support.executableScenarios(result.getScenarios());
            if (scenarios.isEmpty())
                throw new IllegalStateException("所选策略暂无可执行场景；请补充场景或调整测试策略。");
            MockStrategy selectedMockStrategy = support.selectedMockStrategy(result);
            configureRuleGenerator(project, psiFile);
            GeneratedTestFile ruleGeneratedTestFile = support.ensureGeneratedFile(methodModel,
                    support.testGenerator.generate(methodModel, scenarios, selectedMockStrategy, result.getSymbolSnapshot()));
            GeneratedTestFile generatedTestFile = ruleGeneratedTestFile;
            LlmConfig llmConfig = support.effectiveLlmConfig();
            GenerationSupport.LOG.info("UnitMind LLM: enabled=" + llmConfig.isEnabled());
            if (llmConfig.isEnabled()) {
                try {
                    support.ensureSymbolSnapshot(project, psiFile, result);
                    ProjectSymbolSnapshot symbolSnapshot = result.getSymbolSnapshot();
                    LlmGenerationRequest llmRequest = ReadAction.compute(() -> support.buildLlmRequest(project, methodModel, scenarios, methodModel.getMethodBodyText(), symbolSnapshot));
                    support.applyGenerationScope(llmRequest, result);
                    support.configureMockitoSupport(llmRequest, project, psiFile);
                    support.applySelectedMockPolicy(llmRequest, selectedMockStrategy);
                    String fixtureNotes = "SELECTED_ONLY".equals(llmRequest.getMockUsagePolicy())
                            && selectedMockStrategy == result.getMockStrategy()
                            ? com.casc.unittestagent.generator.MockSetupPreview.generationNotes(result) : "";
                    llmRequest.setUserInstruction("测试代码必须使用当前用户选择的 Mock 策略，不要重新选择字段级 Mock 或局部 mock。\n"
                            + support.selectedMockStrategySummary(selectedMockStrategy) + fixtureNotes);
                    LlmClient llmClient = support.llmClientFactory.create(llmConfig, support.taskCancellation);
                    long generationStarted = System.currentTimeMillis();
                    LlmGenerationResponse llmResponse = llmClient.generateUnitTest(llmRequest);
                    GenerationSupport.LOG.info("UnitMind LLM: generation completed, durationMs=" + (System.currentTimeMillis() - generationStarted));
                    GeneratedTestCodePostProcessor.ProcessedCode processedCode = support.generatedCodePostProcessor.process(llmResponse.getTestCode(), methodModel);
                    generatedTestFile = support.copyWithContent(ruleGeneratedTestFile, processedCode.getCode());
                    result.setGeneratedByLlm(true);
                    result.setRuleBasedFallback(false);
                    result.setLlmMessage("大模型生成完成。");
                    support.addWarnings(result, llmResponse.getWarnings());
                    support.addWarnings(result, processedCode.getWarnings());
                } catch (Exception llmException) {
                    if (llmException instanceof ProcessCanceledException cancellation)
                        throw cancellation;
                    GenerationSupport.LOG.warn("UnitMind LLM: generation failed, errorType=" + llmException.getClass().getSimpleName());
                    String message = llmException.getMessage() == null ? llmException.getClass().getSimpleName() : llmException.getMessage();
                    result.getWarnings().add("大模型生成失败：" + message);
                    result.setGeneratedByLlm(false);
                    result.setRuleBasedFallback(true);
                    result.setLlmMessage("大模型生成失败：" + message);
                    if (!llmConfig.isFallbackToRuleBased()) {
                        result.getWarnings().add("已禁用自动规则兜底，当前显示按所选策略生成的规则草稿，请人工确认。");
                        generatedTestFile = ruleGeneratedTestFile;
                    }
                }
            } else {
                result.setGeneratedByLlm(false);
                result.setRuleBasedFallback(true);
                result.setLlmMessage("当前测试代码为规则兜底生成，大模型生成失败或未启用。");
            }
            if (result.isRuleBasedFallback() && selectedMockStrategy != null && !selectedMockStrategy.getUserRequirements().isBlank()) {
                support.addWarnings(result, List.of("当前为规则草稿，请人工核对各场景的 Mock 需求。"));
            }
            generatedTestFile = support.ensureGeneratedFile(methodModel, generatedTestFile);
            GeneratedTestCodePostProcessor.ProcessedCode processedCode = support.generatedCodePostProcessor.process(generatedTestFile.getContent(), methodModel);
            generatedTestFile = support.copyWithContent(generatedTestFile, processedCode.getCode());
            support.addWarnings(result, processedCode.getWarnings());
            if (validateCandidate) {
                generatedTestFile = compilation.validateAndRepair(project, psiFile, result, generatedTestFile, llmConfig, true);
            } else {
                var fixture = compilation.prepareGenerationFixtures(project, psiFile, result, generatedTestFile.getContent());
                generatedTestFile = support.copyWithContent(generatedTestFile, fixture.code());
                result.setValidationResult(fixture.diagnostics().isEmpty() ? ValidationResult.status(ValidationStatus.NOT_RUN) : CompileRepairService.fixtureValidation(fixture));
            }
            result.setMethodModel(methodModel);
            result.setGeneratedTestFile(generatedTestFile);
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            GenerationSupport.LOG.warn("UnitMind: generate test code failed, errorType=" + ex.getClass().getSimpleName());
            result.getWarnings().add(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return result;
    }

    /**
     * 返回当前方法的确定性规则候选，供整类 AST 聚合冲突时降级。
     */
    public GeneratedTestFile generateRuleBasedTestFile(GenerationResult result) {
        if (result == null || result.getMethodModel() == null) {
            throw new IllegalStateException("缺少被测方法。");
        }
        if (result.getScenarios().isEmpty())
            planScenarios(result);
        if (result.getMockStrategy() == null)
            planMockStrategy(result);
        return support.ensureGeneratedFile(result.getMethodModel(), support.testGenerator.generate(result.getMethodModel(),
                support.executableScenarios(result.getScenarios()), support.selectedMockStrategy(result), result.getSymbolSnapshot()));
    }

    /**
     * 验证候选测试代码；供生成闭环、手工重新校验和写入门禁复用。
     */
    public ValidationResult validateCode(Project project, PsiFile psiFile, GeneratedTestFile generatedFile, String code) {
        return compilation.validateCode(project, psiFile, generatedFile, code);
    }

    public ValidationResult validateCode(Project project, PsiFile psiFile, GeneratedTestFile generatedFile, String code, BooleanSupplier cancelled) {
        return compilation.validateCode(project, psiFile, generatedFile, code, cancelled);
    }

    GeneratedTestFile validateAndRepair(Project project, PsiFile psiFile, GenerationResult result, GeneratedTestFile initialFile, LlmConfig llmConfig) {
        return compilation.validateAndRepair(project, psiFile, result, initialFile, llmConfig);
    }

    static boolean isCompileRegression(ValidationResult parent, ValidationResult candidate) {
        return CompileRepairService.isCompileRegression(parent, candidate);
    }

    static boolean isCompileDiagnosticRegression(List<CompileDiagnostic> parent, List<CompileDiagnostic> candidate) {
        return CompileRepairService.isCompileDiagnosticRegression(parent, candidate);
    }

    /**
     * 基于当前结果和用户补充要求再次调用大模型。
     */
    public GenerationResult regenerateWithLlmFeedback(Project project, PsiFile psiFile, GenerationResult result, String currentCode, String feedback) throws Exception {
        if (result == null || result.getMethodModel() == null) {
            throw new IllegalStateException("请先完成方法分析。");
        }
        LlmConfig llmConfig = support.effectiveLlmConfig();
        if (!llmConfig.isEnabled()) {
            throw new IllegalStateException("大模型未启用，请先在 UnitMind 设置中启用并测试连接。");
        }
        MethodModel methodModel = result.getMethodModel();
        support.ensureSymbolSnapshot(project, psiFile, result);
        ProjectSymbolSnapshot snapshot = result.getSymbolSnapshot();
        LlmGenerationRequest llmRequest = ReadAction.compute(() -> support.buildLlmRequest(project, methodModel, result.getScenarios(), methodModel.getMethodBodyText(), snapshot));
        support.applyGenerationScope(llmRequest, result);
        support.configureMockitoSupport(llmRequest, project, psiFile);
        MockStrategy selectedMockStrategy = support.selectedMockStrategy(result);
        support.applySelectedMockPolicy(llmRequest, selectedMockStrategy);
        llmRequest.setExistingTestCodeSummary(currentCode);
        llmRequest.setUserInstruction(llmRequest.getMockRequirements().isBlank() ? feedback
                : (feedback == null ? "" : feedback) + "\n按当前已选 Mock 策略装配。\n" + support.selectedMockStrategySummary(selectedMockStrategy));
        try {
            LlmClient llmClient = support.llmClientFactory.create(llmConfig, support.taskCancellation);
            long regenerationStarted = System.currentTimeMillis();
            LlmGenerationResponse llmResponse = llmClient.generateUnitTest(llmRequest);
            GenerationSupport.LOG.info("UnitMind LLM: regeneration completed, durationMs=" + (System.currentTimeMillis() - regenerationStarted));
            if (llmResponse.getMockStrategy() != null && llmResponse.getMockStrategy().getStrategyItems() != null && !llmResponse.getMockStrategy().getStrategyItems().isEmpty()) {
                result.setMockStrategy(llmResponse.getMockStrategy());
            }
            GeneratedTestCodePostProcessor.ProcessedCode processedCode = support.generatedCodePostProcessor.processRepair(llmResponse.getTestCode(), methodModel, currentCode);
            GeneratedTestFile regenerated = support.copyWithContent(result.getGeneratedTestFile(), processedCode.getCode());
            result.setGeneratedByLlm(true);
            result.setRuleBasedFallback(false);
            result.setLlmMessage("大模型重新生成完成。");
            support.addWarnings(result, llmResponse.getWarnings());
            support.addWarnings(result, processedCode.getWarnings());
            result.setGeneratedTestFile(compilation.validateAndRepair(project, psiFile, result, regenerated, llmConfig, true));
            return result;
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            GenerationSupport.LOG.warn("UnitMind LLM: regenerate failed, errorType=" + ex.getClass().getSimpleName());
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            result.setLlmMessage("大模型重新生成失败：" + message);
            throw new IllegalStateException("大模型重新生成失败：" + message, ex);
        }
    }

    /**
     * 旧调用入口保留用于二进制兼容；缺少项目上下文时验证器会明确返回环境错误。
     */
    public GenerationResult regenerateWithLlmFeedback(GenerationResult result, String currentCode, String feedback) throws Exception {
        return regenerateWithLlmFeedback(null, null, result, currentCode, feedback);
    }

    /**
     * 对已经聚合且编译通过的整类测试执行最终 JUnit，并在独立预算内做单调运行修复。
     * 本闭环不计算类级覆盖率；任何候选只有在保护既有通过测试且减少失败集合时才会被接纳。
     */
    public ClassGenerationResult runFinalClassJUnitRepair(Project project, PsiFile psiFile, ClassGenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.runFinalClassJUnitRepair(project, psiFile, result, currentCode, cancelled, progress);
    }

    /**
     * 只做编译、真实执行和分类修复，不启动覆盖率探索或检查覆盖率阈值。
     */
    public GenerationResult runRuntimeValidation(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.runRuntimeValidation(project, psiFile, result, code, cancelled, progress);
    }

    /**
     * Environment proof is separate from the future generated candidate.
     */
    public boolean preflightEnvironment(Project project, PsiFile source, GenerationResult result, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.preflightEnvironment(project, source, result, cancelled, progress);
    }

    /**
     * Explicitly retain passing test method groups; never invokes a model or weakens assertions.
     */
    public GenerationResult retainRunnableTests(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.retainRunnableTests(project, psiFile, result, code, cancelled, progress);
    }

    public GenerationResult retainRunnableTests(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress, boolean measureCoverage) {
        return runtime.retainRunnableTests(project, psiFile, result, code, cancelled, progress, measureCoverage);
    }

    /** Selects only eligible members of a merged preview, then measures the exact retained file. */
    public GenerationResult retainRunnableClassDeliveryTests(Project project, PsiFile source, GenerationResult result,
            String code, String targetPath, Set<String> removableMembers, BooleanSupplier cancelled,
            CoverageProgressListener progress) {
        var selected = runtime.retainRunnableTests(project, source, result, code, cancelled, progress,
                false, Set.copyOf(removableMembers));
        if (selected.getRunnableTestSelectionReport().getStatus()
                != com.casc.unittestagent.model.RunnableTestSelectionReport.Status.PASSED) return selected;
        return runFinalTestRegressionWithCoverage(project, source, selected,
                selected.getGeneratedTestFile().getContent(), targetPath, cancelled, progress);
    }

    /**
     * 合并后执行完整测试类；不自动修改最终文本或已有测试。
     */
    public GenerationResult runFinalTestRegression(Project project, PsiFile psiFile, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.runFinalTestRegression(project, psiFile, result, code, cancelled, progress);
    }

    /**
     * Pure measurement: exact code, real JUnit/JaCoCo, no generation or repair requests.
     */
    public GenerationResult measureCoverage(Project project, PsiFile source, GenerationResult result, String code, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.measureCoverage(project, source, result, code, cancelled, progress);
    }

    /**
     * Executes and measures the exact final file, without repairs, selection or coverage exploration.
     */
    public GenerationResult runFinalTestRegressionWithCoverage(Project project, PsiFile psiFile, GenerationResult result, String code, String targetPath, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.runFinalTestRegressionWithCoverage(project, psiFile, result, code, targetPath, cancelled, progress);
    }

    public record ClassCoverageImprovement(GenerationResult verified, int rounds, int modelRequests, String message) { }

    public ClassCoverageImprovement improveClassCoverage(Project project, PsiFile source, GenerationResult verified,
                                                         BooleanSupplier cancelled, CoverageProgressListener progress) {
        try (var budget = WorkflowBudget.open(newWorkflowBudget())) {
            return new ClassCoverageImprovementService(support, coverage, runtime).improve(project, source, verified, cancelled, progress);
        }
    }

    /**
     * 执行候选测试、分析当前方法覆盖率，并在共享轮次预算内调用大模型补测。
     */
    public GenerationResult runCoverageLoop(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return coverage.runCoverageLoop(project, psiFile, result, currentCode, cancelled, progress);
    }

    public GenerationResult runCoverageLoop(Project project, PsiFile psiFile, GenerationResult result, String currentCode, BooleanSupplier cancelled, CoverageProgressListener progress, List<com.casc.unittestagent.model.CoverageGap> preferredGaps) {
        return coverage.runCoverageLoop(project, psiFile, result, currentCode, cancelled, progress, preferredGaps);
    }

    /**
     * 补充证据续修：把用户在“补充要求”中输入的证据注入为 USER_REQUIREMENT 权威场景，
     * 再从当前测试代码重跑覆盖率闭环。轻量实现——闭环状态每次都从 currentCode 重建，
     * 不做跨调用持久化；续修次数受 {@code unitmind.coverage.maxEvidenceResumes} 限制。
     */
    public GenerationResult resumeCoverageLoopWithEvidence(Project project, PsiFile psiFile, GenerationResult result, String currentCode, String evidence, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return coverage.resumeCoverageLoopWithEvidence(project, psiFile, result, currentCode, evidence, cancelled, progress);
    }

    /**
     * Interactive evidence recovery reruns JUnit only; coverage remains an explicit operation.
     */
    public GenerationResult resumeRuntimeWithEvidence(Project project, PsiFile psiFile, GenerationResult result, String code, String evidence, BooleanSupplier cancelled, CoverageProgressListener progress) {
        return runtime.resumeRuntimeWithEvidence(project, psiFile, result, code, evidence, cancelled, progress);
    }

    /**
     * 构建用户证据场景。必须满足 executableScenarios 的过滤规则（type 非 null、
     * 不以 _REASON 结尾、enabled=true），且只能追加到场景列表末尾——
     * oracleAuthorityReferenceSupported 按 index 引用 USER_REQUIREMENT:k，插入会挪动既有引用。
     */
    static TestScenario buildEvidenceScenario(String evidence, List<String> failingTests, int ordinal) {
        return GenerationRepairPolicy.buildEvidenceScenario(evidence, failingTests, ordinal);
    }

    public static boolean evidenceResumeAllowed(int used, CoverageConfig config) {
        return GenerationRepairPolicy.evidenceResumeAllowed(used, config);
    }

    static String semanticEditSummary(String currentCode, String proposedCode) {
        return GenerationRepairPolicy.semanticEditSummary(currentCode, proposedCode);
    }

    static boolean isRetryableCoverageFailure(Throwable failure) {
        return GenerationRepairPolicy.isRetryableCoverageFailure(failure);
    }

    static Set<String> failingTestNames(List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.failingTestNames(diagnostics);
    }

    static boolean hasOracleSensitiveFailure(List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.hasOracleSensitiveFailure(diagnostics);
    }

    /**
     * A source proof authorizes a restricted input change, never a new expected business value.
     */
    static boolean applySourceBackedArrange(OracleAssessment assessment, SourceBackedArrangeRepair.Proof proof) {
        return GenerationRepairPolicy.applySourceBackedArrange(assessment, proof);
    }

    static boolean isProvenFixtureRepair(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.isProvenFixtureRepair(assessment, diagnostics);
    }

    /**
     * 模型不得用 Fixture 缺失覆盖真实的运行失败类别。三方证据不成立时，
     * 恢复为确定性诊断器给出的类别，避免 UI 继续显示误导性分类。
     */
    static boolean normalizeUnsupportedFixtureClassification(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.normalizeUnsupportedFixtureClassification(assessment, diagnostics);
    }

    static boolean shouldAnalyzePossibleSourceFailure(OracleAssessment assessment) {
        return GenerationRepairPolicy.shouldAnalyzePossibleSourceFailure(assessment);
    }

    static boolean isProvenNoInteractionsContradictionRepair(String currentCode, String proposedCode, List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.isProvenNoInteractionsContradictionRepair(currentCode, proposedCode, diagnostics);
    }

    /**
     * 忽略断言自定义消息和栈行号，只表示外部可观测的失败状态。
     */
    static String runtimeFailureSignature(List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.runtimeFailureSignature(diagnostics);
    }

    static Set<String> failingTestNames(TestExecutionSummary summary) {
        return GenerationRepairPolicy.failingTestNames(summary);
    }

    static Set<String> passedTestNames(TestExecutionSummary summary) {
        return GenerationRepairPolicy.passedTestNames(summary);
    }

    /**
     * skipped 名单：接受门禁用它守住“失败→跳过”伪修复（failed 会下降但不是修复）。
     */
    static Set<String> skippedTestNames(TestExecutionSummary summary) {
        return GenerationRepairPolicy.skippedTestNames(summary);
    }

    /**
     * Oracle 仲裁停止时的终态路由：按失败类别的 repairStrategy 分流，而不是把一切
     * 非 SUSPECTED_SUT_BUG 的仲裁一律归为“Oracle 证据不足”——那会把依赖缺失、
     * 框架启动失败、外部资源不可达等运行时环境问题错误归咎到 Oracle。
     * EVIDENCE_REQUIRED/UNCLASSIFIED 保留 NEEDS_REVIEW+ORACLE_INCONCLUSIVE（证据续修入口）；
     * DETERMINISTIC → TEST_FAILED+TEST_DESIGN_ERROR（沿用 Slf4j 守卫先例）；
     * ENVIRONMENT → TEST_FAILED+RUNTIME_ENVIRONMENT_FAILURE（写入门禁保持受保护语义）。
     */
    static CoverageStatus coverageStatusForOracle(OracleAssessment assessment) {
        return GenerationRepairPolicy.coverageStatusForOracle(assessment);
    }

    static CoverageStopReason coverageStopReasonForOracle(OracleAssessment assessment) {
        return GenerationRepairPolicy.coverageStopReasonForOracle(assessment);
    }

    static ClassJUnitStatus classStatusForOracle(OracleAssessment assessment) {
        return GenerationRepairPolicy.classStatusForOracle(assessment);
    }

    static ClassJUnitStopReason classStopReasonForOracle(OracleAssessment assessment) {
        return GenerationRepairPolicy.classStopReasonForOracle(assessment);
    }

    static String oracleStopMessage(OracleAssessment assessment) {
        return GenerationRepairPolicy.oracleStopMessage(assessment);
    }

    /**
     * 按 FailureCategory 元数据生成诚实的停止文案：结构错误、缺证据与环境问题不再
     * 统一显示为“Oracle 证据冲突或不足”；EVIDENCE_REQUIRED 类别附带用户可补充的信息模板。
     */
    static String oracleStopMessage(OracleAssessment assessment, List<String> failingTestNames) {
        return GenerationRepairPolicy.oracleStopMessage(assessment, failingTestNames);
    }

    static boolean oracleAuthorityReferenceSupported(LlmGenerationRequest request, OracleAssessment assessment) {
        return GenerationRepairPolicy.oracleAuthorityReferenceSupported(request, assessment);
    }

    /**
     * 用户补充证据的作用域判定：evidenceScopedFailingTests 非空时，名单必须与
     * 本轮失败测试（request.failingTestIds，testName() 规范化格式）有交集。
     * 名单为空（未限定）或本轮无失败名单时不强校验。
     */
    static boolean evidenceScopeCoversFailingTests(LlmGenerationRequest request, int index) {
        return GenerationRepairPolicy.evidenceScopeCoversFailingTests(request, index);
    }

    /**
     * 引用校验失败且根因是作用域不匹配时的专用降级说明；空串表示不适用。
     */
    static String evidenceScopeRejectionNote(LlmGenerationRequest request, OracleAssessment assessment) {
        return GenerationRepairPolicy.evidenceScopeRejectionNote(request, assessment);
    }

    static AcceptedCoverageCandidate chooseCoverageCandidate(AcceptedCoverageCandidate current, String code, CoverageSnapshot snapshot, List<com.casc.unittestagent.model.CoverageGap> gaps) {
        return CoverageLoopService.chooseCoverageCandidate(current, code, snapshot, gaps);
    }

    static final class AcceptedCoverageCandidate {

        final String code;

        final CoverageSnapshot snapshot;

        final List<com.casc.unittestagent.model.CoverageGap> gaps;

        AcceptedCoverageCandidate(String code, CoverageSnapshot snapshot, List<com.casc.unittestagent.model.CoverageGap> gaps) {
            this.code = code == null ? "" : code;
            this.snapshot = snapshot;
            this.gaps = gaps == null ? new ArrayList<>() : new ArrayList<>(gaps);
        }

        String getCode() {
            return code;
        }

        CoverageSnapshot getSnapshot() {
            return snapshot;
        }
    }

    static final class ClassRunCandidate {

        final ValidationResult validation;

        final TestExecutionSummary execution;

        final boolean cancelled;

        final boolean environmentError;

        final String message;

        ClassRunCandidate(ValidationResult validation, TestExecutionSummary execution, boolean cancelled, boolean environmentError, String message) {
            this.validation = validation == null ? ValidationResult.status(ValidationStatus.NOT_RUN) : validation;
            this.execution = execution == null ? new TestExecutionSummary() : execution;
            this.cancelled = cancelled;
            this.environmentError = environmentError;
            this.message = message == null ? "" : message;
        }
    }

    /**
     * Coverage-loop identity is based on a canonical Java AST, so whitespace-only formatting from
     * the model or post-processor cannot consume a semantic attempt or evade cycle detection.
     * Invalid candidates deliberately fall back to their raw text because the parser cannot prove
     * semantic equivalence for code that does not parse.
     */
    static String testCodeFingerprint(String code) {
        return GenerationRepairPolicy.testCodeFingerprint(code);
    }

    static String repeatedRuntimeMessage(String currentCode, String improvedHash, List<RuntimeDiagnostic> diagnostics, int repeatCount, boolean repairBudgetExhausted, String historicalFailure) {
        return GenerationRepairPolicy.repeatedRuntimeMessage(currentCode, improvedHash, diagnostics, repeatCount, repairBudgetExhausted, historicalFailure);
    }

    static String unchangedRepairMessage(String phase, String stage, String historicalFailure) {
        return GenerationRepairPolicy.unchangedRepairMessage(phase, stage, historicalFailure);
    }

    static String repeatedCompileMessage(int repeatCount, boolean repairBudgetExhausted, String historicalFailure) {
        return GenerationRepairPolicy.repeatedCompileMessage(repeatCount, repairBudgetExhausted, historicalFailure);
    }

    enum CoverageAttemptKind {

        EXPLORATION, REPAIR
    }

    static int rememberRepeatedTransition(Map<String, Integer> transitions, String currentHash, String candidateHash) {
        return CoverageLoopService.rememberRepeatedTransition(transitions, currentHash, candidateHash);
    }

    static boolean shouldRetryHistoricalRepair(int repeatCount, CoverageAttemptBudget budget, CoverageConfig config) {
        return CoverageLoopService.shouldRetryHistoricalRepair(repeatCount, budget, config);
    }

    /**
     * 分离探索与修复配额，避免候选语法/运行错误吞掉真正的覆盖率探索机会。
     */
    static final class CoverageAttemptBudget {

        int explorationCalls;

        int repairCalls;

        int totalCalls() {
            return explorationCalls + repairCalls;
        }

        int remainingRepairs(CoverageConfig config) {
            return Math.max(0, config.getMaxRepairRounds() - repairCalls);
        }

        boolean canUse(CoverageAttemptKind kind, CoverageConfig config) {
            if (config == null || kind == null)
                return false;
            return kind == CoverageAttemptKind.REPAIR ? repairCalls < config.getMaxRepairRounds() : explorationCalls < config.getMaxRounds();
        }

        void consume(CoverageAttemptKind kind, CoverageReport report) {
            if (kind == CoverageAttemptKind.REPAIR) {
                repairCalls++;
                if (report != null)
                    report.incrementRepairRounds();
            } else {
                explorationCalls++;
                if (report != null)
                    report.incrementExplorationRounds();
            }
            if (report != null)
                report.setRounds(totalCalls());
        }

        /**
         * 返回有变化候选后计入预算；在安全门禁被拒绝的补丁也单独扣除预算。
         */
        boolean consumeChangedCandidate(CoverageAttemptKind kind, CoverageReport report, boolean changed) {
            if (!changed)
                return false;
            consume(kind, report);
            return true;
        }
    }

    static final class CoverageImprovement {

        final String code;

        final String rawModelHash;

        final String postProcessedHash;

        final String stabilizedHash;

        final String normalizedHash;

        final boolean unchanged;

        final String unchangedStage;

        final OracleAssessment oracleAssessment;

        final LlmGenerationRequest analysisRequest;

        CoverageImprovement(String code, String rawModelHash, String postProcessedHash, String stabilizedHash, String normalizedHash, boolean unchanged, String unchangedStage) {
            this.code = code;
            this.rawModelHash = rawModelHash;
            this.postProcessedHash = postProcessedHash;
            this.stabilizedHash = stabilizedHash;
            this.normalizedHash = normalizedHash;
            this.unchanged = unchanged;
            this.unchangedStage = unchangedStage == null ? "" : unchangedStage;
            this.oracleAssessment = null;
            this.analysisRequest = null;
        }

        CoverageImprovement(String code, OracleAssessment oracleAssessment, LlmGenerationRequest analysisRequest) {
            this.code = code == null ? "" : code;
            String hash = GenerationRepairPolicy.testCodeFingerprint(this.code);
            this.rawModelHash = hash;
            this.postProcessedHash = hash;
            this.stabilizedHash = hash;
            this.normalizedHash = hash;
            this.unchanged = false;
            this.unchangedStage = "";
            this.oracleAssessment = oracleAssessment;
            this.analysisRequest = analysisRequest;
        }

        static CoverageImprovement terminal(String code, OracleAssessment assessment, LlmGenerationRequest analysisRequest) {
            return new CoverageImprovement(code, assessment, analysisRequest);
        }

        static CoverageImprovement terminal(String code, OracleAssessment assessment) {
            return terminal(code, assessment, null);
        }
    }

    static final class CoverageModelException extends Exception {

        CoverageModelException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static Set<String> rememberRuntimeDiagnostics(List<RuntimeDiagnostic> history, List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.rememberRuntimeDiagnostics(history, diagnostics);
    }

    /**
     * 一次模型请求只处理一个失败测试。优先处理有确定性、不需要改 Oracle 的
     * Mockito/反射/fixture 错误，避免另一个契约不足的失败终止整批修复。
     */
    static List<RuntimeDiagnostic> focusRuntimeDiagnostics(List<RuntimeDiagnostic> diagnostics) {
        return GenerationRepairPolicy.focusRuntimeDiagnostics(diagnostics);
    }

    /**
     * 把每个候选内部会重复的阶段映射到全局单调进度区间。
     * 候选闭环占 6%-84%，余下区间留给最终校验。
     */
    static double coverageProgressFraction(CoverageConfig config, CoveragePhase phase, int candidate, double fallback) {
        return CoverageLoopService.coverageProgressFraction(config, phase, candidate, fallback);
    }

    /**
     * 构造发送给大模型的结构化上下文。
     */
    LlmGenerationRequest buildLlmRequest(Project project, MethodModel methodModel, List<TestScenario> scenarios, String sourceText, ProjectSymbolSnapshot symbolSnapshot) {
        return support.buildLlmRequest(project, methodModel, scenarios, sourceText, symbolSnapshot);
    }
}
