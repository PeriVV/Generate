package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.coverage.CoverageLoopPolicy;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.llm.LlmClient;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmGenerationRequest;
import com.casc.unittestagent.llm.LlmGenerationResponse;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.writer.*;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.*;
import com.intellij.openapi.projectRoots.*;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.*;
import com.intellij.testFramework.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.util.PathUtil;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

public class ClassDeliveryIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private Path root;
    private static final LightProjectDescriptor JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() { return JavaSdk.getInstance().createJdk("DeliveryJdk", System.getProperty("java.home"), false); }
    };
    @Override protected LightProjectDescriptor getProjectDescriptor() { return JDK; }
    @Override protected void setUp() throws Exception {
        super.setUp(); IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_17, getTestRootDisposable());
        var jars = new HashSet<String>();
        for (Class<?> type : List.of(org.junit.jupiter.api.Test.class, org.junit.jupiter.api.Assertions.class,
                org.junit.platform.console.ConsoleLauncher.class, org.opentest4j.AssertionFailedError.class)) {
            var jar = new java.io.File(PathUtil.getJarPathForClass(type));
            if (jars.add(jar.toString())) PsiTestUtil.addLibrary(getTestRootDisposable(), getModule(), "delivery-" + jars.size(), jar.getParent(), jar.getName());
        }
    }
    public void testSelectedMethodsKeepIndependentFixturesAndExistingTestsAcrossPartialDelivery() throws Exception {
        root = Files.createTempDirectory("unitmind-class-delivery-");
        Path path = root.resolve("src/main/java/sample/Subject.java"); Files.createDirectories(path.getParent());
        Files.writeString(path, "package sample; public class Subject { public int a(int x){return x+1;} public int b(int x){return x+2;} }");
        var sourceRoot = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("src/main/java"));
        PsiTestUtil.addSourceRoot(getModule(), sourceRoot);
        var source = PsiManager.getInstance(getProject()).findFile(sourceRoot.findFileByRelativePath("sample/Subject.java"));
        var drafts = List.of(draft(path, source.getText(), "a", 1), draft(path, source.getText(), "b", 2));
        var assembly = new ClassDeliveryService().assemble(drafts);
        // Modify the caller's result after freezing; assembly must retain its version.
        drafts.get(0).result().getGeneratedTestFile().setContent("broken");
        assertTrue(assembly.file().getContent().contains("assertEquals"));
        var writer = new TestFileWriter();
        var prepared = writer.prepareClassDelivery(getProject(), source, assembly.file(), assembly.targets().stream()
                .map(t -> GenerationTarget.method(t.methodSignature())).toList());
        Files.createDirectories(Path.of("build/reports/review-workflow-1.0.65"));
        Files.writeString(Path.of("build/reports/review-workflow-1.0.65/delivery-preview.java"), prepared.getContent());
        var result = execute(source, assembly.context(), prepared.getContent(), false);
        assertEquals(result.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, result.getRuntimeValidationReport().getStatus());
        assertEquals(2, result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        writer.commit(getProject(), prepared, result.getValidationResult(), result.getRuntimeValidationReport(), false);
        String first = Files.readString(prepared.getTargetFile().toPath());
        var replacement = new ClassDeliveryService().assemble(List.of(draft(path, source.getText(), "a", 1)));
        var partial = writer.prepareClassDelivery(getProject(), source, replacement.file(), replacement.targets().stream()
                .map(t -> GenerationTarget.method(t.methodSignature())).toList());
        var second = execute(source, replacement.context(), partial.getContent(), false);
        assertEquals(second.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, second.getRuntimeValidationReport().getStatus());
        assertEquals(2, second.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        // Optimistic target lock must protect intervening edits.
        Files.writeString(prepared.getTargetFile().toPath(), first + "\n// manual edit\n");
        try { writer.commit(getProject(), partial, second.getValidationResult(), second.getRuntimeValidationReport(), false); fail(); }
        catch (IllegalStateException expected) { assertTrue(expected.getMessage().contains("修改")); }
    }
    public void testMeasureCoverageKeepsExactCodeAndNeverUsesModel() throws Exception {
        var source = myFixture.addFileToProject("sample/Subject.java", "package sample; public class Subject { public int a(int x){return x+1;} }");
        var draft = draft(Path.of("Subject.java"), source.getText(), "a", 1);
        var result = execute(source, draft.result(), draft.result().getGeneratedTestFile().getContent(), true);
        assertEquals(result.getCoverageReport().getMessage(), CoverageStatus.PASSED, result.getCoverageReport().getStatus());
        assertEquals(draft.result().getGeneratedTestFile().getContent(), result.getGeneratedTestFile().getContent());
        assertEquals(0, result.getCoverageReport().getModelRequests());
        assertEquals(0, result.getCoverageReport().getExplorationRounds());
    }

    public void testSelectingRunnableGroupsKeepsPassingSiblingAndMeasuresExactMergedFile() throws Exception {
        var fixture = selectionFixture(2);
        var prepared = fixture.prepared();
        var original = execute(fixture.source(), fixture.assembly().context(),
                prepared.getContent(), false).getRuntimeValidationReport();
        assertEquals(ClassJUnitStatus.TEST_FAILED, original.getStatus());
        assertEquals(3, original.getFinalExecution().getSucceeded());
        assertEquals(1, original.getFinalExecution().getFailed());

        var selected = select(fixture);
        var report = selected.getRunnableTestSelectionReport();
        assertEquals(report.getMessage(), RunnableTestSelectionReport.Status.PASSED, report.getStatus());
        assertEquals(1, report.getExcludedTests().size());
        assertTrue(report.getExcludedTests().get(0).testId().endsWith("#wrongExpectation()"));
        assertTrue(report.getExcludedTests().get(0).reason().contains("expected"));
        assertEquals(prepared.getContent(), Files.readString(Path.of(report.getArchivePath())));

        String candidate = selected.getGeneratedTestFile().getContent();
        assertFalse(candidate.contains("wrongExpectation"));
        assertTrue(candidate.contains("assertEquals(2, new Subject().a(1))"));
        assertTrue(candidate.contains("int existingHelper()"));
        assertTrue(ClassDeliveryService.compareGroups(prepared.getContent(), candidate, fixture.assembly().file().getClassName())
                .changed().contains(ClassDeliveryService.groupName(fixture.assembly().targets().get(0))));
        var runtime = selected.getRuntimeValidationReport();
        assertTrue(runtime.getMessage(), runtime.isPassedFor(CodeFingerprint.sha256(candidate),
                CodeFingerprint.sha256(fixture.source().getText())));
        assertEquals(3, runtime.getFinalExecution().getSucceeded());
        assertEquals(0, runtime.getFinalExecution().getFailed());
        var coverage = selected.getFinalTestFileReport().getClassCoverage();
        assertEquals("SELECTED_BUSINESS_CLASS", coverage.getMeasurementScope());
        assertEquals(2, coverage.getBranch().getCovered());
        assertEquals(2, coverage.getBranch().getTotal());

        Path target = prepared.getTargetFile().toPath();
        assertEquals(prepared.getOriginalContent(), Files.readString(target));
        fixture.writer().commit(getProject(), fixture.writer().withPreviewContent(prepared, candidate),
                selected.getValidationResult(), runtime, false);
        assertEquals(candidate, Files.readString(target));
    }

    public void testSelectingRunnableGroupsCannotDiscardFailedPreviouslyGeneratedTest() throws Exception {
        var fixture = selectionFixture(99);
        var selected = select(fixture);
        var report = selected.getRunnableTestSelectionReport();
        assertEquals(report.getMessage(), RunnableTestSelectionReport.Status.BLOCKED, report.getStatus());
        assertTrue(report.getMessage().contains("existingGenerated"));
        assertEquals(fixture.prepared().getContent(), selected.getGeneratedTestFile().getContent());
        assertEquals(fixture.prepared().getOriginalContent(), Files.readString(fixture.prepared().getTargetFile().toPath()));
        assertFalse(selected.getFinalTestFileReport().getClassCoverage().isAvailable());
        assertNotSame(ClassJUnitStatus.PASSED, selected.getRuntimeValidationReport().getStatus());
    }

    private record DeliveryFixture(PsiFile source, ClassDeliveryService.Assembly assembly,
                                   TestFileWriter writer, TestFileWriter.PreparedWrite prepared) { }

    private DeliveryFixture selectionFixture(int existingExpected) throws Exception {
        root = Files.createTempDirectory("unitmind-delivery-selection-");
        Path path = root.resolve("src/main/java/sample/Subject.java");
        Files.createDirectories(path.getParent());
        Files.writeString(path, """
                package sample;
                public class Subject {
                    public int a(int x) {
                        if (x == 0) return 1;
                        return x + 1;
                    }
                    public int b(int x) { return x + 2; }
                }
                """);
        var sourceRoot = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("src/main/java"));
        PsiTestUtil.addSourceRoot(getModule(), sourceRoot);
        var source = PsiManager.getInstance(getProject()).findFile(sourceRoot.findFileByRelativePath("sample/Subject.java"));
        var incoming = draft(path, source.getText(), "a", 1);
        incoming.result().getGeneratedTestFile().setContent("""
                package sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest {
                    @Test void passingSibling() { assertEquals(2, new Subject().a(1)); }
                    @Test void wrongExpectation() { assertEquals(existingHelper(), new Subject().a(1)); }
                }
                """);
        var assembly = new ClassDeliveryService().assemble(List.of(incoming));
        var writer = new TestFileWriter();
        Path target = writer.resolveTargetFile(source, assembly.file()).toPath();
        Files.createDirectories(target.getParent());
        Files.writeString(target, """
                package sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest {
                    @Test void existingManual() { assertEquals(1, new Subject().a(0)); }
                    // region UnitMind generated tests for sample.Subject#b(int)
                    private int existingHelper() { return 9; }
                    @Test void existingGenerated() { assertEquals(%d, new Subject().b(0)); }
                    // endregion
                }
                """.formatted(existingExpected));
        var prepared = writer.prepareClassDelivery(getProject(), source, assembly.file(),
                List.of(GenerationTarget.method(incoming.target().methodSignature())));
        return new DeliveryFixture(source, assembly, writer, prepared);
    }

    private GenerationResult select(DeliveryFixture fixture) throws Exception {
        var service = new UnitTestGenerationService(new com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder(),
                new com.casc.unittestagent.validation.ProjectCompileVerifier(),
                config -> { throw new AssertionError("Selection and class regression must not use a model"); });
        var prepared = fixture.prepared();
        var context = com.casc.unittestagent.service.GenerationSnapshotFactory.runtimeCandidate(
                fixture.assembly().context(), prepared.getContent());
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> service.retainRunnableClassDeliveryTests(getProject(), fixture.source(), context, prepared.getContent(),
                        prepared.getTargetFile().getAbsolutePath(), ClassDeliveryService.newMethodIds(prepared),
                        () -> false, CoverageProgressListener.NONE), new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }

    public void testConflictingExplicitImportsKeepBothMethodBindingsThroughActualJunit() throws Exception {
        var source=myFixture.addFileToProject("sample/Subject.java","package sample;public class Subject{public int a(int x){return x+1;}public int b(int x){return x+2;}}");
        var first=draft(Path.of("Subject.java"),source.getText(),"a",1);
        var second=draft(Path.of("Subject.java"),source.getText(),"b",2);
        first.result().getGeneratedTestFile().setContent("""
                package sample;import java.util.Date;import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest{@Test void checks(){Date date=new Date(0L);assertEquals(0L,date.getTime());assertEquals(1,new Subject().a(0));}}
                """);
        second.result().getGeneratedTestFile().setContent("""
                package sample;import java.sql.Date;import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;
                class SubjectTest{@Test void checks(){Date date=Date.valueOf("2020-01-01");assertEquals("2020-01-01",date.toString());assertEquals(2,new Subject().b(0));}}
                """);
        var assembly=new ClassDeliveryService().assemble(List.of(first,second));
        assertTrue(assembly.file().getContent().contains("java.util.Date"));assertTrue(assembly.file().getContent().contains("java.sql.Date"));
        var result=execute(source,assembly.context(),assembly.file().getContent(),false);
        assertEquals(result.getRuntimeValidationReport().getMessage(),ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(2,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
    }

    public void testEmptyClassAdditionsStopAfterOneRequestPerReachableGap() throws Exception {
        var source = myFixture.addFileToProject("sample/Subject.java", """
                package sample;
                public class Subject {
                    public int a(int x) {
                        if (x == 0) return 1;
                        return 2;
                    }
                }
                """);
        var assembly = new ClassDeliveryService().assemble(List.of(draft(Path.of("Subject.java"), source.getText(), "a", 1)));
        var llm = new LlmConfig();
        llm.setEnabled(true);
        var config = new com.casc.unittestagent.coverage.CoverageConfig();
        config.setMaxRounds(5);
        var requested = new ArrayList<String>();
        var service = new UnitTestGenerationService(new com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder(),
                new com.casc.unittestagent.validation.ProjectCompileVerifier(), ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                throw new AssertionError("Expected only coverage requests");
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                var primary = CoverageLoopPolicy.focusedGaps(request.getCoverageReport(), 1).get(0);
                requested.add(CoverageLoopPolicy.gapKey(primary));
                var response = new LlmGenerationResponse();
                response.setAdditionalMethods(List.of());
                return response;
            }
        }).withLlmConfig(llm).withCoverageConfig(config);

        ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            var initial = service.runFinalTestRegressionWithCoverage(getProject(), source, assembly.context(),
                    assembly.file().getContent(), "", () -> false, CoverageProgressListener.NONE);
            assertEquals(initial.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, initial.getRuntimeValidationReport().getStatus());
            var outcome = service.improveClassCoverage(getProject(), source, initial, () -> false, CoverageProgressListener.NONE);
            assertEquals(List.of("BRANCH:4", "LINE:5"), requested);
            assertEquals(2, outcome.modelRequests());
            assertEquals(0, outcome.rounds());
            assertSame(initial, outcome.verified());
            assertTrue(outcome.message(), outcome.message().contains("停止重复请求"));
        }, new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }

    public void testClassCoverageTargetsPrivateHelperThroughPublicEntryAndRejectsNoGain() throws Exception {
        var source = myFixture.addFileToProject("sample/Subject.java", """
                package sample;
                public class Subject {
                    public int a(int x) { return x + 1; }
                    public int compute(boolean paid, boolean ready) {
                        return choose(paid, ready);
                    }
                    private int choose(boolean paid, boolean ready) {
                        if (paid && ready) return 2;
                        return 3;
                    }
                }
                """);
        var assembly = new ClassDeliveryService().assemble(List.of(draft(Path.of("Subject.java"), source.getText(), "a", 1)));
        String original = appendCase(assembly.file().getContent(), "coveredOutcome", "true, true", 2);
        var llm = new com.casc.unittestagent.llm.LlmConfig();
        llm.setEnabled(true);
        var config = new com.casc.unittestagent.coverage.CoverageConfig();
        config.setMaxRounds(4);
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var service = new UnitTestGenerationService(new com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder(),
                new com.casc.unittestagent.validation.ProjectCompileVerifier(), ignored -> new com.casc.unittestagent.llm.LlmClient() {
            @Override public com.casc.unittestagent.llm.LlmGenerationResponse generateUnitTest(com.casc.unittestagent.llm.LlmGenerationRequest request) {
                throw new AssertionError("Coverage action should use the coverage workflow");
            }
            @Override public com.casc.unittestagent.llm.LlmGenerationResponse improveCoverage(com.casc.unittestagent.llm.LlmGenerationRequest request) {
                assertEquals(CoverageStatus.RUNNING, request.getCoverageReport().getStatus());
                assertEquals("SELECTED_BUSINESS_CLASS", request.getCoverageReport().getGenerated().getMeasurementScope());
                var primary = com.casc.unittestagent.coverage.CoverageLoopPolicy.focusedGaps(request.getCoverageReport(), 1).get(0);
                assertEquals("sample.Subject#compute(boolean,boolean)", request.getMethodId());
                assertTrue(primary.getEntryPoint().callPath().contains("choose(paid, ready)"));
                String existing = request.getExistingTestCodeSummary();
                int round = requests.getAndIncrement();
                if (round == 0) assertEquals(3, primary.getBranchAlternatives().size());
                var response = new com.casc.unittestagent.llm.LlmGenerationResponse();
                switch (round) {
                    case 0 -> response.setTestCode(appendCase(existing, "duplicateRoute", "true, true", 2));
                    case 1 -> response.setAdditionalMethods(List.of());
                    case 2 -> response.setAdditionalMethods(List.of(coverageCase("unpaid", "false, true", 3)));
                    case 3 -> response.setAdditionalMethods(List.of(coverageCase("unready", "true, false", 3)));
                    default -> throw new AssertionError("Too many requests");
                }
                return response;
            }
        }).withLlmConfig(llm).withCoverageConfig(config);

        ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            var initial = service.runFinalTestRegressionWithCoverage(getProject(), source, assembly.context(), original,
                    "", () -> false, CoverageProgressListener.NONE);
            assertEquals(initial.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, initial.getRuntimeValidationReport().getStatus());
            assertEquals(2, initial.getFinalTestFileReport().getClassCoverage().getBranch().getCovered());
            var improved = service.improveClassCoverage(getProject(), source, initial, () -> false, CoverageProgressListener.NONE);
            String code = improved.verified().getGeneratedTestFile().getContent();
            assertEquals(3, improved.rounds());
            assertEquals(4, requests.get());
            assertFalse(code.contains("duplicateRoute"));
            assertTrue(code.contains("sameName") && code.contains("coveredOutcome") && code.contains("unpaid") && code.contains("unready"));
            var verified = improved.verified();
            assertEquals(4, verified.getRuntimeValidationReport().getFinalExecution().getSucceeded());
            assertEquals(4, verified.getFinalTestFileReport().getClassCoverage().getBranch().getCovered());
            assertTrue(verified.getFinalTestFileReport().getClassGaps().isEmpty());
            assertTrue(verified.getRuntimeValidationReport().isPassedFor(CodeFingerprint.sha256(code), CodeFingerprint.sha256(source.getText())));
        }, new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }

    private static String appendCase(String original, String name, String arguments, int expected) {
        int end = original.lastIndexOf('}');
        return original.substring(0, end) + coverageCase(name, arguments, expected) + "\n" + original.substring(end);
    }

    private static String coverageCase(String name, String arguments, int expected) {
        return "@org.junit.jupiter.api.Test void " + name + "() { "
                + "org.junit.jupiter.api.Assertions.assertEquals(" + expected + ", new Subject().compute(" + arguments + ")); }";
    }

    private GenerationResult execute(PsiFile source, GenerationResult context, String code, boolean measure) throws Exception {
        var service = new UnitTestGenerationService(new com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder(),
                new com.casc.unittestagent.validation.ProjectCompileVerifier(), config -> { throw new AssertionError("No models during delivery/measurement"); });
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(
                () -> measure ? service.measureCoverage(getProject(), source, context, code, () -> false, CoverageProgressListener.NONE)
                        : service.runFinalTestRegression(getProject(), source, context, code, () -> false, CoverageProgressListener.NONE),
                new EmptyProgressIndicator())).get(90, TimeUnit.SECONDS);
    }
    private ClassDeliveryService.Draft draft(Path path, String source, String method, int value) {
        String signature = "sample.Subject#" + method + "(int)";
        var target = new BatchTarget(signature, path.toString(), signature, CodeFingerprint.sha256(source), method);
        var model = new MethodModel(); model.setPackageName("sample"); model.setClassName("Subject"); model.setMethodName(method);
        model.setMethodId(signature); model.setSignature(method + "(int): int"); model.setReturnType("int");
        model.setAnalyzedSourceHash(CodeFingerprint.sha256(source));
        var result = new GenerationResult();
        var analyzed = new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(source, method);
        result.setMethodModel(analyzed);
        var file = new GeneratedTestFile(); file.setPackageName("sample"); file.setClassName("SubjectTest"); file.setFileName("SubjectTest.java");
        file.setContent("package sample; import org.junit.jupiter.api.*; import static org.junit.jupiter.api.Assertions.*; class SubjectTest {"
                + "int fixture; @BeforeEach void setup(){ fixture=" + value + "; } @Test void sameName(){ assertEquals(" + value
                + ",fixture); assertEquals(" + value + ",new Subject()." + method + "(0)); } }");
        result.setGeneratedTestFile(file); return new ClassDeliveryService.Draft(target, result);
    }
    @Override protected void tearDown() throws Exception {
        try { super.tearDown(); }
        finally { if (root != null) try(var files = Files.walk(root)) { for(var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file); } }
    }
}
