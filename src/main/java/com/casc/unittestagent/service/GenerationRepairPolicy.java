package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.MockitoNoInteractionsContradictionGuard;
import com.casc.unittestagent.coverage.FixtureLifecycleAnalyzer;
import com.casc.unittestagent.coverage.MockWiringAnalyzer;
import com.casc.unittestagent.coverage.SpringFixtureAnalyzer;
import com.casc.unittestagent.coverage.SpringRuntimeFailureAnalyzer;
import com.casc.unittestagent.generator.SourceBackedArrangeRepair;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.CoverageStopReason;
import com.casc.unittestagent.model.FailureCategory;
import com.casc.unittestagent.model.RepairStrategy;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.ClassJUnitStopReason;
import com.casc.unittestagent.model.OracleAssessment;
import com.casc.unittestagent.model.OracleAuthority;
import com.casc.unittestagent.model.OracleDecision;
import com.casc.unittestagent.model.RuntimeRepairDisposition;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.RepairCandidateRejection;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestCaseExecution;
import com.casc.unittestagent.model.TestExecutionSummary;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.io.IOException;
import com.casc.unittestagent.service.UnitTestGenerationService.*;

/**
 * Shared repair evidence, diagnostic classification and Oracle policies; no workflow or UI ownership.
 */
final class GenerationRepairPolicy {

    private GenerationRepairPolicy() {
    }

    /**
     * 构建用户证据场景。必须满足 executableScenarios 的过滤规则（type 非 null、
     * 不以 _REASON 结尾、enabled=true），且只能追加到场景列表末尾——
     * oracleAuthorityReferenceSupported 按 index 引用 USER_REQUIREMENT:k，插入会挪动既有引用。
     */
    static TestScenario buildEvidenceScenario(String evidence, List<String> failingTests, int ordinal) {
        TestScenario scenario = new TestScenario();
        scenario.setName("user_evidence_" + ordinal);
        scenario.setDisplayNameCn("用户补充证据（Oracle 权威）");
        scenario.setMethodNameEn("userEvidence" + ordinal);
        scenario.setType("USER_EVIDENCE");
        String bounded = evidence.length() > 2000 ? evidence.substring(0, 2000) : evidence;
        scenario.setDescription(bounded);
        scenario.setExpectedAssertions(List.of(bounded + (failingTests == null || failingTests.isEmpty() ? "" : "（适用于失败测试：" + String.join("、", failingTests) + "）")));
        scenario.setOracleKind("UNKNOWN");
        scenario.setOracleEvidence("USER_REQUIREMENT");
        scenario.setOracleConfidence("HIGH");
        scenario.setEnabled(true);
        scenario.setEvidenceScopedFailingTests(failingTests);
        return scenario;
    }

    static boolean evidenceResumeAllowed(int used, CoverageConfig config) {
        return config != null && config.evidenceResumeAllowed(used);
    }

    static String unchangedStage(String currentHash, String rawModelHash, String postProcessedHash, String stabilizedHash, String normalizedHash) {
        if (currentHash.equals(rawModelHash))
            return "MODEL_OUTPUT";
        if (currentHash.equals(postProcessedHash))
            return "POST_PROCESSOR";
        if (currentHash.equals(stabilizedHash))
            return "TEST_PROTECTION";
        if (currentHash.equals(normalizedHash))
            return "NORMALIZATION";
        return "UNKNOWN";
    }

    static String previousAttemptSummary(String stage, Set<String> failingTests, Set<String> passedTests, String rejectedEdits) {
        String editable = failingTests == null || failingTests.isEmpty() ? "[]" : failingTests.toString();
        String protectedTests = passedTests == null || passedTests.isEmpty() ? "[]" : passedTests.toString();
        String editEvidence = rejectedEdits == null || rejectedEdits.isBlank() ? "" : "上轮语义修改=" + rejectedEdits + "。";
        return editEvidence + switch(stage == null ? "" : stage) {
            case "MODEL_OUTPUT" ->
                "上一轮模型在语义上原样返回 currentTestCode，活动错误仍存在。" + "这次必须实际修改失败测试 " + editable + " 或共享 fixture。";
            case "TEST_PROTECTION" ->
                "上一轮修改不属于当前模式允许的范围，已被候选稳定器恢复。" + "可编辑的失败测试=" + editable + "；必须保护的已通过测试=" + protectedTests + "。" + "这次只修改可编辑失败测试或确有必要的共享 fixture。";
            case "POST_PROCESSOR" ->
                "上一轮修改被代码后处理抵消；请使用语法结构明确、不依赖无用 import 或空生命周期方法的修复。";
            case "NORMALIZATION" ->
                "上一轮修改被反射断言规范化抵消；请保留目标异常契约并正确解包 InvocationTargetException.getCause()。";
            default ->
                "上一轮处理后测试语义未变，必须针对活动诊断采用不同修复。";
        };
    }

    static String semanticEditSummary(String currentCode, String proposedCode) {
        try {
            var current = StaticJavaParser.parse(currentCode == null ? "" : currentCode);
            var proposed = StaticJavaParser.parse(proposedCode == null ? "" : proposedCode);
            Map<String, String> before = new java.util.LinkedHashMap<>();
            Map<String, String> after = new java.util.LinkedHashMap<>();
            current.findAll(com.github.javaparser.ast.body.MethodDeclaration.class).forEach(method -> before.put(method.getSignature().asString(), method.toString()));
            proposed.findAll(com.github.javaparser.ast.body.MethodDeclaration.class).forEach(method -> after.put(method.getSignature().asString(), method.toString()));
            Set<String> names = new LinkedHashSet<>();
            names.addAll(before.keySet());
            names.addAll(after.keySet());
            List<String> edits = new ArrayList<>();
            for (String name : names) {
                String left = before.get(name);
                String right = after.get(name);
                if (java.util.Objects.equals(left, right))
                    continue;
                edits.add((left == null ? "ADDED " : right == null ? "REMOVED " : "CHANGED ") + name);
                if (edits.size() >= 8)
                    break;
            }
            return edits.isEmpty() ? "class-level/import/format-only change" : edits.toString();
        } catch (RuntimeException ignored) {
            return "unparseable candidate";
        }
    }

    static boolean isRetryableCoverageFailure(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            String message = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
            if (current instanceof java.net.SocketTimeoutException || message.contains("timeout") || message.contains("timed out") || message.contains("connection reset") || message.contains("connection refused") || message.contains("unexpected end of stream") || message.contains("llm request failed: 429") || message.contains("llm request failed: 502") || message.contains("llm request failed: 503") || message.contains("llm request failed: 504")) {
                return true;
            }
            if (current instanceof IOException && !message.contains("llm request failed: 4")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static Set<String> failingTestNames(List<RuntimeDiagnostic> diagnostics) {
        Set<String> names = new LinkedHashSet<>();
        if (diagnostics == null)
            return names;
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null || diagnostic.getTestId() == null)
                continue;
            String name = testName(diagnostic.getTestId());
            if (!name.isBlank())
                names.add(name);
        }
        return names;
    }

    static boolean hasOracleSensitiveFailure(List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null)
            return false;
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            String category = diagnostic.getCategory() == null ? "" : diagnostic.getCategory();
            if ((category.startsWith("ASSERTION_") && !"ASSERT_THROWS_WRAPPED_BY_REFLECTION".equals(category)) || category.equals("ASSERTION_FAILURE") || category.equals("MOCKITO_INVOCATION_COUNT_MISMATCH") || category.equals("MOCKITO_ARGUMENT_MISMATCH") || category.equals("MOCKITO_WANTED_BUT_NOT_INVOKED") || category.equals("MOCKITO_UNEXPECTED_INTERACTION") || category.equals(MockWiringAnalyzer.WIRING) || category.equals(MockWiringAnalyzer.INTERNAL)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Real source files only. Bytecode/member names or model explanations cannot prove a fixture edit.
     */
    static List<String> sourceBackedArrangeSources(Project project, ProjectSymbolSnapshot snapshot, String classSource) {
        return ReadAction.compute(() -> {
            Set<String> sources = new LinkedHashSet<>();
            if (classSource != null && !classSource.isBlank())
                sources.add(classSource);
            if (project == null)
                return List.copyOf(sources);
            Set<String> names = new LinkedHashSet<>();
            if (snapshot != null)
                snapshot.getTypes().forEach(type -> names.add(type.getQualifiedName()));
            try {
                var parsed = new com.github.javaparser.JavaParser(new com.github.javaparser.ParserConfiguration().setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_17)).parse(classSource == null ? "" : classSource);
                if (parsed.isSuccessful())
                    parsed.getResult().ifPresent(unit -> unit.getImports().stream().filter(item -> !item.isStatic() && !item.isAsterisk()).forEach(item -> names.add(item.getNameAsString())));
            } catch (RuntimeException ignored) {
                // An unparseable source cannot provide additional Arrange proof.
            }
            var facade = com.intellij.psi.JavaPsiFacade.getInstance(project);
            var scope = com.intellij.psi.search.GlobalSearchScope.allScope(project);
            for (String name : names.stream().filter(value -> value != null && !value.isBlank()).limit(80).toList()) {
                var type = facade.findClass(name, scope);
                var file = type == null ? null : type.getContainingFile();
                if (file != null && !(file instanceof com.intellij.psi.PsiCompiledFile))
                    sources.add(file.getText());
            }
            return List.copyOf(sources);
        });
    }

    static void configureSourceBackedArrange(LlmGenerationRequest request, SourceBackedArrangeRepair.Proof proof) {
        if (proof == null || !proof.proven())
            return;
        request.setSourceBackedArrangeEvidence(proof.evidence());
        request.setSourceBackedArrangeHelpers(new ArrayList<>(proof.sharedHelperNames()));
    }

    /**
     * A source proof authorizes a restricted input change, never a new expected business value.
     */
    static boolean applySourceBackedArrange(OracleAssessment assessment, SourceBackedArrangeRepair.Proof proof) {
        if (assessment == null || proof == null || !proof.proven() || assessment.getDisposition() != RuntimeRepairDisposition.REPAIR_TEST || assessment.getDecision() != OracleDecision.KEEP)
            return false;
        assessment.setAuthority(OracleAuthority.NONE);
        assessment.setAuthorityRef("NONE");
        for (String evidence : proof.evidence()) assessment.setEvidence(appendEvidence(assessment.getEvidence(), evidence));
        return true;
    }

    static boolean isProvenFixtureRepair(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        if (assessment == null || diagnostics == null || diagnostics.isEmpty()) {
            return false;
        }
        if (SpringFixtureAnalyzer.BINDING_FAILURE.equals(assessment.getRootCauseCategory()))
            return SpringFixtureAnalyzer.allowsPropertyRepair(diagnostics) && !hasOracleSensitiveFailure(diagnostics);
        if (MockWiringAnalyzer.WIRING.equals(assessment.getRootCauseCategory()))
            return diagnostics.stream().allMatch(d -> d != null && MockWiringAnalyzer.WIRING.equals(d.getCategory()) && !d.getMockWiringEvidence().isEmpty() && d.getMockWiringEvidence().stream().allMatch(e -> MockWiringAnalyzer.WIRING.equals(e.category()) && !e.testHash().isBlank() && !e.productionHash().isBlank() && !e.removableAssignment().isBlank()));
        if (FixtureLifecycleAnalyzer.CATEGORY.equals(assessment.getRootCauseCategory()))
            return FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(diagnostics) && !hasOracleSensitiveFailure(diagnostics);
        if (!"FIXTURE_DEPENDENCY_MISSING".equals(assessment.getRootCauseCategory()))
            return false;
        boolean proven = false;
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            if ("FIXTURE_DEPENDENCY_MISSING".equals(diagnostic.getCategory())) {
                proven = true;
                continue;
            }
            if (hasOracleSensitiveFailure(List.of(diagnostic)))
                return false;
        }
        return proven;
    }

    static void reconcileSpringAssessment(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        if (assessment == null || !SpringRuntimeFailureAnalyzer.hasSharedFailure(diagnostics))
            return;
        boolean proven = SpringFixtureAnalyzer.allowsPropertyRepair(diagnostics);
        assessment.setRootCauseCategory(proven ? SpringFixtureAnalyzer.BINDING_FAILURE : SpringRuntimeFailureAnalyzer.CATEGORY);
        assessment.setEvidence(appendEvidence(assessment.getEvidence(), "真实 Spring 初始化证据：" + SpringRuntimeFailureAnalyzer.summary(diagnostics)));
        if (proven && assessment.getDecision() == OracleDecision.KEEP) {
            assessment.setAuthority(OracleAuthority.NONE);
            assessment.setAuthorityRef("NONE");
        } else if (!proven) {
            assessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
            assessment.setEvidence(appendEvidence(assessment.getEvidence(), "尚无源码与最内层异常共同证明的属性修复范围；保留测试，不能修改业务 Oracle。"));
        }
    }

    static void reconcileWiringAssessment(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        if (assessment == null || diagnostics == null || diagnostics.isEmpty())
            return;
        var proven = diagnostics.stream().filter(d -> d != null && !d.getMockWiringEvidence().isEmpty()).toList();
        if (proven.isEmpty())
            return;
        String category = proven.stream().anyMatch(d -> MockWiringAnalyzer.INTERNAL.equals(d.getCategory())) ? MockWiringAnalyzer.INTERNAL : MockWiringAnalyzer.WIRING;
        assessment.setRootCauseCategory(category);
        assessment.setEvidence(List.of("已按当前源码与真实失败位置恢复归因；模型未证实的对象实例或空参数推断不作为根因。"));
        for (var d : proven) for (var evidence : d.getMockWiringEvidence()) assessment.setEvidence(appendEvidence(assessment.getEvidence(), "源码装配证据：" + evidence.fact()));
        if (MockWiringAnalyzer.INTERNAL.equals(category) && assessment.getDecision() == OracleDecision.KEEP) {
            assessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
            assessment.setEvidence(appendEvidence(assessment.getEvidence(), "验证了未接入的内部状态 mock，保持原 Oracle 无法修复；改变验证方式须独立契约授权，不能伪装为装配修复。"));
        } else if (MockWiringAnalyzer.WIRING.equals(category) && assessment.getDecision() == OracleDecision.KEEP) {
            assessment.setAuthority(OracleAuthority.NONE);
            assessment.setAuthorityRef("NONE");
        }
    }

    static void reconcileLifecycleAssessment(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        if (!FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(diagnostics))
            return;
        if (!FixtureLifecycleAnalyzer.CATEGORY.equals(assessment.getRootCauseCategory()))
            assessment.setEvidence(appendEvidence(assessment.getEvidence(), "已按实际 Mockito 初始化证据恢复根因分类；测试方法尚未执行。"));
        assessment.setRootCauseCategory(FixtureLifecycleAnalyzer.CATEGORY);
        if (assessment.getDecision() == OracleDecision.KEEP) {
            // A runner-authorized fixture repair does not require authority to change business expectations.
            assessment.setAuthority(OracleAuthority.NONE);
            assessment.setAuthorityRef("NONE");
        }
    }

    /**
     * 模型不得用 Fixture 缺失覆盖真实的运行失败类别。三方证据不成立时，
     * 恢复为确定性诊断器给出的类别，避免 UI 继续显示误导性分类。
     */
    static boolean normalizeUnsupportedFixtureClassification(OracleAssessment assessment, List<RuntimeDiagnostic> diagnostics) {
        if (assessment == null || !"FIXTURE_DEPENDENCY_MISSING".equals(assessment.getRootCauseCategory()) || isProvenFixtureRepair(assessment, diagnostics)) {
            return false;
        }
        String observedCategory = diagnostics == null ? "" : diagnostics.stream().filter(java.util.Objects::nonNull).map(RuntimeDiagnostic::getCategory).filter(category -> category != null && !category.isBlank() && !"FIXTURE_DEPENDENCY_MISSING".equals(category)).findFirst().orElse("");
        assessment.setRootCauseCategory(observedCategory.isBlank() ? "UNSUPPORTED_FIXTURE_CLASSIFICATION" : observedCategory);
        if (FixtureLifecycleAnalyzer.allowsSharedFixtureRepair(diagnostics)) {
            assessment.setEvidence(appendEvidence(assessment.getEvidence(), "真实证据属于 Mockito 初始化失败，已恢复初始化分类；它不要求业务路径上的 NPE 证据。"));
            return true;
        }
        assessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
        assessment.setEvidence(appendEvidence(assessment.getEvidence(), "已拒绝模型的 FIXTURE_DEPENDENCY_MISSING 分类：缺少源码构造依赖、" + "测试声明和真实 NullPointerException 三方证明；已恢复真实运行诊断类别。"));
        return true;
    }

    static boolean shouldAnalyzePossibleSourceFailure(OracleAssessment assessment) {
        if (assessment == null)
            return false;
        return assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG || "ASSERTION_EXPECTED_EXCEPTION_NOT_THROWN".equals(assessment.getRootCauseCategory());
    }

    static boolean isProvenNoInteractionsContradictionRepair(String currentCode, String proposedCode, List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty() || diagnostics.stream().filter(java.util.Objects::nonNull).anyMatch(item -> !"MOCKITO_NO_INTERACTIONS_CONTRADICTION".equals(item.getCategory()))) {
            return false;
        }
        MockitoNoInteractionsContradictionGuard.Result deterministic = MockitoNoInteractionsContradictionGuard.inspectAndRepair(currentCode, true);
        return deterministic.isChanged() && testCodeFingerprint(deterministic.getCode()).equals(testCodeFingerprint(proposedCode));
    }

    static boolean hasRuntimeCategory(List<RuntimeDiagnostic> diagnostics, String category) {
        if (diagnostics == null || category == null)
            return false;
        return diagnostics.stream().filter(java.util.Objects::nonNull).anyMatch(diagnostic -> category.equals(diagnostic.getCategory()));
    }

    /**
     * 忽略断言自定义消息和栈行号，只表示外部可观测的失败状态。
     */
    static String runtimeFailureSignature(List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty())
            return "NO_DIAGNOSTIC";
        return diagnostics.stream().filter(java.util.Objects::nonNull).map(diagnostic -> String.join("|", testName(diagnostic.getTestId()), nullToSignature(diagnostic.getCategory()), nullToSignature(diagnostic.getExceptionType()), nullToSignature(diagnostic.getExpectedValue()), nullToSignature(diagnostic.getActualValue()), nullToSignature(diagnostic.getExpectedExceptionType()), nullToSignature(diagnostic.getActualExceptionType()), nullToSignature(diagnostic.getRootCauseType()), diagnostic.isSharedContextFailure() ? nullToSignature(diagnostic.getRootCauseMessage()) : "", String.valueOf(diagnostic.getExpectedInvocationCount()), String.valueOf(diagnostic.getActualInvocationCount()), frameWithoutLine(diagnostic.getProductionFrame()), frameWithoutLine(diagnostic.getRootCauseFrame()))).sorted().reduce((left, right) -> left + "\n" + right).orElse("NO_DIAGNOSTIC");
    }

    static String nullToSignature(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    static String frameWithoutLine(String frame) {
        return nullToSignature(frame).replaceAll(":\\d+\\)?$", ")");
    }

    static Set<String> failingTestNames(TestExecutionSummary summary) {
        Set<String> names = new LinkedHashSet<>();
        if (summary == null)
            return names;
        for (TestCaseExecution test : summary.getTestCases()) {
            if (test == null || test.isSuccessful() || test.isSkipped())
                continue;
            String name = testName(test.getTestId());
            if (!name.isBlank())
                names.add(name);
        }
        if (names.isEmpty())
            names.addAll(failingTestNames(summary.getDiagnostics()));
        return names;
    }

    static Set<String> passedTestNames(TestExecutionSummary summary) {
        Set<String> names = new LinkedHashSet<>();
        if (summary == null)
            return names;
        for (TestCaseExecution test : summary.getTestCases()) {
            if (test == null || !test.isSuccessful() || test.isSkipped())
                continue;
            String name = testName(test.getTestId());
            if (!name.isBlank())
                names.add(name);
        }
        return names;
    }

    /**
     * skipped 名单：接受门禁用它守住“失败→跳过”伪修复（failed 会下降但不是修复）。
     */
    static Set<String> skippedTestNames(TestExecutionSummary summary) {
        Set<String> names = new LinkedHashSet<>();
        if (summary == null)
            return names;
        for (TestCaseExecution test : summary.getTestCases()) {
            if (test == null || !test.isSkipped())
                continue;
            String name = testName(test.getTestId());
            if (!name.isBlank())
                names.add(name);
        }
        return names;
    }

    static Set<String> methodNames(Set<String> testIds) {
        Set<String> names = new LinkedHashSet<>();
        if (testIds == null)
            return names;
        for (String id : testIds) {
            String name = testName(id);
            if (!name.isBlank())
                names.add(name);
        }
        return names;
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
        if (assessment == null)
            return CoverageStatus.NEEDS_REVIEW;
        if (assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG) {
            return CoverageStatus.SUSPECTED_SUT_BUG;
        }
        return oracleCategoryIsStructural(assessment) ? CoverageStatus.TEST_FAILED : CoverageStatus.NEEDS_REVIEW;
    }

    static CoverageStopReason coverageStopReasonForOracle(OracleAssessment assessment) {
        if (assessment == null)
            return CoverageStopReason.ORACLE_INCONCLUSIVE;
        if (assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG) {
            return CoverageStopReason.SUSPECTED_SUT_BUG;
        }
        FailureCategory category = FailureCategory.fromCode(assessment.getRootCauseCategory());
        if (category.getRepairStrategy() == RepairStrategy.DETERMINISTIC) {
            return CoverageStopReason.TEST_DESIGN_ERROR;
        }
        if (category.getRepairStrategy() == RepairStrategy.ENVIRONMENT) {
            return CoverageStopReason.RUNTIME_ENVIRONMENT_FAILURE;
        }
        return CoverageStopReason.ORACLE_INCONCLUSIVE;
    }

    static ClassJUnitStatus classStatusForOracle(OracleAssessment assessment) {
        if (assessment == null)
            return ClassJUnitStatus.NEEDS_REVIEW;
        if (assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG) {
            return ClassJUnitStatus.SUSPECTED_SUT_BUG;
        }
        return oracleCategoryIsStructural(assessment) ? ClassJUnitStatus.TEST_FAILED : ClassJUnitStatus.NEEDS_REVIEW;
    }

    static ClassJUnitStopReason classStopReasonForOracle(OracleAssessment assessment) {
        if (assessment == null)
            return ClassJUnitStopReason.ORACLE_INCONCLUSIVE;
        if (assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG) {
            return ClassJUnitStopReason.SUSPECTED_SUT_BUG;
        }
        FailureCategory category = FailureCategory.fromCode(assessment.getRootCauseCategory());
        if (category.getRepairStrategy() == RepairStrategy.DETERMINISTIC) {
            return ClassJUnitStopReason.TEST_DESIGN_ERROR;
        }
        if (category.getRepairStrategy() == RepairStrategy.ENVIRONMENT) {
            return ClassJUnitStopReason.RUNTIME_ENVIRONMENT_FAILURE;
        }
        return ClassJUnitStopReason.ORACLE_INCONCLUSIVE;
    }

    /**
     * 结构性（测试侧可修）或环境性失败：终态不占用 Oracle 待确认语义。
     */
    static boolean oracleCategoryIsStructural(OracleAssessment assessment) {
        RepairStrategy strategy = FailureCategory.fromCode(assessment.getRootCauseCategory()).getRepairStrategy();
        return strategy == RepairStrategy.DETERMINISTIC || strategy == RepairStrategy.ENVIRONMENT;
    }

    static String oracleStopMessage(OracleAssessment assessment) {
        return oracleStopMessage(assessment, List.of());
    }

    /**
     * 按 FailureCategory 元数据生成诚实的停止文案：结构错误、缺证据与环境问题不再
     * 统一显示为“Oracle 证据冲突或不足”；EVIDENCE_REQUIRED 类别附带用户可补充的信息模板。
     */
    static String oracleStopMessage(OracleAssessment assessment, List<String> failingTestNames) {
        if (assessment == null)
            return "Oracle 证据不足，已保留原失败测试。";
        FailureCategory category = FailureCategory.fromCode(assessment.getRootCauseCategory());
        String prefix;
        if (assessment.getDisposition() == RuntimeRepairDisposition.SUSPECTED_SUT_BUG) {
            prefix = "疑似生产代码缺陷，已停止自动修复并保留原失败测试。";
        } else {
            prefix = switch(category.getRepairStrategy()) {
                case EVIDENCE_REQUIRED ->
                    "缺少可授权修改 Oracle 的独立证据（" + category.getLabelCn() + "），已停止自动修复并保留原失败测试。可在下方补充证据后继续修复：" + category.formatRequiredUserInfo(failingTestNames);
                case DETERMINISTIC ->
                    "测试侧结构错误（" + category.getLabelCn() + "）：自动修复已停止，原失败测试已保留，可人工修正后重新校验。";
                case ENVIRONMENT ->
                    {
                        String info = category.getRequiredUserInfo();
                        if (category == FailureCategory.FRAMEWORK_CONTEXT_BOOTSTRAP_FAILURE)
                            yield "Spring 共享上下文初始化失败，测试正文尚未执行；请查看最内层 Caused by 和完整运行证据，" + "检查属性绑定、Bean 依赖与容器对象生命周期。已保留原测试，不能按单个业务用例失败处理。";
                        if (category == FailureCategory.RUNTIME_STATIC_INIT_FAILURE)
                            yield "被测类或依赖在静态初始化阶段失败；方法正文可能尚未执行。请检查 static 字段/代码块所需的 Bean、配置或公开初始化入口，" + "并在首次引用被测类前准备 Fixture。原失败测试已保留，不应通过修改业务断言绕过。";
                        yield "测试执行环境不可用（" + category.getLabelCn() + "）：请检查 SDK、测试依赖或项目索引后重试。" + (info.isBlank() ? "" : info);
                    }
                default ->
                    {
                        // UNCLASSIFIED 不再宣称“Oracle 证据冲突或不足”——运行时失败未归类
                        // 与 Oracle 无关，如实说明并引导补充归因信息。
                        String info = category.formatRequiredUserInfo(failingTestNames);
                        yield "运行失败未能归类（" + category.getLabelCn() + "），已停止自动修复并保留原失败测试。" + (info.isBlank() ? "" : "可补充信息辅助归因：" + info);
                    }
            };
        }
        String evidence = assessment.getEvidence().isEmpty() ? "" : " 证据：" + String.join("；", assessment.getEvidence());
        return prefix + " 分类=" + category.displayText() + "，权威来源=" + assessment.getAuthority() + "，证据引用=" + assessment.getAuthorityRef() + "。" + evidence;
    }

    static boolean oracleAuthorityReferenceSupported(LlmGenerationRequest request, OracleAssessment assessment) {
        if (assessment == null)
            return false;
        String reference = assessment.getAuthorityRef() == null ? "" : assessment.getAuthorityRef().trim();
        if (!assessment.getAuthority().permitsAutomaticOracleCorrection()) {
            return "NONE".equals(reference);
        }
        int separator = reference.lastIndexOf(':');
        if (separator <= 0 || separator == reference.length() - 1)
            return false;
        String type = reference.substring(0, separator);
        int index;
        try {
            index = Integer.parseInt(reference.substring(separator + 1));
        } catch (NumberFormatException ignored) {
            return false;
        }
        if (!assessment.getAuthority().name().equals(type) || index < 0 || request == null)
            return false;
        ProjectSymbolSnapshot snapshot = request.getSymbolSnapshot();
        return switch(assessment.getAuthority()) {
            case USER_REQUIREMENT ->
                // 用户补充证据绑定作用域：名单非空时必须与本轮失败测试有交集，否则不得授权修改本轮 Oracle。
                request.getScenarios() != null && index < request.getScenarios().size() && request.getScenarios().get(index) != null && "USER_REQUIREMENT".equalsIgnoreCase(request.getScenarios().get(index).getOracleEvidence()) && request.getScenarios().get(index).getExpectedAssertions() != null && !request.getScenarios().get(index).getExpectedAssertions().isEmpty() && evidenceScopeCoversFailingTests(request, index);
            case EXISTING_TEST ->
                snapshot != null && index < snapshot.getTestExamples().size() && !snapshot.getTestExamples().get(index).contains("Context truncated:") && !snapshot.getTestExamples().get(index).contains("Context incomplete:");
            case CONTRACT_FACT ->
                snapshot != null && index < snapshot.getContractFacts().size() && isIndependentContractFact(snapshot.getContractFacts().get(index));
            default ->
                false;
        };
    }

    static boolean isIndependentContractFact(String value) {
        String fact = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        return fact.startsWith("CONTRACT:") || fact.startsWith("REQUIREMENT:") || fact.startsWith("EXISTING_TEST_ORACLE:");
    }

    /**
     * 用户补充证据的作用域判定：evidenceScopedFailingTests 非空时，名单必须与
     * 本轮失败测试（request.failingTestIds，testName() 规范化格式）有交集。
     * 名单为空（未限定）或本轮无失败名单时不强校验。
     */
    static boolean evidenceScopeCoversFailingTests(LlmGenerationRequest request, int index) {
        if (request == null || request.getScenarios() == null || index < 0 || index >= request.getScenarios().size() || request.getScenarios().get(index) == null) {
            return true;
        }
        List<String> scoped = request.getScenarios().get(index).getEvidenceScopedFailingTests();
        if (scoped == null || scoped.isEmpty())
            return true;
        List<String> failing = request.getFailingTestIds();
        if (failing == null || failing.isEmpty())
            return true;
        return failing.stream().anyMatch(scoped::contains);
    }

    /**
     * 引用校验失败且根因是作用域不匹配时的专用降级说明；空串表示不适用。
     */
    static String evidenceScopeRejectionNote(LlmGenerationRequest request, OracleAssessment assessment) {
        if (assessment == null || assessment.getAuthority() != OracleAuthority.USER_REQUIREMENT)
            return "";
        String reference = assessment.getAuthorityRef() == null ? "" : assessment.getAuthorityRef().trim();
        int separator = reference.lastIndexOf(':');
        if (separator <= 0)
            return "";
        int index;
        try {
            index = Integer.parseInt(reference.substring(separator + 1));
        } catch (NumberFormatException ex) {
            return "";
        }
        if (request == null || request.getScenarios() == null || index < 0 || index >= request.getScenarios().size() || request.getScenarios().get(index) == null) {
            return "";
        }
        List<String> scoped = request.getScenarios().get(index).getEvidenceScopedFailingTests();
        if (scoped == null || scoped.isEmpty())
            return "";
        if (evidenceScopeCoversFailingTests(request, index))
            return "";
        return "用户补充证据的作用域（适用于失败测试：" + String.join("、", scoped) + "）不包含本轮失败测试，不得据此修改本轮 Oracle。";
    }

    static String unsafeAuthorityMessage(OracleAssessment assessment) {
        return "拒绝自动修改 Oracle：" + (assessment == null ? "NONE" : assessment.getAuthority()) + " 不是独立契约证据。当前生产实现或 runtime actual 不能用来把可能的 Bug 改写成测试期望。";
    }

    static List<String> appendEvidence(List<String> evidence, String value) {
        List<String> result = new ArrayList<>(evidence == null ? List.of() : evidence);
        if (value != null && !value.isBlank())
            result.add(value);
        return result;
    }

    static String testName(String testId) {
        String id = testId == null ? "" : testId;
        int hash = id.indexOf('#');
        if (hash >= 0)
            id = id.substring(hash + 1);
        int parenthesis = id.indexOf('(');
        if (parenthesis >= 0)
            id = id.substring(0, parenthesis);
        int bracket = id.indexOf('[');
        if (bracket >= 0)
            id = id.substring(0, bracket);
        return id.trim();
    }

    /**
     * Coverage-loop identity is based on a canonical Java AST, so whitespace-only formatting from
     * the model or post-processor cannot consume a semantic attempt or evade cycle detection.
     * Invalid candidates deliberately fall back to their raw text because the parser cannot prove
     * semantic equivalence for code that does not parse.
     */
    static String testCodeFingerprint(String code) {
        String source = code == null ? "" : code;
        try {
            return CodeFingerprint.sha256(StaticJavaParser.parse(source).toString().replace("\r\n", "\n").replace('\r', '\n'));
        } catch (RuntimeException ignored) {
            return CodeFingerprint.sha256(source);
        }
    }

    static String repeatedRuntimeMessage(String currentCode, String improvedHash, List<RuntimeDiagnostic> diagnostics, int repeatCount, boolean repairBudgetExhausted, String historicalFailure) {
        boolean unchanged = testCodeFingerprint(currentCode).equals(improvedHash);
        String headline;
        if (unchanged) {
            headline = repairBudgetExhausted ? "运行修复未修改当前测试代码，且修复预算已耗尽。" : "运行修复未修改当前测试代码，已按重复代码策略停止。";
        } else if (repairBudgetExhausted) {
            headline = "运行修复返回了已尝试过的历史测试代码，但修复预算已耗尽，未执行替代转换重试。";
        } else {
            headline = "运行修复连续回到已尝试过的历史测试代码，同一转换已尝试 " + Math.max(1, repeatCount) + " 次，已停止避免循环。";
        }
        StringBuilder message = new StringBuilder(headline);
        if (historicalFailure != null && !historicalFailure.isBlank()) {
            message.append("\n该历史候选此前失败原因：").append(historicalFailure);
        }
        if (diagnostics != null && !diagnostics.isEmpty()) {
            RuntimeDiagnostic diagnostic = diagnostics.get(0);
            message.append("\n未修复的运行错误：");
            if (!diagnostic.getTestId().isBlank())
                message.append(diagnostic.getTestId()).append(" - ");
            if (!diagnostic.getExceptionType().isBlank())
                message.append(diagnostic.getExceptionType()).append(": ");
            message.append(diagnostic.getMessage().isBlank() ? "未提供异常消息" : diagnostic.getMessage());
        } else {
            message.append("\nJUnit 未产生可用的失败诊断；请查看子进程输出或重新运行。");
        }
        return message.toString();
    }

    static String unchangedRepairMessage(String phase, String stage, String historicalFailure) {
        String kind = "Compilation".equals(phase) ? "编译" : "运行";
        String reason = switch(stage == null ? "" : stage) {
            case "MODEL_OUTPUT" ->
                "模型返回的测试代码与当前代码相同";
            case "POST_PROCESSOR" ->
                "模型曾修改代码，但修改被代码后处理抵消";
            case "TEST_PROTECTION" ->
                "模型曾修改代码，但修改不属于当前模式允许的范围，已被候选稳定器恢复";
            case "NORMALIZATION" ->
                "模型曾修改代码，但修改被规范化阶段抵消";
            default ->
                "修复处理后的测试代码未发生变化";
        };
        StringBuilder message = new StringBuilder(kind).append("修复在独立无变化重试后仍未产生新候选：").append(reason).append("。未扣减正式修复预算。");
        if (historicalFailure != null && !historicalFailure.isBlank()) {
            message.append("\n当前候选失败原因：").append(historicalFailure);
        }
        return message.toString();
    }

    static String repeatedCompileMessage(int repeatCount, boolean repairBudgetExhausted, String historicalFailure) {
        StringBuilder message = new StringBuilder(repairBudgetExhausted ? "编译修复返回了已尝试过的历史测试代码，但修复预算已耗尽，未执行替代转换重试。" : "编译修复连续回到已尝试过的历史测试代码，同一转换已尝试 " + Math.max(1, repeatCount) + " 次，已停止避免循环。");
        if (historicalFailure != null && !historicalFailure.isBlank()) {
            message.append("\n该历史候选此前失败原因：").append(historicalFailure);
        }
        return message.toString();
    }

    static String historicalFailureHint(String failure) {
        return failure == null || failure.isBlank() ? "" : "该历史候选此前失败原因：" + failure + "；";
    }

    static String compilerFailureSummary(List<CompileDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty())
            return "编译失败但没有可用诊断";
        StringBuilder summary = new StringBuilder();
        for (CompileDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            if (summary.length() > 0)
                summary.append(" | ");
            summary.append(diagnostic.getCode()).append(": ").append(diagnostic.getMessage());
            if (summary.length() >= 800)
                break;
        }
        return summary.length() == 0 ? "编译失败但没有可用诊断" : summary.toString();
    }

    static String runtimeFailureSummary(List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty())
            return "运行失败但没有可用诊断";
        StringBuilder summary = new StringBuilder();
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            if (summary.length() > 0)
                summary.append(" | ");
            if (!diagnostic.getTestId().isBlank())
                summary.append(diagnostic.getTestId()).append(": ");
            if (!diagnostic.getCategory().isBlank())
                summary.append(diagnostic.getCategory()).append(" - ");
            summary.append(diagnostic.getMessage());
            if (diagnostic.getExpectedInvocationCount() >= 0 && diagnostic.getActualInvocationCount() >= 0) {
                summary.append(" [verify expected=").append(diagnostic.getExpectedInvocationCount()).append(", actual=").append(diagnostic.getActualInvocationCount()).append(']');
            }
            if (summary.length() >= 800)
                break;
        }
        return summary.length() == 0 ? "运行失败但没有可用诊断" : summary.toString();
    }

    static RepairCandidateRejection candidateRejection(String stage, String hash, String reason, List<RuntimeDiagnostic> observed) {
        return new RepairCandidateRejection(stage, hash, reason, observed == null ? List.of() : observed.stream().filter(java.util.Objects::nonNull).map(RuntimeDiagnostic::getCategory).filter(java.util.Objects::nonNull).distinct().toList());
    }

    static String candidateRejectionFeedback(RepairCandidateRejection rejection) {
        return "候选补丁未通过安全门禁，未执行、未接纳。原运行失败分类=" + rejection.observedFailureCategories() + "；拒绝阶段=" + rejection.stage() + "；原因=" + rejection.reason() + "。请从 currentTestCode 针对原 runtimeDiagnostics 重新修复，保留断言、验证参数及次数和执行路径；不得重复该补丁。";
    }

    static OracleAssessment rejectedCandidateAssessment(List<RuntimeDiagnostic> observed, String feedback) {
        var assessment = new OracleAssessment();
        assessment.setDisposition(RuntimeRepairDisposition.INCONCLUSIVE);
        assessment.setDecision(OracleDecision.KEEP);
        assessment.setAuthority(OracleAuthority.NONE);
        assessment.setAuthorityRef("NONE");
        assessment.setRootCauseCategory(observed == null ? "TEST_RUNTIME_FAILURE" : observed.stream().filter(java.util.Objects::nonNull).map(RuntimeDiagnostic::getCategory).filter(category -> category != null && !category.isBlank()).findFirst().orElse("TEST_RUNTIME_FAILURE"));
        assessment.setEvidence(List.of(feedback));
        return assessment;
    }

    static Set<String> rememberRuntimeDiagnostics(List<RuntimeDiagnostic> history, List<RuntimeDiagnostic> diagnostics) {
        history.clear();
        if (diagnostics == null)
            return Set.of();
        Set<String> seen = new LinkedHashSet<>();
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            String key = diagnostic.getTestId() + "|" + diagnostic.getExceptionType() + "|" + diagnostic.getExpectedValue() + "|" + diagnostic.getActualValue() + "|" + diagnostic.getExpectedExceptionType() + "|" + diagnostic.getActualExceptionType() + "|" + diagnostic.getRootCauseType() + "|" + diagnostic.getExpectedInvocationCount() + "|" + diagnostic.getActualInvocationCount() + "|" + diagnostic.getSourceLine() + "|" + diagnostic.getMessage();
            // 一次 JUnit 执行的多个失败都是当前候选的活动事实。
            // 旧实现只保留与第一个失败同根的诊断，会把独立 Oracle 错误静默丢掉；
            // 现在按执行顺序保留最多 4 个去重失败，并由方法级补丁分别处理。
            if (seen.add(key))
                history.add(diagnostic);
            if (history.size() >= 4)
                break;
        }
        diagnostics.stream().filter(java.util.Objects::nonNull).filter(d -> d.isSharedContextFailure() && !d.isContextFailureSecondary()).filter(d -> !history.contains(d)).forEach(history::add);
        return failingTestNames(history);
    }

    /**
     * 一次模型请求只处理一个失败测试。优先处理有确定性、不需要改 Oracle 的
     * Mockito/反射/fixture 错误，避免另一个契约不足的失败终止整批修复。
     */
    static List<RuntimeDiagnostic> focusRuntimeDiagnostics(List<RuntimeDiagnostic> diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty())
            return List.of();
        SpringRuntimeFailureAnalyzer.enrich(diagnostics);
        var primaryContext = diagnostics.stream().filter(java.util.Objects::nonNull).filter(d -> d.isSharedContextFailure() && !d.isContextFailureSecondary()).findFirst();
        if (primaryContext.isPresent())
            return List.of(primaryContext.get());
        Map<String, List<RuntimeDiagnostic>> byTest = new java.util.LinkedHashMap<>();
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            if (diagnostic == null)
                continue;
            String test = testName(diagnostic.getTestId());
            if (test.isBlank())
                test = diagnostic.getTestId();
            byTest.computeIfAbsent(test == null ? "" : test, ignored -> new ArrayList<>()).add(diagnostic);
        }
        return byTest.values().stream().min(java.util.Comparator.comparingInt(GenerationRepairPolicy::diagnosticGroupPriority)).map(ArrayList::new).orElseGet(ArrayList::new);
    }

    static int diagnosticGroupPriority(List<RuntimeDiagnostic> diagnostics) {
        int priority = 3;
        for (RuntimeDiagnostic diagnostic : diagnostics) {
            String category = diagnostic == null || diagnostic.getCategory() == null ? "" : diagnostic.getCategory();
            if (java.util.Set.of("MOCKITO_NO_INTERACTIONS_CONTRADICTION", "MOCKITO_MISSING_METHOD_INVOCATION", "MOCKITO_VOID_STUB_MISUSE", "MOCKITO_WRONG_RETURN_TYPE", "MOCKITO_INVALID_MATCHER_USAGE", "MOCKITO_FIXTURE_INITIALIZATION_FAILURE", "ASSERT_THROWS_WRAPPED_BY_REFLECTION", "FIXTURE_DEPENDENCY_MISSING").contains(category)) {
                priority = Math.min(priority, 0);
            } else if (!hasOracleSensitiveFailure(List.of(diagnostic))) {
                priority = Math.min(priority, 1);
            } else {
                priority = Math.min(priority, 2);
            }
        }
        return priority;
    }

    static String runtimeRootKey(RuntimeDiagnostic diagnostic) {
        if (diagnostic == null)
            return "";
        String category = diagnostic.getCategory() == null ? "" : diagnostic.getCategory();
        String key = category + "|" + diagnostic.getExceptionType() + "|" + diagnostic.getRootCauseType();
        // Assertion and verification failures commonly share the same exception class while having
        // unrelated contracts. Retain their message in the grouping key; fixture/precondition
        // failures instead group by root type so one broken shared setup can be repaired together.
        if (category.isBlank() || category.startsWith("ASSERT") || category.startsWith("MOCKITO_")) {
            key += "|" + diagnostic.getMessage();
        }
        return key.strip();
    }
}
