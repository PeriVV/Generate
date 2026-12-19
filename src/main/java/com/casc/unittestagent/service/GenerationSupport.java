package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageConfigManager;
import com.casc.unittestagent.coverage.JacocoCoverageExecutor;
import com.casc.unittestagent.coverage.JavaBinaryName;
import com.casc.unittestagent.coverage.MockitoStaticMockSupport;
import com.casc.unittestagent.coverage.ProjectTestEnvironment;
import com.casc.unittestagent.coverage.ProjectTestEnvironmentResolver;
import com.casc.unittestagent.coverage.TestSandboxCompiler;
import com.casc.unittestagent.coverage.MockWiringAnalyzer;
import com.casc.unittestagent.coverage.FixturePreparationAnalyzer;
import com.casc.unittestagent.coverage.SpringFixtureAnalyzer;
import com.casc.unittestagent.generator.GeneratedTestCodePostProcessor;
import com.casc.unittestagent.generator.CoverageTestClassStabilizer;
import com.casc.unittestagent.generator.ClassRuntimeRepairStabilizer;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.RuntimeOracleGate;
import com.casc.unittestagent.generator.SourceBackedArrangeRepair;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmClientFactory;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmConfigManager;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.CallContextModel;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.MockStrategyItem;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.SourceBugAnalysis;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.ScenarioReadiness;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.TestCodeValidator;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.function.BooleanSupplier;
import com.casc.unittestagent.service.UnitTestGenerationService.*;

/**
 * Per-worker collaborators, configuration snapshots and shared request preparation. No UI or global mutable state.
 */
final class GenerationSupport {

    /**
     * 日志对象，用于记录生成链路关键数据和异常堆栈。
     */
    static final Logger LOG = Logger.getInstance(UnitTestGenerationService.class);

    /**
     * 发送给大模型的调用点数量上限，避免引用过多导致 Prompt 失控。
     */
    static final int MAX_USAGE_COUNT = 20;

    /**
     * 瞬时网络失败单独重试，不挤占真正的覆盖率探索轮次。
     */
    static final int MAX_COVERAGE_TRANSPORT_RETRIES = 2;

    /**
     * JSON/完整源码格式错误单独重试一次。
     */
    static final int MAX_COVERAGE_FORMAT_RETRIES = 1;

    /**
     * 后处理后代码未变时使用独立强化重试，不消耗语义修复预算。
     */
    static final int MAX_COVERAGE_UNCHANGED_RETRIES = 2;

    static final String COVERAGE_ENGINE_REVISION = "state-v5.15-callback-coverage-accounting";

    /**
     * 历史候选回退先向模型反馈循环证据，只在同一转换重复时停止。
     */
    static final int MAX_HISTORICAL_REPAIR_RETRIES = 2;

    static final Pattern MOCKITO_USAGE = Pattern.compile("(?s)(?:import\\s+(?:static\\s+)?org\\.mockito|@Mock\\b|\\bMockito\\.|" + "\\b(?:mock|spy|when|verify|doReturn|doThrow|doNothing)\\s*\\()");

    /**
     * 测试场景规划器，负责根据模型生成用例类型。
     */
    final TestScenarioPlanner testScenarioPlanner = new TestScenarioPlanner();

    /**
     * Mock 策略规划器，负责根据依赖调用生成规则描述。
     */
    final MockStrategyPlanner mockStrategyPlanner = new MockStrategyPlanner();

    /**
     * 测试源码生成器，负责输出最终 JUnit 与 Mockito 代码。
     */
    final JUnitMockitoTestGenerator testGenerator = new JUnitMockitoTestGenerator();

    /**
     * 生成代码后处理器，负责清理无效代码并提示可编译性风险。
     */
    final GeneratedTestCodePostProcessor generatedCodePostProcessor = new GeneratedTestCodePostProcessor();

    /**
     * 纯覆盖率补测只接纳 AST 新增成员，避免全量重写破坏已通过脚手架。
     */
    final CoverageTestClassStabilizer coverageTestClassStabilizer = new CoverageTestClassStabilizer();

    final ClassRuntimeRepairStabilizer classRuntimeRepairStabilizer = new ClassRuntimeRepairStabilizer();

    final RuntimeOracleGate runtimeOracleGate = new RuntimeOracleGate();

    boolean preserveCompileOracle;

    /**
     * PSI 真实符号快照构建器。
     */
    final ProjectSymbolSnapshotBuilder symbolSnapshotBuilder;

    /**
     * 项目编译验证器。
     */
    final TestCodeValidator testCodeValidator;

    /**
     * 大模型客户端工厂。
     */
    final LlmClientFactory llmClientFactory;

    final ProjectTestEnvironmentResolver coverageEnvironmentResolver;

    /**
     * 最近一次规则生成接线的 Mockito 可用性；null=未知（按可用处理，兼容旧流程）。
     */
    Boolean mockitoAvailabilityOverride;

    final TestSandboxCompiler sandboxCompiler;

    final JacocoCoverageExecutor coverageExecutor;

    final BooleanSupplier taskCancellation;

    final SourceAnalysisService sourceAnalysisService;

    final com.casc.unittestagent.coverage.ExecutionEnvironmentSession executionEnvironmentSession;

    LlmConfig frozenLlmConfig;

    CoverageConfig frozenCoverageConfig;

    java.util.concurrent.locks.Lock runtimeEnvironmentLock;

    LlmConfig effectiveLlmConfig() {
        return frozenLlmConfig == null ? LlmConfigManager.forGeneration(LlmConfigManager.loadSettings()) : frozenLlmConfig.copy();
    }

    CoverageConfig effectiveCoverageConfig() {
        return frozenCoverageConfig == null ? CoverageConfigManager.load() : frozenCoverageConfig.copy();
    }

    ProjectTestEnvironment resolveExecutionEnvironment(Project project, PsiFile source, BooleanSupplier cancelled) {
        if (runtimeEnvironmentLock == null)
            return executionEnvironmentSession.resolve(project, source, cancelled);
        var operation = com.casc.unittestagent.util.OperationContext.capture(cancelled);
        boolean acquired = false;
        try {
            while (!acquired) {
                operation.checkCancelled();
                acquired = runtimeEnvironmentLock.tryLock(50, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            operation.checkCancelled();
            return executionEnvironmentSession.resolve(project, source, cancelled);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ProcessCanceledException();
        } finally {
            if (acquired)
                runtimeEnvironmentLock.unlock();
        }
    }

    GenerationSupport(ProjectSymbolSnapshotBuilder symbolSnapshotBuilder, TestCodeValidator testCodeValidator, LlmClientFactory llmClientFactory, BooleanSupplier cancelled, TestExecutionServices execution) {
        this.coverageEnvironmentResolver = execution.environments();
        this.sandboxCompiler = execution.compiler();
        this.coverageExecutor = execution.executor();
        this.executionEnvironmentSession = new com.casc.unittestagent.coverage.ExecutionEnvironmentSession(coverageEnvironmentResolver);
        this.taskCancellation = cancelled;
        this.sourceAnalysisService = new SourceAnalysisService(symbolSnapshotBuilder, cancelled);
        this.symbolSnapshotBuilder = symbolSnapshotBuilder;
        this.testCodeValidator = testCodeValidator;
        this.llmClientFactory = llmClientFactory;
    }

    void applyGenerationScope(LlmGenerationRequest request, GenerationResult result) {
        applyGenerationScope(request, result, result == null ? null : result.getMethodModel());
    }

    void applyGenerationScope(LlmGenerationRequest request, GenerationResult result, MethodModel requestMethod) {
        if (request == null || result == null)
            return;
        request.setGenerationScope(result.getGenerationScope());
        request.setTestStrategies(result.getTestStrategies());
        request.setGenerationGuidance(result.getGenerationGuidance());
        MockStrategy strategy = result.getLlmMockStrategy();
        request.setMockRequirements(result.isUseLlmMockStrategy() && strategy != null ? strategy.getUserRequirements() : "");
        request.setMethodId(requestMethod == null ? "" : requestMethod.getMethodId());
        request.setClassMethodSignatures(result.getClassMethodSignatures());
        request.setSharedFixtureSummary(result.getSharedFixtureSummary());
        request.setFixturePlan(result.getFixturePlan());
    }

    MockStrategy selectedMockStrategy(GenerationResult result) {
        if (result.isUseLlmMockStrategy() && result.getLlmMockStrategy() != null) {
            return result.getLlmMockStrategy();
        }
        return result.getMockStrategy();
    }

    void addWarnings(GenerationResult result, List<String> warnings) {
        if (result == null || warnings == null) {
            return;
        }
        for (String warning : warnings) {
            if (warning != null && !warning.isBlank() && !result.getWarnings().contains(warning)) {
                result.getWarnings().add(warning);
            }
        }
    }

    void ensureSymbolSnapshot(Project project, PsiFile psiFile, GenerationResult result) {
        if (result == null || result.getMethodModel() == null) {
            return;
        }
        if (result.getSymbolSnapshot() == null || !result.getSymbolSnapshot().isUsable()) {
            var operation = com.casc.unittestagent.util.OperationContext.capture(taskCancellation);
            ProjectSymbolSnapshot snapshot = com.casc.unittestagent.util.ProjectReadActions.inSmartMode(project, operation, () -> symbolSnapshotBuilder.build(project, psiFile, -1, result.getMethodModel()));
            result.setSymbolSnapshot(snapshot);
        }
        if (project != null && psiFile != null) {
            try {
                var environment = coverageEnvironmentResolver.resolve(project, psiFile);
                com.casc.unittestagent.parser.CompiledApiSnapshotEnricher.enrich(project, result.getSymbolSnapshot(), environment.getRuntimeClasspath(), taskCancellation);
            } catch (Exception unavailable) {
                if (unavailable instanceof ProcessCanceledException cancellation)
                    throw cancellation;
                LOG.debug("Compiled API enrichment unavailable", unavailable);
            }
        }
    }

    void addValidationWarning(GenerationResult result, ValidationResult validation) {
        if (validation == null || validation.getStatus() == ValidationStatus.PASSED) {
            return;
        }
        String prefix = validation.getStatus() == ValidationStatus.ENVIRONMENT_ERROR ? "编译环境校验失败：" : "生成代码编译未通过：";
        String detail = validation.getDiagnostics().isEmpty() ? validation.getStatus().name() : validation.getDiagnostics().get(0).getCode() + " - " + validation.getDiagnostics().get(0).getMessage();
        String warning = prefix + detail;
        if (!result.getWarnings().contains(warning)) {
            result.getWarnings().add(warning);
        }
    }

    String diagnosticFingerprint(List<CompileDiagnostic> diagnostics) {
        StringBuilder builder = new StringBuilder();
        for (CompileDiagnostic diagnostic : diagnostics) {
            builder.append(diagnostic.getCode()).append('|').append(diagnostic.getSourceOrigin()).append('|').append(diagnostic.getLine()).append('|').append(diagnostic.getMessage()).append('\n');
        }
        return CodeFingerprint.sha256(builder.toString());
    }

    String safeMessage(Exception ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    String selectedMockStrategySummary(MockStrategy strategy) {
        if (strategy == null || strategy.getStrategyItems() == null || strategy.getStrategyItems().isEmpty()) {
            return "当前选择的 Mock 策略为空；禁止为了使用 Mockito 而新建 mock、spy 或 verify。";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < strategy.getStrategyItems().size(); i++) {
            if (i >= 30 && strategy.getUserRequirements().isBlank()) {
                builder.append("- 其余策略省略。\n");
                break;
            }
            MockStrategyItem item = strategy.getStrategyItems().get(i);
            builder.append("- enabled=").append(item.isGenerate()).append(", dependencyType=").append(item.getDependencyType()).append(", target=").append(item.getObjectName()).append(", method=").append(item.getMethodName()).append(", source=").append(item.getSource()).append(", mockitoStrategy=").append(item.getMockitoStrategy()).append(", note=").append(item.getRemark()).append("\n");
        }
        return builder.toString();
    }

    void applySelectedMockPolicy(LlmGenerationRequest request, MockStrategy strategy) {
        if (request == null)
            return;
        boolean enabledMockito = false;
        if (strategy != null && strategy.getStrategyItems() != null) {
            for (MockStrategyItem item : strategy.getStrategyItems()) {
                if (item == null || !item.isGenerate())
                    continue;
                String value = item.getMockitoStrategy() == null ? "" : item.getMockitoStrategy().toLowerCase(Locale.ROOT);
                if (value.contains("mock") || value.contains("spy") || value.contains("verify")) {
                    enabledMockito = true;
                    break;
                }
            }
        }
        request.setMockUsagePolicy(enabledMockito && !(mockitoAvailabilityOverride != null && !mockitoAvailabilityOverride) ? "SELECTED_ONLY" : "FORBIDDEN");
    }

    String mockPolicyForExistingCode(String code) {
        String value = code == null ? "" : code;
        boolean usesMockito = MOCKITO_USAGE.matcher(value).find();
        return usesMockito ? "PRESERVE_EXISTING" : "FORBIDDEN";
    }

    List<TestScenario> executableScenarios(List<TestScenario> scenarios) {
        List<TestScenario> executable = new ArrayList<>();
        for (TestScenario scenario : scenarios) {
            if (scenario.getType() == null || scenario.getType().endsWith("_REASON")) {
                continue;
            }
            // 用户在场景表格取消勾选的场景保留展示，但不再进入生成。
            if (!scenario.isEnabled()) {
                continue;
            }
            if (scenario.isReadinessAssessed() && scenario.getReadiness() == ScenarioReadiness.NEEDS_CONFIRMATION)
                continue;
            executable.add(scenario);
        }
        return executable;
    }

    /**
     * 最多调用一次只读归因。失败只影响解释可用性，绝不改变 Oracle 终态或测试代码。
     */
    SourceBugAnalysis analyzeSuspectedSutBug(LlmClient client, LlmGenerationRequest request, OracleAssessment assessment) {
        if (client == null || request == null || assessment == null || !GenerationRepairPolicy.shouldAnalyzePossibleSourceFailure(assessment)) {
            return SourceBugAnalysis.failed("缺少疑似缺陷归因所需的运行上下文。");
        }
        try {
            SourceBugAnalysis analysis = client.analyzeSuspectedSutBug(request, assessment);
            if (analysis == null || !analysis.isAvailable()) {
                return SourceBugAnalysis.failed("大模型未返回可展示的源码缺陷归因。");
            }
            analysis.setAttempted(true);
            return analysis;
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            LOG.warn("UnitMind source bug analysis failed: " + safeMessage(ex));
            return SourceBugAnalysis.failed("源码缺陷归因未完成：" + safeMessage(ex));
        }
    }

    void configureMockitoSupport(LlmGenerationRequest request, Project project, PsiFile psiFile) {
        if (request == null)
            return;
        if (psiFile != null) {
            request.setClassSourceCode(ReadAction.compute(psiFile::getText));
            request.setSpringPropertyBindings(SpringFixtureAnalyzer.properties(MockWiringAnalyzer.sources(psiFile)));
        }
        if (project == null || psiFile == null) {
            request.setMockitoStaticMockingSupported(false);
            request.setMockitoStaticMockingSupport("缺少项目上下文，按不支持静态 Mock 处理");
            return;
        }
        try {
            ProjectTestEnvironment environment = coverageEnvironmentResolver.resolve(project, psiFile);
            applyMockitoSupport(request, MockitoStaticMockSupport.detect(environment.getRuntimeClasspath()));
        } catch (Exception ex) {
            if (ex instanceof ProcessCanceledException cancellation)
                throw cancellation;
            request.setMockitoStaticMockingSupported(false);
            request.setMockitoStaticMockingSupport("能力检测失败，按不支持静态 Mock 处理：" + safeMessage(ex));
        }
    }

    void applyMockitoSupport(LlmGenerationRequest request, MockitoStaticMockSupport support) {
        if (request == null)
            return;
        request.setMockitoStaticMockingSupported(support != null && support.isSupported());
        request.setMockitoStaticMockingSupport(support == null ? "未检测" : support.getDescription());
    }

    String shortHash(String hash) {
        return hash == null || hash.length() <= 12 ? String.valueOf(hash) : hash.substring(0, 12);
    }

    void logValidationDiagnostics(String stage, List<CompileDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty())
            return;
        int count = Math.min(12, diagnostics.size());
        for (int index = 0; index < count; index++) {
            CompileDiagnostic diagnostic = diagnostics.get(index);
            LOG.info("UnitMind validation: stage=" + stage + ", diagnosticIndex=" + index + ", code=" + safeLogValue(diagnostic.getCode()) + ", line=" + diagnostic.getLine() + ", column=" + diagnostic.getColumn() + ", repairable=" + diagnostic.isRepairable() + ", origin=" + safeLogValue(diagnostic.getSourceOrigin()) + ", message=" + safeLogValue(diagnostic.getMessage()) + ", snippet=" + safeLogValue(diagnostic.getSnippet()));
        }
    }

    String safeLogValue(String value) {
        String normalized = value == null ? "" : value.replaceAll("[\\r\\n]+", " ").strip();
        return normalized.length() <= 500 ? normalized : normalized.substring(0, 500) + "...";
    }

    boolean isCancelled(BooleanSupplier cancelled) {
        return cancelled != null && cancelled.getAsBoolean();
    }

    String targetClassName(GenerationResult result) {
        MethodModel method = result.getMethodModel();
        ProjectSymbolSnapshot snapshot = result.getSymbolSnapshot();
        if (snapshot != null && snapshot.getTargetType() != null && !snapshot.getTargetType().isBlank()) {
            return JavaBinaryName.fromSourceQualifiedName(snapshot.getTargetType(), method.getPackageName());
        }
        String sourceName = method.getPackageName() == null || method.getPackageName().isBlank() ? method.getClassName() : method.getPackageName() + "." + method.getClassName();
        return JavaBinaryName.fromSourceQualifiedName(sourceName, method.getPackageName());
    }

    /**
     * 构造发送给大模型的结构化上下文。
     */
    LlmGenerationRequest buildLlmRequest(Project project, MethodModel methodModel, List<TestScenario> scenarios, String sourceText, ProjectSymbolSnapshot symbolSnapshot) {
        LlmGenerationRequest request = new LlmGenerationRequest();
        request.setPackageName(methodModel.getPackageName());
        request.setClassName(methodModel.getClassName());
        request.setMethodName(methodModel.getMethodName());
        request.setMethodSignature(sourceAnalysisService.methodSignature(methodModel));
        request.setReturnType(methodModel.getReturnType());
        request.setAccessModifier(methodModel.getAccessModifier());
        request.setStaticMethod(methodModel.isStaticMethod());
        request.setMethodSourceCode(methodModel.getMethodBodyText() == null || methodModel.getMethodBodyText().isBlank() ? sourceText : methodModel.getMethodBodyText());
        request.setClassFields(sourceAnalysisService.classFields(methodModel));
        List<String> chainedCallReturnTypes = sourceAnalysisService.chainedCallReturnTypes(project, methodModel, symbolSnapshot);
        List<String> requestImports = sourceAnalysisService.augmentedImportsFromChainTypes(methodModel, chainedCallReturnTypes);
        List<CallContextModel> requestCallContexts = sourceAnalysisService.enrichChainCallContexts(project, methodModel, symbolSnapshot);
        request.setImports(String.join("\n", requestImports));
        request.setKnownTypes(sourceAnalysisService.knownTypes(methodModel, chainedCallReturnTypes, requestImports));
        request.setChainedCallReturnTypes(chainedCallReturnTypes);
        request.setParameters(methodModel.getParameters());
        var constraints = new ArrayList<>(methodModel.getConstraints());
        for (var minimum : methodModel.getExecutionPaths().parameterMinimums()) {
            var constraint = new com.casc.unittestagent.model.ConstraintModel();
            constraint.setParameterName(minimum.parameterName());
            constraint.setKind("RANGE");
            constraint.setExpression(minimum.parameterName() + " < " + minimum.minimum());
            constraint.setSafeExpression(minimum.parameterName() + " >= " + minimum.minimum());
            constraint.setSource(minimum.evidence());
            constraint.setConfidence(1.0);
            constraints.add(constraint);
        }
        request.setConstraints(constraints);
        request.setBranches(methodModel.getBranches());
        request.setDependencies(methodModel.getDependencies());
        request.setUsages(methodModel.getUsages());
        request.setCallContexts(requestCallContexts);
        request.setSymbolSnapshot(symbolSnapshot);
        String inputSchemaSource = ReadAction.compute(() -> {
            if (project == null)
                return sourceText;
            String ownerName = methodModel.getPackageName() == null || methodModel.getPackageName().isBlank() ? methodModel.getClassName() : methodModel.getPackageName() + "." + methodModel.getClassName();
            var owner = com.intellij.psi.JavaPsiFacade.getInstance(project).findClass(ownerName, com.intellij.psi.search.GlobalSearchScope.projectScope(project));
            var file = owner == null ? null : owner.getContainingFile();
            return file != null && !(file instanceof com.intellij.psi.PsiCompiledFile) ? file.getText() : sourceText;
        });
        List<String> preparationSources = GenerationRepairPolicy.sourceBackedArrangeSources(project, symbolSnapshot, inputSchemaSource);
        request.setVerifiedInputContracts(SourceBackedArrangeRepair.inputContracts(methodModel, preparationSources));
        request.setFixturePreparationFacts(FixturePreparationAnalyzer.describe(methodModel, preparationSources));
        var observationFacts = new ArrayList<>(methodModel.getExecutionPaths().interactionFacts());
        observationFacts.addAll(com.casc.unittestagent.coverage.BehaviorObservationAnalyzer.describe(methodModel, preparationSources));
        request.setBehaviorObservationFacts(observationFacts);
        request.setScenarios(scenarios);
        request.setExistingTestCodeSummary("");
        request.setTestFramework("JUnit5");
        // 项目 classpath 无 Mockito 时不得硬指派 Mockito：置空框架并让策略侧强制 FORBIDDEN。
        request.setMockFramework(mockitoAvailabilityOverride != null && !mockitoAvailabilityOverride ? "" : "Mockito");
        return request;
    }

    /**
     * 使用 IntelliJ 引用索引补充项目内调用点。
     * 如果索引没有结果，则保留 JavaParser 在当前文件中提取到的 usages。
     */
    GeneratedTestFile copyWithContent(GeneratedTestFile base, String content) {
        GeneratedTestFile file = new GeneratedTestFile();
        file.setPackageName(base == null ? "" : base.getPackageName());
        file.setClassName(base == null ? "" : base.getClassName());
        file.setFileName(base == null ? "" : base.getFileName());
        file.setContent(content == null ? "" : content);
        return file;
    }

    /**
     * 兜底确保测试代码不为空。
     */
    GeneratedTestFile ensureGeneratedFile(MethodModel methodModel, GeneratedTestFile file) {
        if (file == null || file.getContent() == null || file.getContent().trim().isEmpty()) {
            return minimalFallbackFile(methodModel);
        }
        return file;
    }

    /**
     * 最小测试类草稿，保证失败场景下测试代码页不空白。
     */
    GeneratedTestFile minimalFallbackFile(MethodModel methodModel) {
        String className = methodModel == null || methodModel.getClassName() == null || methodModel.getClassName().isBlank() ? "Generated" : methodModel.getClassName();
        String packageName = methodModel == null || methodModel.getPackageName() == null ? "" : methodModel.getPackageName();
        String testClassName = className + "Test";
        StringBuilder code = new StringBuilder();
        if (!packageName.isBlank()) {
            code.append("package ").append(packageName).append(";\n\n");
        }
        code.append("import org.junit.jupiter.api.Test;\n\n");
        code.append("class ").append(testClassName).append(" {\n\n");
        code.append("    @Test\n");
        code.append("    void shouldExecuteMethod() {\n");
        code.append("        // TODO: 大模型生成失败，当前为 UnitMind 规则兜底测试草稿。\n");
        code.append("    }\n");
        code.append("}\n");
        GeneratedTestFile file = new GeneratedTestFile();
        file.setPackageName(packageName);
        file.setClassName(testClassName);
        file.setFileName(testClassName + ".java");
        file.setContent(code.toString());
        return file;
    }
}
