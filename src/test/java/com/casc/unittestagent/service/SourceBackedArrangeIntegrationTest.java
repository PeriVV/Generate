package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.testFramework.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled model replies; real compiler, complete child-JVM JUnit, and real JaCoCo. */
public class SourceBackedArrangeIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final LightProjectDescriptor JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() { return JavaSdk.getInstance().createJdk("ArrangeEvidenceJdk", System.getProperty("java.home"), false); }
    };
    private static final String ENUM_SOURCE = """
            package sample;
            import sample.Format;
            public class Subject {
                public static Integer convert(String input) {
                    Format format = Format.fromCode(input);
                    if (format == null) return null;
                    return format.getValue();
                }
            }
            """;
    private static final String FORMAT = """
            package sample;
            public enum Format {
                FIRST("wire-one", 1), SECOND("wire-two", 2);
                private final String code;
                private final int value;
                Format(String code, int value) { this.code = code; this.value = value; }
                public String getCode() { return code; }
                public int getValue() { return value; }
                public static Format fromCode(String input) {
                    for (Format format : values()) if (format.code.equals(input)) return format;
                    return null;
                }
            }
            """;
    private static final String ENUM_TEST = """
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class SubjectTest {
                private String codeOf(Format format) { return format.name(); }
                @Test void first() {
                    Integer actual = Subject.convert(codeOf(Format.FIRST));
                    assertEquals(Integer.valueOf(1), actual);
                }
                @Test void second() {
                    Integer actual = Subject.convert(codeOf(Format.SECOND));
                    assertEquals(Integer.valueOf(2), actual);
                }
                @Test void unknown() { assertNull(Subject.convert("absent")); }
            }
            """;
    private static final String FILTER_SOURCE = """
            package sample;
            import sample.Item;
            import sample.Request;
            import sample.Repository;
            import sample.Result;
            public class Subject {
                private final Repository repository;
                public Subject(Repository repository) { this.repository = repository; }
                public Result query(Request request) {
                    String name = request.getName();
                    java.util.List<Item> items = repository.findAll();
                    items = items.stream().filter(item -> item.getName() != null && item.getName().contains(name)).toList();
                    return new Result(items);
                }
            }
            """;
    private static final String FILTER_TEST = """
            package sample;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.extension.ExtendWith;
            import org.mockito.Mock;
            import org.mockito.junit.jupiter.MockitoExtension;
            import java.util.*;
            import static org.mockito.Mockito.*;
            import static org.junit.jupiter.api.Assertions.*;
            @ExtendWith(MockitoExtension.class)
            class SubjectTest {
                @Mock Repository repository;
                private Request requestWith(String name) {
                    Request request = mock(Request.class);
                    when(request.getName()).thenReturn(name);
                    return request;
                }
                @Test void filtered() {
                    Request request = requestWith("needle");
                    Item hit = mock(Item.class);
                    when(hit.getName()).thenReturn("my-needle-core");
                    Item miss = mock(Item.class);
                    when(miss.getName()).thenReturn("other-needle");
                    List<Item> nodes = new ArrayList<>();
                    nodes.add(hit); nodes.add(miss);
                    when(repository.findAll()).thenReturn(nodes);
                    Subject subject = new Subject(repository);
                    Result actual = subject.query(request);
                    assertEquals(1, actual.getData().size());
                }
            }
            """;
    private Path root;
    private PsiFile source;
    private String sourceCode;
    private final AtomicInteger classRepairs = new AtomicInteger();
    private final AtomicInteger methodRepairs = new AtomicInteger();
    private boolean malicious;

    @Override protected LightProjectDescriptor getProjectDescriptor() { return JDK; }
    @Override protected void setUp() throws Exception {
        super.setUp();
        IdeaTestUtil.setModuleLanguageLevel(getModule(), LanguageLevel.JDK_17, getTestRootDisposable());
        root = Files.createTempDirectory("unitmind-arrange-proof-");
    }

    public void testSharedEnumCodecUsesSourceProofAndFullRuntimeRegression() throws Exception {
        enumProject();
        var result = background(() -> service(true).runRuntimeValidation(getProject(), source,
                candidate(ENUM_TEST, "convert"), ENUM_TEST, () -> false, CoverageProgressListener.NONE));
        var report = result.getRuntimeValidationReport();
        assertEquals(report.getMessage(), ClassJUnitStatus.PASSED, report.getStatus());
        assertEquals(2, report.getInitialExecution().getFailed());
        assertEquals(3, report.getFinalExecution().getSucceeded());
        assertEquals(1, classRepairs.get()); assertEquals(1, report.getFixtureRepairRounds());
        assertEquals(OracleDecision.KEEP, report.getOracleAssessment().getDecision());
        assertEquals(OracleAuthority.NONE, report.getOracleAssessment().getAuthority());
        assertTrue(report.getOracleAssessment().getEvidence().toString().contains("SOURCE_BACKED_ENUM_INPUT"));
        assertEquals(ENUM_SOURCE, source.getText());
    }

    public void testGenerationRequestReceivesExactEnumInputsWithoutOracleAuthority() throws Exception {
        enumProject();
        var pipeline = new UnitTestGenerationService();
        var request = background(() -> {
            var analyzed = pipeline.analyzeTargetMethod(getProject(), source, "sample.Subject#convert(String)");
            return com.intellij.openapi.application.ReadAction.compute(() -> pipeline.buildLlmRequest(getProject(),
                    analyzed.getMethodModel(), List.of(), analyzed.getMethodModel().getMethodBodyText(), analyzed.getSymbolSnapshot()));
        });
        assertTrue(request.getVerifiedInputContracts().toString(), request.getVerifiedInputContracts().stream()
                .anyMatch(f -> f.contains("sample.Format.FIRST.getCode() = \"wire-one\"")));
        assertTrue(request.getSymbolSnapshot().getContractFacts().stream().noneMatch(f -> f.contains("INPUT_CODEC")));
        assertTrue(request.getSourceBackedArrangeEvidence().isEmpty());
    }

    public void testCoverageRoutesSharedHelperThroughClassEngineAndRemeasuresExactCandidate() throws Exception {
        enumProject();
        var result = background(() -> service(true).runCoverageLoop(getProject(), source,
                candidate(ENUM_TEST, "convert"), ENUM_TEST, () -> false, CoverageProgressListener.NONE));
        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), CoverageStatus.PASSED, report.getStatus());
        assertEquals(1, classRepairs.get()); assertEquals(0, methodRepairs.get());
        assertEquals(3, report.getGenerated().getExecution().getSucceeded());
        assertEquals(1, report.getRepairRounds());
        assertTrue(report.getCandidateEvidence().matches(com.casc.unittestagent.util.CodeFingerprint.sha256(
                result.getGeneratedTestFile().getContent()), com.casc.unittestagent.util.CodeFingerprint.sha256(source.getText())));
    }

    public void testSourceProofCannotAuthorizeChangingAnAssertion() throws Exception {
        enumProject(); malicious = true;
        var result = background(() -> service(true).runRuntimeValidation(getProject(), source,
                candidate(ENUM_TEST, "convert"), ENUM_TEST, () -> false, CoverageProgressListener.NONE));
        assertFalse(result.getRuntimeValidationReport().getStatus() == ClassJUnitStatus.PASSED);
        assertEquals(ENUM_TEST, result.getGeneratedTestFile().getContent());
        assertEquals(1, result.getRuntimeValidationReport().getCandidateRejections().size());
        assertEquals("ORACLE_CONTRACT", result.getRuntimeValidationReport().getCandidateRejections().get(0).stage());
    }

    public void testProvenInlineEncodingChangeRetainsOracleAndRealSut() throws Exception {
        enumProject();
        String initial = ENUM_TEST.replace("codeOf(Format.FIRST)", "Format.FIRST.name()")
                .replace("codeOf(Format.SECOND)", "Format.SECOND.getCode()");
        var llm = new LlmConfig(); llm.setEnabled(true); llm.setMaxCompileRepairRounds(0);
        var coverage = new CoverageConfig(); coverage.setMaxRepairRounds(1); coverage.setStrictOracleGate(true);
        var pipeline = new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) { throw new AssertionError("Repair only"); }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                assertFalse(request.getSourceBackedArrangeEvidence().isEmpty());
                assertTrue(request.getSourceBackedArrangeHelpers().isEmpty());
                var response = repair(); response.setRepairScope("METHOD_ONLY");
                response.setTestCode(initial.replace("Format.FIRST.name()", "Format.FIRST.getCode()")); return response;
            }
        }).withLlmConfig(llm).withCoverageConfig(coverage);
        var result = background(() -> pipeline.runRuntimeValidation(getProject(), source,
                candidate(initial, "convert"), initial, () -> false, CoverageProgressListener.NONE));
        assertEquals(1, result.getRuntimeValidationReport().getInitialExecution().getFailed());
        assertEquals(result.getRuntimeValidationReport().getMessage(), ClassJUnitStatus.PASSED, result.getRuntimeValidationReport().getStatus());
        assertEquals(3, result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
    }

    public void testContainsFixtureCanBeRepairedInsideCoverageWithoutChangingExpectedCardinality() throws Exception {
        filterProject();
        var result = background(() -> service(false).runCoverageLoop(getProject(), source,
                candidate(FILTER_TEST, "query"), FILTER_TEST, () -> false, CoverageProgressListener.NONE));
        var report = result.getCoverageReport();
        assertEquals(report.getMessage(), CoverageStatus.PASSED, report.getStatus());
        assertEquals(1, methodRepairs.get()); assertEquals(0, classRepairs.get());
        assertEquals(1, report.getGenerated().getExecution().getSucceeded());
        assertTrue(result.getGeneratedTestFile().getContent().contains("assertEquals(1, actual.getData().size())"));
        assertEquals(FILTER_SOURCE, source.getText());
    }

    private UnitTestGenerationService service(boolean enumeration) {
        var llm = new LlmConfig(); llm.setEnabled(true); llm.setMaxCompileRepairRounds(0);
        var coverage = new CoverageConfig(); coverage.setMaxRounds(0); coverage.setMaxRepairRounds(1);
        coverage.setLineThreshold(0); coverage.setBranchThreshold(0); coverage.setStrictOracleGate(true);
        return new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(), new ProjectCompileVerifier(), ignored -> new LlmClient() {
            @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) { throw new AssertionError("No generation in repair regression"); }
            @Override public LlmGenerationResponse repairClassTest(LlmGenerationRequest request) {
                classRepairs.incrementAndGet(); assertTrue(enumeration);
                assertFalse(request.getSourceBackedArrangeEvidence().isEmpty());
                assertEquals(List.of("codeOf"), request.getSourceBackedArrangeHelpers());
                String fixed = ENUM_TEST.replace("return format.name();", "return format.getCode();");
                if (malicious) fixed = fixed.replace("Integer.valueOf(1)", "Integer.valueOf(99)");
                var response = repair(); response.setRepairScope("METHOD_ONLY"); response.setTestCode(fixed); return response;
            }
            @Override public LlmGenerationResponse improveCoverage(LlmGenerationRequest request) {
                methodRepairs.incrementAndGet(); assertFalse(enumeration);
                assertFalse(request.getSourceBackedArrangeEvidence().isEmpty());
                var response = repair();
                String fixed = FILTER_TEST.replace("other-needle", "other-device");
                var method = com.github.javaparser.StaticJavaParser.parse(fixed).findAll(com.github.javaparser.ast.body.MethodDeclaration.class)
                        .stream().filter(item -> item.getNameAsString().equals("filtered")).findFirst().orElseThrow();
                var patch = new LlmMethodPatch(); patch.setMethodName("filtered"); patch.setMethodCode(method.toString());
                response.setMethodPatches(List.of(patch)); return response;
            }
        }).withLlmConfig(llm).withCoverageConfig(coverage);
    }

    private static LlmGenerationResponse repair() {
        var response = new LlmGenerationResponse(); response.setRepairDisposition("REPAIR_TEST");
        response.setOracleDecision("KEEP"); response.setOracleAuthority("NONE"); response.setOracleAuthorityRef("NONE");
        response.setDiagnosisRootCauseCategory("ASSERTION_VALUE_MISMATCH"); response.setDiagnosisEvidence(List.of("fixture input mismatch"));
        return response;
    }
    private GenerationResult candidate(String code, String method) {
        var result = new GenerationResult(); result.setMethodModel(new JavaSourceAnalyzer().analyze(sourceCode, method));
        result.setGeneratedByLlm(true);
        var file = new GeneratedTestFile(); file.setClassName("SubjectTest"); file.setFileName("SubjectTest.java");
        file.setPackageName("sample"); file.setContent(code); result.setGeneratedTestFile(file); return result;
    }
    private void enumProject() throws Exception { attach(ENUM_SOURCE, Map.of("Format.java", FORMAT)); }
    private void filterProject() throws Exception {
        attach(FILTER_SOURCE, Map.of(
                "Item.java", "package sample; public class Item { public String getName() { return null; } }",
                "Request.java", "package sample; public class Request { public String getName() { return null; } }",
                "Repository.java", "package sample; public interface Repository { java.util.List<Item> findAll(); }",
                "Result.java", "package sample; public class Result { private final java.util.List<Item> data; public Result(java.util.List<Item> data) { this.data=data; } public java.util.List<Item> getData() { return data; } }"));
    }
    private void attach(String code, Map<String, String> dependencies) throws Exception {
        sourceCode = code; Path sources = root.resolve("src/main/java"); Files.createDirectories(sources.resolve("sample"));
        Files.writeString(sources.resolve("sample/Subject.java"), code, StandardCharsets.UTF_8);
        for (var entry : dependencies.entrySet()) Files.writeString(sources.resolve("sample").resolve(entry.getKey()), entry.getValue(), StandardCharsets.UTF_8);
        var vfs = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sources); PsiTestUtil.addSourceRoot(getModule(), vfs);
        source = PsiManager.getInstance(getProject()).findFile(vfs.findFileByRelativePath("sample/Subject.java"));
    }
    private <T> T background(java.util.concurrent.Callable<T> action) throws Exception {
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            try { return action.call(); } catch (Exception ex) { throw new RuntimeException(ex); }
        }, new EmptyProgressIndicator())).get(180, TimeUnit.SECONDS);
    }
    @Override protected void tearDown() throws Exception {
        try {
            ApplicationManager.getApplication().runWriteAction(() -> ModuleRootModificationUtil.updateModel(getModule(), model -> {
                if (root != null) for (var entry : model.getContentEntries()) if (entry.getUrl().contains(root.getFileName().toString())) model.removeContentEntry(entry);
            }));
            super.tearDown();
        } finally { if (root != null) try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } }
    }
}
