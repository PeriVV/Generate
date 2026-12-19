package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.util.PathUtil;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Real project JDK, compiler, separate JVM JUnit and Jacoco; only the model replies are controlled. */
public class BatchFullPipelineIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String SOURCE = """
            package sample;
            public class Subject {
                public String normalize(String text) {
                    if (text.isEmpty()) return "empty";
                    return text.trim();
                }
                public String ping() { return "pong"; }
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
                }
            }
            """;
    private static final String BROKEN = PASSING.replace("String input = \" ok \";", "String input = null;");
    private static final String EXPANDED = PASSING.replace("\n}", """
                @Test void empty() { assertEquals("empty", new Subject().normalize("")); }
            }
            """);
    private Path testRoot;
    private BatchSession session;
    private static final LightProjectDescriptor REAL_JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() { return JavaSdk.getInstance().createJdk("BatchFullPipelineJdk", System.getProperty("java.home"), false); }
    };
    @Override protected LightProjectDescriptor getProjectDescriptor() { return REAL_JDK; }
    @Override protected void setUp() throws Exception {
        super.setUp();
        IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_17, getTestRootDisposable());
        var jars = new HashSet<String>();
        for (Class<?> type : List.of(org.junit.jupiter.api.Test.class, org.junit.jupiter.api.Assertions.class,
                org.junit.platform.console.ConsoleLauncher.class, org.opentest4j.AssertionFailedError.class)) {
            String location = PathUtil.getJarPathForClass(type);
            if (location != null && jars.add(location)) {
                var jar = new File(location);
                PsiTestUtil.addLibrary(getTestRootDisposable(), getModule(), "batch-runtime-"+jars.size(), jar.getParent(), jar.getName());
            }
        }
    }

    public void testUnattendedRuntimeRepairThenCoverageImprovementUsesFrozenBudgetsAndFinalEvidence() throws Exception {
        var source = source(); var target = target(source, "normalize");
        var repairs = new AtomicInteger(); var explorations = new AtomicInteger(); var progress = new CopyOnWriteArrayList<BatchTaskProgress>();
        var llm = enabled(); var config = coverage(1, 1, 2, 1);
        var client = new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) { return response(BROKEN); }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                repairs.incrementAndGet(); assertFalse(request.getRuntimeDiagnostics().isEmpty());
                var fixed = response(PASSING); fixed.setRepairScope("METHOD_ONLY"); fixed.setRepairDisposition("REPAIR_TEST");
                fixed.setDiagnosisRootCauseCategory("NULL_FIXTURE_FAILURE");
                fixed.setDiagnosisEvidence(List.of("Arrange passed null to text.isEmpty()"));
                fixed.setOracleDecision("KEEP"); fixed.setOracleAuthority("NONE"); fixed.setOracleAuthorityRef("NONE"); return fixed;
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                explorations.incrementAndGet(); return response(EXPANDED);
            }
        };
        var processor = processor(llm, config, client);
        // Changing the source config objects after construction must not change the queued work.
        config.setLineThreshold(0); config.setBranchThreshold(0); config.setMaxRounds(0); config.setMaxRepairRounds(0);
        llm.setEnabled(false); llm.setModel("changed-after-start");
        var result = run(target, processor, progress);
        String code = result.getGeneratedTestFile().getContent();
        assertEquals(result.getWarnings().toString(), 1, repairs.get()); assertEquals(1, explorations.get());
        assertEquals(result.getCoverageReport().getMessage(), CoverageStatus.PASSED, result.getCoverageReport().getStatus());
        assertEquals(1d, result.getCoverageReport().getLineThreshold()); assertEquals(1d, result.getCoverageReport().getBranchThreshold());
        assertEquals(1d, result.getCoverageReport().getGenerated().getBranch().getRate());
        assertTrue(result.getRuntimeValidationReport().getMessage(),
                result.getRuntimeValidationReport().isPassedFor(CodeFingerprint.sha256(code), target.sourceHash()));
        assertEquals(1, result.getRuntimeValidationReport().getRuntimeRepairRounds());
        assertTrue(result.getRuntimeValidationReport().getInitialExecution().getFailed() > 0);
        assertEquals(2, result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertTrue(result.getCoverageReport().getGenerated().getCandidateEvidence().matches(CodeFingerprint.sha256(code), target.sourceHash()));
        assertTrue(progress.stream().anyMatch(p -> p.phase()==BatchTaskPhase.EXECUTING));
        assertTrue(progress.stream().anyMatch(p -> p.phase()==BatchTaskPhase.MEASURING));
        assertTrue(progress.stream().anyMatch(p -> p.phase()==BatchTaskPhase.REPAIRING));
        assertEquals(BatchItemStatus.VERIFIED, session.snapshot().items().get(0).status());
        assertNoWrite(source);
    }

    public void testCoverageBudgetExhaustionKeepsPassingJUnitAndReportsBelowTarget() throws Exception {
        var source = source(); var target = target(source, "normalize"); var calls = new AtomicInteger();
        var result = run(target, processor(enabled(), coverage(1,1,0,0), request -> { calls.incrementAndGet(); return response(PASSING); }), new CopyOnWriteArrayList<>());
        assertEquals(1, calls.get());
        assertEquals(CoverageStatus.BELOW_THRESHOLD, result.getCoverageReport().getStatus());
        assertTrue(result.getCoverageReport().getGenerated().isAvailable());
        assertEquals(.5d, result.getCoverageReport().getGenerated().getBranch().getRate(), .0001);
        assertTrue(result.getRuntimeValidationReport().isPassedFor(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent()), target.sourceHash()));
        assertEquals(BatchItemStatus.BELOW_TARGET, session.snapshot().items().get(0).status());
        assertNoWrite(source);
    }

    public void testBrokenProductionEnvironmentStopsBeforeAnyModelRequest() throws Exception {
        var source = source();
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            var document = com.intellij.psi.PsiDocumentManager.getInstance(getProject()).getDocument(source);
            document.setText(SOURCE.replace("return text.trim();", "return missing.production.Type.value();"));
            com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(document);
        });
        var calls = new AtomicInteger(); var selected = target(source, "normalize");
        var result = run(selected, new BatchGenerationProcessor(getProject(), enabled(), coverage(1,1,2,0), cancelled ->
                new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), config -> request -> {
                    calls.incrementAndGet(); return response(PASSING);
                }, cancelled)), new CopyOnWriteArrayList<>());
        assertEquals(0, calls.get()); assertNull(result.getGeneratedTestFile());
        assertEquals(ClassJUnitStatus.ENVIRONMENT_ERROR, result.getRuntimeValidationReport().getStatus());
        assertEquals(ValidationStatus.ENVIRONMENT_ERROR, result.getValidationResult().getStatus());
    }

    public void testEnvironmentPreflightReusedAndInvalidatedBySourceEdit() throws Exception {
        var source = source(); var probes = new AtomicInteger();
        var execution = new com.casc.unittestagent.service.TestExecutionServices(new ProjectTestEnvironmentResolver(),
                new TestSandboxCompiler(), new JacocoCoverageExecutor() {
                    @Override public CoverageRunResult executeTestsOnly(CompiledTestArtifact artifact, CoverageConfig config,
                            java.util.function.BooleanSupplier cancelled) {
                        if (artifact.getTestClassName().contains("UnitMindEnvironmentProbe_")) probes.incrementAndGet();
                        return super.executeTestsOnly(artifact, config, cancelled);
                    }
                });
        var processor = new BatchGenerationProcessor(getProject(), enabled(), coverage(0,0,0,0), cancelled ->
                new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(),
                        config -> request -> response(PASSING), cancelled, execution));
        run(target(source, "normalize"), processor, new CopyOnWriteArrayList<>()); session.close();
        run(target(source, "normalize"), processor, new CopyOnWriteArrayList<>()); session.close();
        assertEquals("Same source/environment must reuse only the inert preflight, never the candidate run", 1, probes.get());
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            var document = com.intellij.psi.PsiDocumentManager.getInstance(getProject()).getDocument(source);
            document.setText(SOURCE + "\n// source revision\n");
            com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(document);
        });
        run(target(source, "normalize"), processor, new CopyOnWriteArrayList<>());
        assertEquals(2, probes.get());
        assertEquals(ClassJUnitStatus.PASSED, session.result(target(source, "normalize").id()).getRuntimeValidationReport().getStatus());
    }

    public void testUnrepairableFailureDoesNotBlockAnotherRealTaskOrInventCoverage() throws Exception {
        var source = source(); var targets = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        var processor = processor(enabled(), coverage(1,1,0,0), request -> response(request.getMethodName().equals("normalize") ? BROKEN :
                "package sample; class SubjectTest { @org.junit.jupiter.api.Test void ping(){ org.junit.jupiter.api.Assertions.assertEquals(\"pong\", new Subject().ping()); }}"));
        session = new BatchSession(targets, 2, TestStrategySelection.defaults(), "", processor, snapshot -> {});
        session.start(); awaitCompletion();
        assertEquals(2, session.snapshot().completedCount());
        var bad = session.snapshot().items().stream().filter(item -> item.target().methodSignature().contains("#normalize(")).findFirst().orElseThrow();
        var good = session.snapshot().items().stream().filter(item -> item.target().methodSignature().contains("#ping(")).findFirst().orElseThrow();
        assertEquals(BatchItemStatus.NEEDS_REVIEW, bad.status()); assertEquals(BatchItemStatus.VERIFIED, good.status());
        var failed = session.result(bad.target().id());
        assertEquals(ClassJUnitStatus.TEST_FAILED, failed.getRuntimeValidationReport().getStatus());
        assertEquals(CoverageStatus.TEST_FAILED, failed.getCoverageReport().getStatus());
        assertFalse(failed.getCoverageReport().getGenerated().isAvailable());
        assertTrue(failed.getRuntimeValidationReport().getFinalExecution().getFailed() > 0);
        assertNoWrite(source);
    }

    public void testRuntimeAndCoverageShareOneRepairBudgetAndRejectBrokenExploration() throws Exception {
        var source = source(); var target = target(source, "normalize");
        var repairs = new AtomicInteger(); var exploration = new AtomicInteger();
        var client = new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) { return response(BROKEN); }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                repairs.incrementAndGet();
                var fixed = response(PASSING); fixed.setRepairScope("METHOD_ONLY"); fixed.setRepairDisposition("REPAIR_TEST");
                fixed.setDiagnosisRootCauseCategory("NULL_FIXTURE_FAILURE");
                fixed.setDiagnosisEvidence(List.of("Arrange passed null")); fixed.setOracleDecision("KEEP");
                fixed.setOracleAuthority("NONE"); fixed.setOracleAuthorityRef("NONE"); return fixed;
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                exploration.incrementAndGet(); return response(EXPANDED.replace("normalize(\"\")", "normalize(null)"));
            }
        };
        var result = run(target, processor(enabled(), coverage(1,1,1,1), client), new CopyOnWriteArrayList<>());
        assertEquals("No second repair budget is granted after the initial runtime repair", 1, repairs.get());
        assertEquals(1, exploration.get()); assertEquals(1,result.getCoverageReport().getWorkflowRepairRounds());
        assertEquals(0,result.getCoverageReport().getRepairRounds());
        assertEquals(CoverageStatus.BELOW_THRESHOLD,result.getCoverageReport().getStatus());
        assertTrue(result.getRuntimeValidationReport().isPassedFor(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent()),target.sourceHash()));
        assertEquals(.5d,result.getCoverageReport().getGenerated().getBranch().getRate(),.0001d);
        assertNoWrite(source);
    }

    public void testChangedBuildInputsCannotReuseSuccessfulMeasuredRuntimeProof() throws Exception {
        var source = source(); var target = target(source,"normalize");
        var processor = new BatchGenerationProcessor(getProject(),enabled(),coverage(0,0,0,0),cancelled ->
                new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(),new ProjectCompileVerifier(), frozen -> request -> response(PASSING),cancelled) {
                    @Override public GenerationResult runCoverageLoop(com.intellij.openapi.project.Project project,PsiFile file,
                            GenerationResult result,String code,java.util.function.BooleanSupplier cancellation,CoverageProgressListener listener) {
                        var measured=super.runCoverageLoop(project,file,result,code,cancellation,listener);
                        assertTrue(measured.getCoverageReport().getMessage(),measured.getCoverageReport().getGenerated().isAvailable());
                        try {
                            var options=testRoot.resolve(".unitmind/test-runtime.json"); Files.createDirectories(options.getParent());
                            Files.writeString(options,"{\"runtime\":{\"systemProperties\":{\"changed\":\"true\"}}}");
                        } catch(java.io.IOException error){throw new IllegalStateException(error);}
                        return measured;
                    }
                }).withAutomaticCoverage();
        var result=run(target,processor,new CopyOnWriteArrayList<>());
        assertEquals(CoverageStatus.STALE,result.getCoverageReport().getStatus());
        assertEquals(ClassJUnitStatus.STALE,result.getRuntimeValidationReport().getStatus());
        assertEquals(BatchItemStatus.NEEDS_REVIEW,session.snapshot().items().get(0).status());
        assertNoWrite(source);
    }

    public void testDefaultBatchPublishesPassingVersionThenMeasuresWithoutModelExploration() throws Exception {
        var source = source(); var selected = target(source, "normalize");
        var processor = new BatchGenerationProcessor(getProject(), enabled(), coverage(1, 1, 5, 5), cancelled ->
                new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), frozen -> request -> response(PASSING), cancelled) {
                    @Override public GenerationResult runCoverageLoop(com.intellij.openapi.project.Project p, PsiFile f,
                            GenerationResult result, String code, java.util.function.BooleanSupplier stop, CoverageProgressListener listener) {
                        throw new AssertionError("Default measurement must not invoke model coverage exploration");
                    }
                });
        var events = new CopyOnWriteArrayList<BatchTaskProgress>();
        var result = run(selected, processor, events);
        assertEquals(ClassJUnitStatus.PASSED, result.getRuntimeValidationReport().getStatus());
        assertEquals(CoverageStatus.BELOW_THRESHOLD, result.getCoverageReport().getStatus());
        assertEquals(.5d,result.getCoverageReport().getGenerated().getBranch().getRate(),.0001d);
        assertTrue(result.getFinalTestFileReport().getClassCoverage().isAvailable());
        assertEquals(BatchItemStatus.BELOW_TARGET, session.snapshot().items().get(0).status());
        assertEquals(0,result.getCoverageReport().getExplorationRounds());
        assertTrue(events.stream().anyMatch(e -> e.candidate()!=null && e.phase()==BatchTaskPhase.MEASURING
                && e.candidate().getRuntimeValidationReport().getStatus()==ClassJUnitStatus.PASSED));
        assertNoWrite(source);
    }

    private BatchGenerationProcessor processor(LlmConfig llm, CoverageConfig coverage, LlmClient client) {
        return new BatchGenerationProcessor(getProject(), llm, coverage, cancelled ->
                new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), frozen -> {
                    assertEquals("frozen-model", frozen.getModel()); return client;
                }, cancelled)).withAutomaticCoverage();
    }
    private GenerationResult run(BatchTarget target, BatchGenerationProcessor processor, List<BatchTaskProgress> progress) throws Exception {
        session = new BatchSession(List.of(target), 1, TestStrategySelection.defaults(), "保留业务断言，只修复测试输入与补齐缺失路径。",
                new BatchProcessor() {
                    @Override public GenerationResult process(BatchTarget t, String g, TestStrategySelection s, java.util.function.BooleanSupplier c) throws Exception {
                        return processor.process(t,g,s,c,progress::add);
                    }
                }, snapshot -> {});
        session.start(); awaitCompletion();
        var result = session.result(target.id()); assertNotNull(session.snapshot().toString(),result); return result;
    }
    private void awaitCompletion() {
        PlatformTestUtil.waitWithEventsDispatching(() -> "批量完整流程未完成："+session.snapshot(),
                () -> session.snapshot().status()==BatchStatus.COMPLETED, 120);
    }
    private LlmConfig enabled() { var c=new LlmConfig(); c.setEnabled(true); c.setModel("frozen-model"); c.setMaxCompileRepairRounds(0); return c; }
    private CoverageConfig coverage(double line,double branch,int repair,int exploration) {
        var c=new CoverageConfig(); c.setLineThreshold(line); c.setBranchThreshold(branch); c.setMaxRepairRounds(repair); c.setMaxRounds(exploration); return c;
    }
    private static LlmGenerationResponse response(String code) { var r=new LlmGenerationResponse(); r.setTestCode(code); return r; }
    private BatchTarget target(PsiFile source,String method) {
        return new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false).stream()
                .filter(t -> t.methodSignature().contains("#"+method+"(")).findFirst().orElseThrow();
    }
    private PsiFile source() throws Exception {
        testRoot=Files.createTempDirectory("unitmind-full-batch-");
        var path=testRoot.resolve("src/main/java/sample/Subject.java"); Files.createDirectories(path.getParent()); Files.writeString(path,SOURCE);
        var root=com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(testRoot.resolve("src/main/java"));
        PsiTestUtil.addSourceRoot(getModule(),root);
        return com.intellij.psi.PsiManager.getInstance(getProject()).findFile(root.findFileByRelativePath("sample/Subject.java"));
    }
    private void assertNoWrite(PsiFile source) throws Exception {
        assertEquals(SOURCE,source.getText());
        try(var paths=Files.walk(testRoot)) { assertTrue(paths.noneMatch(path -> path.getFileName().toString().endsWith("Test.java"))); }
    }
    @Override protected void tearDown() throws Exception {
        try { if(session!=null)session.close(); super.tearDown(); }
        finally { if(testRoot!=null)try(var paths=Files.walk(testRoot)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);} }
    }
}
