package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.*;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.*;
import com.intellij.openapi.projectRoots.*;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.*;
import com.intellij.testFramework.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual javac/JUnit/Mockito runs exercise both shared-repair entry paths and rollback. */
public class SharedPreparationIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final LightProjectDescriptor JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() { return JavaSdk.getInstance().createJdk("SharedPreparationJdk", System.getProperty("java.home"), false); }
    };
    private static final String SOURCE = """
            package sample;
            public class Subject {
                public String parse(String text) { return decode(text); }
                private String decode(String text) { try { return Delegate.parse(text); } catch (Exception ignored) { return null; } }
                public String page(Request request) { return request.getName() == null ? "all" : request.getName(); }
            }
            """;
    private static final String DELEGATE = """
            package sample;
            public class Delegate {
                private static Delegate INSTANCE;
                public Delegate(Object mapper) {}
                public void afterPropertiesSet() { INSTANCE = this; }
                public static String parse(String text) { return INSTANCE.read(text); }
                public String read(String text) { return text; }
            }
            """;
    private static final String INIT_TEST = """
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class SubjectTest {
                Subject service = new Subject();
                @Test void parses() { assertEquals("ok", service.parse("ok")); }
                @Test void parsesAnother() { assertEquals("other", service.parse("other")); }
            }
            """;
    private static final String STUB_TEST = """
            package sample;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.extension.ExtendWith;
            import org.mockito.junit.jupiter.MockitoExtension;
            import static org.junit.jupiter.api.Assertions.*;
            import static org.mockito.Mockito.*;
            @ExtendWith(MockitoExtension.class)
            class SubjectTest {
                Subject service = new Subject();
                Request request(String name, int limit) {
                    Request r = mock(Request.class);
                    when(r.getName()).thenReturn(name);
                    when(r.getLimit()).thenReturn(limit);
                    return r;
                }
                @Test void all() { Request r = request(null, 10); assertEquals("all", service.page(r)); }
                @Test void named() { Request r = request("named", 20); assertEquals("named", service.page(r)); }
            }
            """;
    private Path root; private PsiFile source; private UnitTestGenerationService service;
    private boolean sharedStub, unsafe; private final AtomicInteger repairs = new AtomicInteger();
    @Override protected LightProjectDescriptor getProjectDescriptor() { return JDK; }
    @Override protected void setUp() throws Exception {
        super.setUp(); IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_17, getTestRootDisposable());
        root = Files.createTempDirectory("shared-preparation-"); Path sources = Files.createDirectories(root.resolve("src/main/java/sample"));
        Files.writeString(sources.resolve("Subject.java"), SOURCE); Files.writeString(sources.resolve("Delegate.java"), DELEGATE);
        Files.writeString(sources.resolve("Request.java"), "package sample; public class Request { private String name; private int limit; public Request() {} public String getName(){return name;} public void setName(String n){name=n;} public int getLimit(){return limit;} public void setLimit(int n){limit=n;} }");
        var vfs = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sources.getParent()); PsiTestUtil.addSourceRoot(getModule(), vfs);
        source = PsiManager.getInstance(getProject()).findFile(vfs.findFileByRelativePath("sample/Subject.java"));
        var llm = new LlmConfig(); llm.setEnabled(true); llm.setMaxCompileRepairRounds(1); LlmConfigManager.save(llm, null);
        var config = new CoverageConfig(); config.setMaxRounds(1); config.setMaxRepairRounds(1); config.setLineThreshold(1); config.setBranchThreshold(1); CoverageConfigManager.save(config);
        service = new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) { throw new AssertionError("no generation"); }
            @Override public LlmGenerationResponse repairUnitTest(LlmGenerationRequest request) { throw new AssertionError("no compile repair"); }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) { throw new AssertionError("must delegate shared preparation to class engine"); }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                repairs.incrementAndGet(); assertFalse(request.getSharedFixtureRepairEvidence().isEmpty());
                assertTrue(request.getUserInstruction().contains("SHARED_FIXTURE"));
                String fixed = sharedStub ? STUB_TEST.replace("mock(Request.class)", "new Request()")
                        .replace("when(r.getName()).thenReturn(name)", "r.setName(name)").replace("when(r.getLimit()).thenReturn(limit)", "r.setLimit(limit)")
                        : INIT_TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeEach void initialize() { new sample.Delegate(new Object()).afterPropertiesSet(); }");
                if (unsafe) fixed = fixed.replace("assertEquals(\"ok\"", "assertEquals(null");
                var response = new LlmGenerationResponse(); response.setTestCode(fixed);
                response.setRepairScope("METHOD_ONLY"); response.setRepairDisposition("REPAIR_TEST"); response.setOracleDecision("KEEP");
                response.setOracleAuthority("NONE"); response.setOracleAuthorityRef("NONE");
                response.setDiagnosisRootCauseCategory(sharedStub ? "MOCKITO_UNNECESSARY_STUBBING" : "ASSERTION_VALUE_MISMATCH");
                return response;
            }
        });
    }
    public void testSuppressedInitializationNullRepairsSharedSetupWithoutChangingAssertions() throws Exception {
        var result = background(() -> service.runRuntimeValidation(getProject(), source, candidate(), INIT_TEST, () -> false, CoverageProgressListener.NONE));
        assertPassed(result); assertEquals(2, result.getRuntimeValidationReport().getInitialExecution().getFailed());
        assertEquals("FIXTURE_PUBLIC_INITIALIZATION_MISSING", result.getRuntimeValidationReport().getOracleAssessment().getRootCauseCategory());
    }
    public void testSharedHelperStubsAreRepairedOnceForAllFailedTests() throws Exception {
        sharedStub = true;
        var result = background(() -> service.runRuntimeValidation(getProject(), source, candidate(), STUB_TEST, () -> false, CoverageProgressListener.NONE));
        assertEquals(result.getRuntimeValidationReport().getMessage(),ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(0,repairs.get());assertEquals(0,result.getRuntimeValidationReport().getRuntimeRepairRounds());
        assertEquals(1,result.getRuntimeValidationReport().getMechanicalCleanupRounds());
        assertEquals(2, result.getRuntimeValidationReport().getInitialExecution().getFailed());
        assertFalse(result.getGeneratedTestFile().getContent().contains("lenient"));
    }
    public void testSeveralLocalUnusedStubsAreCleanedTogetherWithoutSpendingTheModelBudget() throws Exception {
        sharedStub=true;
        String code=STUB_TEST.substring(0,STUB_TEST.indexOf("    @Test void all()"))+"""
                    @Test void all() {
                        Request r=mock(Request.class);
                        when(r.getLimit()).thenReturn(10);
                        assertEquals("all", service.page(r));
                    }
                    @Test void named() {
                        Request r=mock(Request.class);
                        when(r.getName()).thenReturn("named");
                        when(r.getLimit()).thenReturn(20);
                        assertEquals("named", service.page(r));
                    }
                }
                """;
        var result=background(()->service.runRuntimeValidation(getProject(),source,candidate(),code,()->false,CoverageProgressListener.NONE));
        assertEquals(result.getRuntimeValidationReport().getMessage(),ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(0,repairs.get());assertEquals(1,result.getRuntimeValidationReport().getMechanicalCleanupRounds());
        assertEquals(2,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
    }
    public void testSharedCleanupThatRegressesAPassingTestIsRolledBackBeforeModelRepair() throws Exception {
        sharedStub=true;
        // named uses getName and passes; all creates the same helper but takes no getter path.
        String code=STUB_TEST.replace("when(r.getLimit()).thenReturn(limit);", "")
                .replace("assertEquals(\"all\", service.page(r));", "assertEquals(\"all\", service.page(new Request()));");
        var result=background(()->service.runRuntimeValidation(getProject(),source,candidate(),code,()->false,CoverageProgressListener.NONE));
        assertEquals(1,result.getRuntimeValidationReport().getMechanicalCleanupRounds());
        assertFalse(result.getRuntimeValidationReport().getAttempts().get(0).isAccepted());
        assertEquals(1,repairs.get());
        // The model's unrelated test-body change is rejected: the previously passing named test stays protected.
        assertTrue(result.getRuntimeValidationReport().getFinalExecution().getSucceeded()>=1);
    }
    public void testCoverageUsesSharedInitializationRepairAndItsExistingBudget() throws Exception {
        var result = background(() -> service.runCoverageLoop(getProject(), source, candidate(), INIT_TEST, () -> false, CoverageProgressListener.NONE));
        assertEquals(result.getCoverageReport().getMessage(), CoverageStatus.PASSED, result.getCoverageReport().getStatus());
        assertEquals(1, repairs.get()); assertEquals(1, result.getCoverageReport().getRepairRounds());
    }
    public void testUnsafeExpectationEditIsRejectedAndOriginalCandidatePreserved() throws Exception {
        unsafe = true;
        var result = background(() -> service.runRuntimeValidation(getProject(), source, candidate(), INIT_TEST, () -> false, CoverageProgressListener.NONE));
        assertEquals(ClassJUnitStatus.TEST_FAILED, result.getRuntimeValidationReport().getStatus());
        assertEquals(INIT_TEST, result.getGeneratedTestFile().getContent());
        assertFalse(result.getRuntimeValidationReport().getCandidateRejections().isEmpty());
    }
    private void assertPassed(GenerationResult result) {
        assertEquals(result.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, result.getRuntimeValidationReport().getStatus());
        assertEquals(1, repairs.get()); assertEquals(1, result.getRuntimeValidationReport().getFixtureRepairRounds());
        assertEquals(2, result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
    }
    private GenerationResult candidate() {
        var result = new GenerationResult(); result.setMethodModel(new JavaSourceAnalyzer().analyze(SOURCE, sharedStub ? "page" : "parse"));
        var strategy = new MockStrategy(); strategy.setStrategyItems(List.of(new MockStrategyItem(true, "PARAMETER", "request", "getName", "request", "localMock", "selected"))); result.setMockStrategy(strategy);
        var file = new GeneratedTestFile(); file.setClassName("SubjectTest"); file.setFileName("SubjectTest.java"); file.setPackageName("sample"); file.setContent(sharedStub ? STUB_TEST : INIT_TEST); result.setGeneratedTestFile(file); return result;
    }
    private <T> T background(java.util.concurrent.Callable<T> action) throws Exception {
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            try { return action.call(); } catch (Exception e) { throw new RuntimeException(e); }
        }, new EmptyProgressIndicator())).get(120, TimeUnit.SECONDS);
    }
    @Override protected void tearDown() throws Exception {
        try { ApplicationManager.getApplication().runWriteAction(() -> ModuleRootModificationUtil.updateModel(getModule(), model -> {
            if (root != null) for (var entry : model.getContentEntries()) if (entry.getUrl().contains(root.getFileName().toString())) model.removeContentEntry(entry);
        })); super.tearDown(); }
        finally { if (root != null) try (var files = Files.walk(root)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } }
    }
}
