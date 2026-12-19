package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageConfigManager;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmConfigManager;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.WorkflowBudget;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.casc.unittestagent.writer.TestFileWriter;
import com.casc.unittestagent.writer.TestWriteMode;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.IdeaTestUtil;
import com.intellij.testFramework.LightProjectDescriptor;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.util.PathUtil;

import java.io.File;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Real JVM proofs for independent execution, guarded repair and the final merged-file gate. */
public class RuntimeWriteGateIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private java.nio.file.Path testRoot;
    private static final String SOURCE = """
            package sample;
            public class Subject {
                public String normalize(String text) {
                    if (text.isEmpty()) return "empty";
                    return text.trim();
                }
            }
            """;
    private static final String PASSING = """
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class SubjectTest {
                @Test void trims() {
                    String input = " ok ";
                    String actual = new Subject().normalize(input);
                    assertEquals("ok", actual);
                    assertTrue(java.lang.management.ManagementFactory.getRuntimeMXBean()
                        .getInputArguments().stream().noneMatch(arg -> arg.contains("jacoco")));
                }
            }
            """;
    /** This fixture is deliberately executed both with and without the coverage agent. */
    private static final String MEASURABLE_PASSING = """
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class SubjectTest {
                @Test void trims() {
                    String input = " ok ";
                    String actual = new Subject().normalize(input);
                    assertEquals("ok", actual);
                }
            }
            """;
    private static final LightProjectDescriptor REAL_JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() {
            return JavaSdk.getInstance().createJdk("RuntimeWriteGateJdk", System.getProperty("java.home"), false);
        }
    };

    @Override protected LightProjectDescriptor getProjectDescriptor() { return REAL_JDK; }

    @Override protected void setUp() throws Exception {
        super.setUp();
        IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_17, getTestRootDisposable());
        Set<String> paths = new HashSet<>();
        for (Class<?> type : List.of(org.junit.jupiter.api.Test.class, org.junit.jupiter.api.Assertions.class,
                org.junit.platform.console.ConsoleLauncher.class, org.opentest4j.AssertionFailedError.class)) {
            String path = PathUtil.getJarPathForClass(type);
            if (path != null && paths.add(path)) {
                File jar = new File(path);
                PsiTestUtil.addLibrary(getTestRootDisposable(), getModule(), "runtime-gate-" + paths.size(),
                        jar.getParent(), jar.getName());
            }
        }
        LlmConfig llm = new LlmConfig();
        llm.setEnabled(false);
        LlmConfigManager.save(llm, null);
        CoverageConfig config = new CoverageConfig();
        config.setLineThreshold(1);
        config.setBranchThreshold(1);
        config.setMaxRounds(30);
        config.setMaxRepairRounds(3);
        CoverageConfigManager.save(config);
    }

    public void testRuntimePassNeedsNeitherCoverageNorClassModelNorJacocoAgent() throws Exception {
        PsiFile source = source();
        UnitTestGenerationService service = service(config -> {
            throw new AssertionError("coverage exploration must not run");
        });
        GenerationResult result = execute(service, source, candidate(PASSING), PASSING, false, () -> false);
        assertPassed(result, PASSING, source);
        assertEquals(CoverageStatus.NOT_RUN, result.getCoverageReport().getStatus());
        assertEquals(1, result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
    }
    public void testStaticInitializationRepairKeepsSharedSetupEvenWhenModelRequestsMethodScope() throws Exception {
        String holderSource="""
                package sample;
                public class Holder {
                    private static boolean ready;
                    public static void setReady(boolean value) { ready=value; }
                    public static int requireReady() { if(!ready)throw new NullPointerException("fixture not ready"); return 1; }
                }
                """;
        String sourceCode="package sample; public class Subject { private static final int CHECK=Holder.requireReady(); public String normalize(String text){return text.trim();} }";
        testRoot=Files.createTempDirectory("unitmind-static-initialization-");
        var sourceRoot=Files.createDirectories(testRoot.resolve("src/main/java/sample"));
        Files.writeString(sourceRoot.resolve("Holder.java"),holderSource);
        Files.writeString(sourceRoot.resolve("Subject.java"),sourceCode);
        var root=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourceRoot.getParent());
        PsiTestUtil.addSourceRoot(getModule(),root);
        PsiFile source=com.intellij.psi.PsiManager.getInstance(getProject()).findFile(root.findFileByRelativePath("sample/Subject.java"));
        String code=MEASURABLE_PASSING;
        String fixed=code.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeAll static void initialize(){ Holder.setReady(true); }");
        var llm=new LlmConfig();llm.setEnabled(true);LlmConfigManager.save(llm,null);
        AtomicInteger calls=new AtomicInteger();
        var service=service(config->new LlmClient(){
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request){throw new AssertionError();}
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request){
                calls.incrementAndGet();
                assertTrue(request.getUserInstruction().contains("SHARED_FIXTURE"));
                var response=new LlmGenerationResponse();response.setTestCode(fixed);
                response.setRepairScope("METHOD_ONLY");response.setRepairDisposition("REPAIR_TEST");
                response.setDiagnosisRootCauseCategory("RUNTIME_STATIC_INIT_FAILURE");
                response.setOracleDecision("KEEP");response.setOracleAuthority("NONE");response.setOracleAuthorityRef("NONE");
                return response;
            }
        });
        var planned=candidate(code);planned.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(sourceCode,"normalize"));
        var result=execute(service,source,planned,code,false,()->false);
        assertPassed(result,result.getGeneratedTestFile().getContent(),source);
        assertEquals(1,calls.get());
        assertEquals(ClassJUnitRepairScope.SHARED_FIXTURE,result.getRuntimeValidationReport().getAttempts().get(0).getRepairScope());
        assertTrue(result.getGeneratedTestFile().getContent().contains("Holder.setReady(true)"));
    }

    public void testCoverageMeasurementIsPublishedWhileLoopIsStillRunning() throws Exception {
        PsiFile source = source();
        String code = "package sample; class SubjectTest { @org.junit.jupiter.api.Test void trims() {"
                + "org.junit.jupiter.api.Assertions.assertEquals(\"ok\", new Subject().normalize(\" ok \")); } }";
        GenerationResult candidate = candidate(code);
        candidate.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        var frames = new java.util.concurrent.CopyOnWriteArrayList<CoverageReport>();
        ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> new UnitTestGenerationService().runCoverageLoop(getProject(), source, candidate, code, () -> false,
                        (text, fraction) -> frames.add(candidate.getCoverageReport().snapshotForDisplay())),
                new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
        var live = frames.stream().filter(frame -> frame.getStatus() == CoverageStatus.RUNNING
                && frame.getGenerated().isAvailable()).findFirst();
        assertTrue(candidate.getCoverageReport().getMessage(), live.isPresent());
        assertTrue(live.get().getGenerated().getExecution().isFullySuccessful());
        assertTrue(live.get().getGenerated().getLine().getCovered() > 0);
        assertEquals(.5d, live.get().getGenerated().getBranch().getRate(), .0001d);
        assertFalse(CoverageStatus.RUNNING == candidate.getCoverageReport().getStatus());
        assertEquals(CoverageStatus.RUNNING, live.get().getStatus());
    }

    public void testCoverageRequestLimitStopsBeforeSendingAndKeepsMeasurement() throws Exception {
        assertMethodCoverageStop(false);
    }

    public void testTerminalModelFailurePreservesMeasurementWithDistinctReason() throws Exception {
        assertMethodCoverageStop(true);
    }

    private void assertMethodCoverageStop(boolean terminalModelFailure) throws Exception {
        var source = source();
        var baseline = candidate(MEASURABLE_PASSING);
        baseline.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        var model = new LlmConfig();
        model.setEnabled(true);
        model.setWorkflowMaxModelRequests(terminalModelFailure ? 1 : 0);
        var service = service(ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("Expected only coverage requests");
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                WorkflowBudget.current().modelRequest();
                WorkflowBudget.current().stopForModelFailure("模型服务返回 401");
                throw new AssertionError("The workflow should have stopped");
            }
        }).withLlmConfig(model).withCoverageConfig(new CoverageConfig());
        var workflow = new UnitTestWorkflowService(service);
        var result = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> workflow.improveCoverage(getProject(), source, baseline, MEASURABLE_PASSING, () -> false,
                        CoverageProgressListener.NONE, List.of()), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), CoverageStatus.BELOW_THRESHOLD, report.getStatus());
        assertEquals(terminalModelFailure ? CoverageStopReason.MODEL_ERROR : CoverageStopReason.WORKFLOW_BUDGET_EXHAUSTED,
                report.getStopReason());
        assertEquals(terminalModelFailure ? 1 : 0, report.getModelRequests());
        assertEquals(result.getWorkflowReport().getModelRequests(), report.getModelRequests());
        assertTrue(report.getMessage(), report.getMessage().contains(terminalModelFailure ? "401" : "请求总额度"));
        assertEquals(MEASURABLE_PASSING, result.getGeneratedTestFile().getContent());
        assertTrue(report.getGenerated().getExecution().isFullySuccessful());
        assertEquals(1, report.getGenerated().getBranch().getCovered());
        assertEquals(1, report.getGenerated().getBranch().getMissed());
    }

    public void testExhaustedOptionalDiagnosisKeepsTheFailingSupplementAndItsEvidence() throws Exception {
        var source = source();
        var baseline = candidate(MEASURABLE_PASSING);
        baseline.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        baseline.getScenarios().add(GenerationRepairPolicy.buildEvidenceScenario("空串应返回 missing", List.of(), 1));
        var model = new LlmConfig();
        model.setEnabled(true);
        model.setWorkflowMaxModelRequests(2);
        var service = service(ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("Expected only coverage requests");
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                WorkflowBudget.current().modelRequest();
                var response = new LlmGenerationResponse();
                if (request.getRuntimeDiagnostics().isEmpty()) {
                    response.setAdditionalMethods(List.of("@Test void empty() { assertEquals(\"missing\", new Subject().normalize(\"\")); }"));
                } else {
                    response.setDiagnosisRootCauseCategory("POTENTIAL_SUT_BUG");
                    response.setDiagnosisEvidence(List.of("空串不符合给定要求"));
                    response.setOracleDecision("KEEP");
                    response.setOracleAuthority("USER_REQUIREMENT");
                    response.setOracleAuthorityRef("USER_REQUIREMENT:0");
                    response.setRepairDisposition("SUSPECTED_SUT_BUG");
                }
                return response;
            }
        }).withLlmConfig(model).withCoverageConfig(new CoverageConfig());
        var workflow = new UnitTestWorkflowService(service);
        var result = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> workflow.improveCoverage(getProject(), source, baseline, MEASURABLE_PASSING, () -> false,
                        CoverageProgressListener.NONE, List.of()), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), CoverageStatus.SUSPECTED_SUT_BUG, report.getStatus());
        assertEquals(CoverageStopReason.SUSPECTED_SUT_BUG, report.getStopReason());
        assertEquals(2, report.getModelRequests());
        assertTrue(report.getSourceBugAnalysis().getError().contains("请求总额度"));
        assertEquals(1, report.getGenerated().getExecution().getFailed());
        String failedCode = result.getGeneratedTestFile().getContent();
        assertTrue(failedCode.contains("void empty()"));
        assertTrue(report.getCandidateEvidence().matches(CodeFingerprint.sha256(failedCode), CodeFingerprint.sha256(SOURCE)));
    }

    public void testUserCancellationStillPropagatesToIdeDuringCoverage() throws Exception {
        var source = source();
        var baseline = candidate(MEASURABLE_PASSING);
        baseline.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        var workflow = new UnitTestWorkflowService(new UnitTestGenerationService());
        ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            try {
                workflow.improveCoverage(getProject(), source, baseline, MEASURABLE_PASSING, () -> false,
                        (text, fraction) -> {
                            if (baseline.getCoverageReport().getPhase() == CoveragePhase.COMPILING) throw new ProcessCanceledException();
                        }, List.of());
                fail("User cancellation must propagate to the IDE task");
            } catch (ProcessCanceledException expected) {
                assertFalse(expected instanceof WorkflowBudget.Exceeded);
                assertEquals(CoverageStatus.CANCELLED, baseline.getCoverageReport().getStatus());
                assertEquals(CoverageStopReason.CANCELLED, baseline.getCoverageReport().getStopReason());
                assertTrue(baseline.getWorkflowReport().getStopReason().isBlank());
            }
        }, new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }

    public void testEmptyCoverageAdditionsTryDistinctGapsAndKeepMeasuredBaseline() throws Exception {
        String production = """
                package sample;
                public class Subject {
                    public String normalize(String text) {
                        if (text == null) return "missing";
                        if (text.isEmpty()) return "empty";
                        return text.trim();
                    }
                }
                """;
        var source = myFixture.addFileToProject("sample/Subject.java", production);
        var baseline = candidate(MEASURABLE_PASSING);
        baseline.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(production, "normalize"));
        var primaryLines = new java.util.ArrayList<Integer>();
        var model = new LlmConfig();
        model.setEnabled(true);
        var config = new CoverageConfig();
        config.setMaxRounds(2);
        var service = service(ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("Expected a coverage request");
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                var primary = com.casc.unittestagent.coverage.CoverageLoopPolicy.focusedGaps(request.getCoverageReport(), 1).get(0);
                assertEquals(CoverageGap.Kind.BRANCH, primary.getKind());
                primaryLines.add(primary.getLineNumber());
                var response = new LlmGenerationResponse();
                response.setAdditionalMethods(List.of());
                return response;
            }
        }).withLlmConfig(model).withCoverageConfig(config);
        var candidateCompilations = new AtomicInteger();
        var result = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> service.runCoverageLoop(getProject(), source, baseline, MEASURABLE_PASSING, () -> false, (text, fraction) -> {
                    if (baseline.getCoverageReport().getPhase() == CoveragePhase.COMPILING) candidateCompilations.incrementAndGet();
                }), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);

        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), CoverageStopReason.NO_PROGRESS, report.getStopReason());
        assertEquals(2, primaryLines.size());
        assertEquals(2, new HashSet<>(primaryLines).size());
        assertEquals(1, candidateCompilations.get());
        assertEquals(0, report.getExplorationRounds());
        assertEquals(1, report.getAcceptedCandidates());
        assertEquals(MEASURABLE_PASSING, result.getGeneratedTestFile().getContent());
        assertTrue(report.getGenerated().getExecution().isFullySuccessful());
        assertEquals(2, report.getGenerated().getBranch().getCovered());
        assertEquals(2, report.getGenerated().getBranch().getMissed());
    }

    public void testLegacyCoverageResponseCannotRebindPassingAssertion() throws Exception {
        assertCoveragePreservesPassingBaseline(false);
    }

    public void testCompileRepairOfNewCoverageTestCannotChangePassingBaseline() throws Exception {
        assertCoveragePreservesPassingBaseline(true);
    }

    private void assertCoveragePreservesPassingBaseline(boolean needsCompileRepair) throws Exception {
        var source = source();
        var baseline = candidate(MEASURABLE_PASSING);
        baseline.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        String addition = "@Test void empty() { assertEquals(\"empty\", new Subject().normalize(\"\")); }";
        String prefix = MEASURABLE_PASSING.substring(0, MEASURABLE_PASSING.lastIndexOf('}'));
        var calls = new AtomicInteger();
        var model = new LlmConfig();
        model.setEnabled(true);
        var config = new CoverageConfig();
        config.setMaxRounds(1);
        config.setMaxRepairRounds(1);
        var service = service(ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("Expected coverage exploration or compilation repair");
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                var response = new LlmGenerationResponse();
                int call = calls.incrementAndGet();
                if (!needsCompileRepair) {
                    response.setTestCode(prefix + addition + "\nprivate static void assertEquals(String a, String b) {}\n}");
                } else if (call == 1) {
                    response.setAdditionalMethods(List.of(addition.replace("normalize(\"\")", "normalize(undefinedInput)")));
                } else {
                    response.setTestCode(prefix.replace("assertEquals(\"ok\", actual)", "assertNotNull(actual)") + addition + "\n}");
                }
                return response;
            }
        }).withLlmConfig(model).withCoverageConfig(config);
        var result = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> service.runCoverageLoop(getProject(), source, baseline, MEASURABLE_PASSING, () -> false,
                        CoverageProgressListener.NONE), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), needsCompileRepair ? 2 : 1, calls.get());
        assertEquals(report.getMessage(), CoverageStopReason.NO_PROGRESS, report.getStopReason());
        assertEquals(1, report.getCandidateRejections().size());
        assertEquals(MEASURABLE_PASSING, result.getGeneratedTestFile().getContent());
        assertTrue(report.getGenerated().getExecution().isFullySuccessful());
        assertEquals(1, report.getGenerated().getBranch().getCovered());
    }
    public void testStableMeasurementReusesExactJUnitProofAndExecutesOnlyOneExtraJvm() throws Exception {
        var source = source(); var marker = Files.createTempFile("unitmind-measure-runs-", ".txt");
        String code = "package sample; class SubjectTest { @org.junit.jupiter.api.Test void trims() throws Exception {"
                + "java.nio.file.Files.writeString(java.nio.file.Path.of(" + org.json.JSONObject.quote(marker.toString())
                + "),\"run\\n\",java.nio.file.StandardOpenOption.APPEND);"
                + "org.junit.jupiter.api.Assertions.assertEquals(\"ok\",new Subject().normalize(\" ok \")); } }";
        var service = service(config -> { throw new AssertionError("Measurement cannot call a model"); });
        var planned = candidate(code); planned.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE,"normalize"));
        var passing = execute(service,source,planned,code,false,()->false);
        assertPassed(passing,code,source); assertEquals(1,Files.readAllLines(marker).size());
        var measured = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> CandidateMeasurementService.measure(service,new CoverageConfig(),getProject(),source,passing,()->false,CoverageProgressListener.NONE),
                new EmptyProgressIndicator())).get(90,TimeUnit.SECONDS);
        assertEquals(2,Files.readAllLines(marker).size());
        assertEquals(measured.getCoverageReport().getMessage(),CoverageStatus.BELOW_THRESHOLD,measured.getCoverageReport().getStatus());
        assertEquals(.5d,measured.getCoverageReport().getGenerated().getBranch().getRate(),.0001d);
        assertTrue(measured.getFinalTestFileReport().getClassCoverage().isAvailable());
        assertEquals("SELECTED_BUSINESS_CLASS",measured.getFinalTestFileReport().getClassCoverage().getMeasurementScope());
        assertEquals(code,measured.getGeneratedTestFile().getContent());
        assertEquals(CoverageStatus.NOT_RUN,passing.getCoverageReport().getStatus());
    }

    public void testChangedBuildConfigurationCannotReusePassingRuntimeEvidence() throws Exception {
        PsiFile source = source();
        var result = execute(service(config -> { throw new AssertionError("no model expected"); }),
                source, candidate(PASSING), PASSING, false, () -> false);
        assertPassed(result, PASSING, source);
        var evidence = result.getRuntimeValidationReport().getCandidateEvidence();
        assertNotNull(evidence);
        assertTrue(com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(getProject(), evidence));
        var writer = new TestFileWriter();
        var prepared = writer.prepare(getProject(), source, result.getGeneratedTestFile(), PASSING, TestWriteMode.CREATE_NEW, "normalize");
        Files.writeString(testRoot.resolve("pom.xml"), "<project/>");
        assertFalse(com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(getProject(), evidence));
        try {
            writer.commit(getProject(), prepared, result.getValidationResult(), result.getRuntimeValidationReport(), false);
            fail("changed build configuration must invalidate passing evidence");
        } catch (IllegalStateException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("证据")); }
        assertFalse(prepared.getTargetFile().exists());
    }

    public void testChangedModuleLanguageLevelInvalidatesPassingRuntimeEvidence() throws Exception {
        PsiFile source = source();
        var result = execute(service(config -> { throw new AssertionError("no model expected"); }),
                source, candidate(PASSING), PASSING, false, () -> false);
        assertPassed(result, PASSING, source);
        var evidence = result.getRuntimeValidationReport().getCandidateEvidence();
        assertTrue(com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(getProject(), evidence));
        IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_11, getTestRootDisposable());
        assertFalse(com.casc.unittestagent.coverage.CandidateEvidenceFactory.isCurrent(getProject(), evidence));
    }

    public void testUndiscoveredPrivateMethodCannotBorrowAnotherTestsPassingGate() throws Exception {
        PsiFile source = source();
        String code = PASSING.replace("class SubjectTest {", "class SubjectTest { @Test private void neverDiscovered() { fail(); }");
        var result = execute(service(config -> { throw new AssertionError("must not call model"); }),
                source, candidate(code), code, false, () -> false);
        assertEquals(ClassJUnitStatus.TEST_FAILED, result.getRuntimeValidationReport().getStatus());
        assertTrue(result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().stream()
                .anyMatch(d -> "JUnitUndiscoveredTests".equals(d.getExceptionType())));
        assertTrue(result.getRuntimeValidationReport().getFinalExecution().getEvidenceFailures().stream()
                .anyMatch(message -> message.contains("neverDiscovered")));
        assertFalse(result.getRuntimeValidationReport().isPassedFor(CodeFingerprint.sha256(code), CodeFingerprint.sha256(source.getText())));
    }

    public void testRuntimeFailureRepairsArrangeThenRunsFullRegression() throws Exception {
        verifyRepairEvidence(false);
    }

    public void testIncompleteRepairExecutionEvidenceCannotReplaceOriginalFailureOrTriggerMoreRepairs() throws Exception {
        verifyRepairEvidence(true);
    }

    private void verifyRepairEvidence(boolean incompleteEvidence) throws Exception {
        PsiFile source = source();
        String broken = MEASURABLE_PASSING.replace("String input = \" ok \";", "String input = null;");
        AtomicInteger repairs = new AtomicInteger();
        LlmConfig llm = new LlmConfig();
        llm.setEnabled(true);
        LlmConfigManager.save(llm, null);
        LlmClient stub = new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("initial generation is not needed");
            }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                repairs.incrementAndGet();
                assertFalse(request.getRuntimeDiagnostics().isEmpty());
                LlmGenerationResponse response = new LlmGenerationResponse();
                response.setRepairScope("METHOD_ONLY");
                response.setRepairDisposition("REPAIR_TEST");
                response.setDiagnosisRootCauseCategory("NULL_FIXTURE_FAILURE");
                response.setDiagnosisEvidence(List.of("Arrange passed null to text.trim()"));
                response.setOracleDecision("KEEP");
                response.setOracleAuthority("NONE");
                response.setOracleAuthorityRef("NONE");
                response.setTestCode(MEASURABLE_PASSING);
                return response;
            }
        };
        UnitTestGenerationService service = service(config -> stub);
        if (incompleteEvidence) {
            var contextField = UnitTestGenerationService.class.getDeclaredField("support"); contextField.setAccessible(true);
        var field = GenerationSupport.class.getDeclaredField("coverageExecutor"); field.setAccessible(true);
            field.set(contextField.get(service), new com.casc.unittestagent.coverage.JacocoCoverageExecutor() {
                @Override public com.casc.unittestagent.coverage.CoverageRunResult executeTestsOnly(
                        com.casc.unittestagent.coverage.CompiledTestArtifact artifact,
                        CoverageConfig config, BooleanSupplier cancelled) {
                    var run = super.executeTestsOnly(artifact, config, cancelled);
                    // The repaired candidate really passes, but its execution record is lost.
                    if (run.getSnapshot().getExecution().isFullySuccessful()) run.getSnapshot().getExecution().getTestCases().clear();
                    return run;
                }
            });
        }
        var planned = candidate(broken);
        planned.setMethodModel(new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(SOURCE, "normalize"));
        GenerationResult repaired = execute(service, source, planned, broken, false, () -> false);
        if (incompleteEvidence) {
            assertEquals(ClassJUnitStatus.TEST_FAILED, repaired.getRuntimeValidationReport().getStatus());
            assertEquals(broken, repaired.getGeneratedTestFile().getContent()); assertEquals(1, repairs.get());
            var attempt = repaired.getRuntimeValidationReport().getAttempts().get(0);
            assertFalse(attempt.isAccepted()); assertEquals(0, attempt.getExecution().getExitCode());
            assertFalse(attempt.getExecution().isFullySuccessful());
            assertTrue(attempt.getRejectionReason().contains("缺少完整运行证据"));
            return;
        }
        String repairedCode = repaired.getGeneratedTestFile().getContent();
        assertPassed(repaired, repairedCode, source);
        assertFalse(repaired.getRuntimeValidationReport().getInitialExecution().isSuccessful());
        assertEquals(1, repairs.get());
        GenerationResult regression = execute(service, source, candidate(repairedCode), repairedCode, true, () -> false);
        regression.getRuntimeValidationReport().includeRepairHistory(repaired.getRuntimeValidationReport());
        assertPassed(regression, repairedCode, source);
        assertEquals(1, regression.getRuntimeValidationReport().getRuntimeRepairRounds());
        assertFalse(regression.getRuntimeValidationReport().getInitialExecution().isSuccessful());
        assertEquals("final regression must never rewrite code", repairedCode,
                regression.getGeneratedTestFile().getContent());
        assertEquals(1, repairs.get());
        GenerationResult measured = repaired;
        for (int repeat = 0; repeat < 2; repeat++) {
            GenerationResult selected = measured;
            measured = ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                    () -> CandidateMeasurementService.measure(service, new CoverageConfig(), getProject(), source, selected,
                            () -> false, CoverageProgressListener.NONE), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
            assertPassed(measured, repairedCode, source);
            assertTrue(measured.getCoverageReport().getMessage(), measured.getCoverageReport().getGenerated().isAvailable());
            assertEquals(1, measured.getRuntimeValidationReport().getRuntimeRepairRounds());
            assertEquals(repaired.getRuntimeValidationReport().getAttempts().size(), measured.getRuntimeValidationReport().getAttempts().size());
            assertFalse(measured.getRuntimeValidationReport().getInitialExecution().isSuccessful());
            assertEquals(ClassJUnitStopReason.REPAIRED, measured.getRuntimeValidationReport().getStopReason());
            assertEquals(1, repairs.get());
        }
    }

    public void testPassingCandidateCannotAuthorizeFailingMergedClass() throws Exception {
        assertMergedGate("""
                package sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest {
                    @Test void existingFailure() { assertEquals("wrong", new Subject().normalize("x")); }
                }
                """, false);
    }

    public void testMergedSetupFailureIsNotAutomaticallyRewritten() throws Exception {
        assertMergedGate("""
                package sample;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.BeforeEach;
                class SubjectTest {
                    @BeforeEach void existingSetup() { throw new IllegalStateException("existing setup"); }
                    @Test void existingTest() { }
                }
                """, false);
    }

    public void testPassingMergedClassExecutesExistingAndGeneratedTestsBeforeCommit() throws Exception {
        assertMergedGate("""
                package sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest {
                    @Test void existingTest() { assertEquals("empty", new Subject().normalize("")); }
                }
                """, true);
    }

    public void testFirstValidatedWriteCanCreateItsPackageDirectory() throws Exception {
        var source = source();
        var tests = Files.createDirectories(testRoot.resolve("src/test/java"));
        PsiTestUtil.addSourceRoot(getModule(), com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(tests), true);
        var generated = candidate(PASSING);
        var writer = new TestFileWriter();
        var prepared = writer.prepare(getProject(), source, generated.getGeneratedTestFile(), PASSING,
                TestWriteMode.APPEND_TO_EXISTING, "normalize");
        assertFalse(prepared.getTargetFile().exists());
        assertTrue(prepared.getTargetFile().toPath().startsWith(tests));
        assertFalse(prepared.getTargetFile().getParentFile().exists());
        var verified = execute(new UnitTestGenerationService(), source, candidate(prepared.getContent()),
                prepared.getContent(), true, () -> false);
        assertPassed(verified, prepared.getContent(), source);
        writer.commit(getProject(), prepared, verified.getValidationResult(), verified.getRuntimeValidationReport(), false);
        assertEquals(prepared.getContent(), Files.readString(prepared.getTargetFile().toPath()));
    }

    public void testEmptyAndAllSkippedCandidatesNeverPassRuntimeGate() throws Exception {
        PsiFile source = source();
        UnitTestGenerationService service = new UnitTestGenerationService();
        for (String code : List.of("package sample; class SubjectTest {}",
                PASSING.replace("@Test void trims()", "@org.junit.jupiter.api.Disabled @Test void trims()"),
                PASSING.replace("@Test void trims()", "@org.junit.jupiter.api.Disabled @Test void skipped() {} @Test void trims()"))) {
            GenerationResult result = execute(service, source, candidate(code), code, true, () -> false);
            assertFalse(result.getRuntimeValidationReport().isPassedFor(
                    CodeFingerprint.sha256(code), CodeFingerprint.sha256(source.getText())));
            assertTrue(result.getRuntimeValidationReport().getMessage(),
                    result.getRuntimeValidationReport().getStatus() != ClassJUnitStatus.PASSED);
        }
    }

    public void testCancelledValidationDoesNotAuthorizeWrite() throws Exception {
        PsiFile source = source();
        GenerationResult result = execute(new UnitTestGenerationService(), source, candidate(PASSING),
                PASSING, false, () -> true);
        assertEquals(ClassJUnitStatus.CANCELLED, result.getRuntimeValidationReport().getStatus());
    }

    public void testInvalidProjectRuntimeConfigurationBlocksExecutionBeforeModelRepair() throws Exception {
        PsiFile source = source();
        java.nio.file.Path options = java.nio.file.Path.of(source.getVirtualFile().getPath()).getParent()
                .resolve(".unitmind/test-runtime.json");
        Files.createDirectories(options.getParent());
        Files.writeString(options, "{\"runtime\":{\"workingDirectory\":\"does-not-exist\"}}");
        GenerationResult result = execute(service(config -> { throw new AssertionError("environment failures must not request repairs"); }),
                source, candidate(PASSING), PASSING, false, () -> false);
        assertEquals(ClassJUnitStatus.ENVIRONMENT_ERROR, result.getRuntimeValidationReport().getStatus());
        assertTrue(result.getRuntimeValidationReport().getMessage().contains("运行配置"));
        assertEquals(0, result.getRuntimeValidationReport().getFinalExecution().getFound());
    }

    public void testTimeoutNeverPassesRuntimeGate() throws Exception {
        CoverageConfig config = CoverageConfigManager.load();
        config.setExecutionTimeoutSeconds(5);
        CoverageConfigManager.save(config);
        PsiFile source = source();
        String code = PASSING.replace("@Test void trims() {", "@Test void trims() throws Exception { Thread.sleep(30000);");
        GenerationResult result = execute(new UnitTestGenerationService(), source, candidate(code), code, true, () -> false);
        assertEquals(ClassJUnitStatus.TEST_FAILED, result.getRuntimeValidationReport().getStatus());
        assertEquals(ClassJUnitStopReason.TIMEOUT, result.getRuntimeValidationReport().getStopReason());
        assertTrue(result.getRuntimeValidationReport().getFinalExecution().isTimedOut());
    }

    private void assertMergedGate(String existing, boolean shouldPass) throws Exception {
        PsiFile source = source();
        AtomicInteger modelRequests = new AtomicInteger();
        UnitTestGenerationService service = service(config -> {
            modelRequests.incrementAndGet();
            throw new AssertionError("final regression must not request model repairs");
        });
        GenerationResult generated = execute(service, source, candidate(PASSING), PASSING, false, () -> false);
        assertPassed(generated, PASSING, source);
        TestFileWriter writer = new TestFileWriter();
        java.nio.file.Path existingPath = writer.resolveTargetFile(source, generated.getGeneratedTestFile()).toPath();
        Files.createDirectories(existingPath.getParent());
        Files.writeString(existingPath, existing);
        TestFileWriter.PreparedWrite prepared = writer.prepare(getProject(), source,
                generated.getGeneratedTestFile(), PASSING, TestWriteMode.APPEND_TO_EXISTING, "normalize");
        prepared = writer.prepareRepaired(prepared, generated.getGeneratedTestFile().getContent());
        String finalCode = prepared.getContent();
        GenerationResult merged = execute(service, source, candidate(finalCode), finalCode, true, () -> false);
        assertEquals(finalCode, merged.getGeneratedTestFile().getContent());
        assertEquals(0, modelRequests.get());
        if (shouldPass) {
            assertPassed(merged, finalCode, source);
            assertEquals(2, merged.getRuntimeValidationReport().getFinalExecution().getSucceeded());
            writer.commit(getProject(), prepared, merged.getValidationResult(), merged.getRuntimeValidationReport(), false);
            assertEquals(finalCode, Files.readString(prepared.getTargetFile().toPath()));
        } else {
            assertEquals(ValidationStatus.PASSED, merged.getValidationResult().getStatus());
            assertTrue(merged.getRuntimeValidationReport().getFinalExecution().getFailed() > 0);
            try {
                writer.commit(getProject(), prepared, merged.getValidationResult(),
                        generated.getRuntimeValidationReport(), false);
                fail("standalone runtime proof must not authorize different merged text");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("运行验证"));
            }
            try {
                writer.commit(getProject(), prepared, merged.getValidationResult(), merged.getRuntimeValidationReport(), false);
                fail("failed merged regression must block commit");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("运行验证"));
            }
            assertEquals(existing, Files.readString(prepared.getTargetFile().toPath()));
        }
    }

    private PsiFile source() throws Exception {
        testRoot = Files.createTempDirectory("unitmind-runtime-write-");
        java.nio.file.Path sourcePath = testRoot.resolve("src/main/java/sample/Subject.java");
        Files.createDirectories(sourcePath.getParent());
        Files.writeString(sourcePath, SOURCE);
        com.intellij.openapi.vfs.VirtualFile root = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                .refreshAndFindFileByNioFile(testRoot.resolve("src/main/java"));
        PsiTestUtil.addSourceRoot(getModule(), root);
        return com.intellij.psi.PsiManager.getInstance(getProject()).findFile(root.findFileByRelativePath("sample/Subject.java"));
    }

    @Override protected void tearDown() throws Exception {
        try {
            super.tearDown();
        } finally {
            if (testRoot != null) {
                try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(testRoot)) {
                    for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            }
        }
    }

    private GenerationResult candidate(String code) {
        MethodModel method = new MethodModel();
        method.setPackageName("sample");
        method.setClassName("Subject");
        method.setMethodName("normalize");
        method.setMethodId("sample.Subject#normalize(String)");
        method.setSignature("normalize(String): String");
        method.setReturnType("String");
        method.setMethodBodyText("public String normalize(String text) { if (text.isEmpty()) return \"empty\"; return text.trim(); }");
        GeneratedTestFile file = new GeneratedTestFile();
        file.setPackageName("sample");
        file.setClassName("SubjectTest");
        file.setFileName("SubjectTest.java");
        file.setContent(code);
        GenerationResult result = new GenerationResult();
        result.setMethodModel(method);
        result.setGeneratedTestFile(file);
        return result;
    }

    private UnitTestGenerationService service(com.casc.unittestagent.llm.LlmClientFactory factory) {
        return new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), factory);
    }

    private GenerationResult execute(UnitTestGenerationService service, PsiFile source, GenerationResult result,
                                     String code, boolean finalRegression, BooleanSupplier cancelled) throws Exception {
        return ApplicationManager.getApplication().executeOnPooledThread(() ->
                ProgressManager.getInstance().runProcess(() -> finalRegression
                        ? service.runFinalTestRegression(getProject(), source, result, code, cancelled, CoverageProgressListener.NONE)
                        : service.runRuntimeValidation(getProject(), source, result, code, cancelled, CoverageProgressListener.NONE),
                        new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }

    private void assertPassed(GenerationResult result, String code, PsiFile source) {
        ClassJUnitRepairReport report = result.getRuntimeValidationReport();
        assertEquals(report.getMessage() + report.getAttempts().stream().map(ClassJUnitRepairAttempt::getRejectionReason).toList()
                + report.getFinalExecution().getOutput(), ClassJUnitStatus.PASSED, report.getStatus());
        assertTrue(report.isPassedFor(CodeFingerprint.sha256(code), CodeFingerprint.sha256(source.getText())));
        assertTrue(result.getValidationResult().isPassedFor(CodeFingerprint.sha256(code)));
    }
}
