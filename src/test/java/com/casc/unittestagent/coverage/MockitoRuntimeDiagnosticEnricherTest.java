package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.RuntimeFailurePhase;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class MockitoRuntimeDiagnosticEnricherTest extends TestCase {
    public void testRealStrictStubsAndVerificationUseSeparateCallAndFailureLocations() throws Exception {
        String code = """
                package sample;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.extension.ExtendWith;
                import org.mockito.Mock;
                import static org.mockito.Mockito.*;
                import org.mockito.junit.jupiter.MockitoExtension;
                @ExtendWith(MockitoExtension.class)
                class SubjectTest {
                    @Mock Subject.Repo repo;
                    @Test void verifyWrong() {
                        new Subject().lookup(repo);
                        verify(repo).query("expected", "two");
                    }
                    @Test void missing() {
                        new Subject().save(repo);
                        verify(repo).query("expected", "two");
                    }
                    @Test void zero() {
                        verify(repo).query("expected", "two");
                    }
                    @Test void strictStub() {
                        when(repo.query(eq("first"), anyString())).thenReturn("ok");
                        when(repo.query("second", "one")).thenReturn("ok");
                        new Subject().lookup(repo);
                    }
                }
                """;
        Path root = Files.createTempDirectory("unitmind-mockito-diagnostics-");
        try {
            var classes = Files.createDirectories(root.resolve("classes"));
            var libraries = BundledMockitoRuntime.libraries(17);
            var source = Files.writeString(root.resolve("Subject.java"), """
                    package sample;
                    public class Subject {
                        interface Repo { String query(String tenant, String id); void emit(String id); }
                        public String lookup(Repo repo) { return repo.query("actual", "two"); }
                        public void save(Repo repo) { repo.emit("done"); }
                    }
                    """);
            LocalCoverageClosureSupport.compile(source, classes, libraries);
            LocalCoverageClosureSupport.compile(Files.writeString(root.resolve("SubjectTest.java"), code), classes, libraries);
            var runtime = new ArrayList<>(libraries);
            runtime.add(classes.toFile());
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            try (var artifact = new CompiledTestArtifact(root, classes, "sample.SubjectTest", "sample.Subject",
                    java, runtime, List.of())) {
                var execution = new JacocoCoverageExecutor().executeTestsOnly(artifact, new CoverageConfig(), () -> false)
                        .getSnapshot().getExecution();
                assertEquals(execution.getOutput(), 4, execution.getFailed());
                var diagnostics = execution.getDiagnostics();
                MockitoRuntimeDiagnosticEnricher.enrich(diagnostics, code);
                var strict = diagnostic(diagnostics, "strictStub");
                assertEquals(strict.getMessage(), "MOCKITO_STRICT_STUBBING_MISMATCH", strict.getCategory());
                assertEquals(24, strict.getSourceLine());
                assertTrue(strict.getSourceSnippet().contains("new Subject().lookup(repo)"));
                assertTrue(strict.getSuggestion(), strict.getSuggestion().contains("实际调用 repo.query（Subject.java:4）"));
                assertTrue(strict.getSuggestion().contains("SubjectTest.java:22"));
                assertTrue(strict.getSuggestion().contains("SubjectTest.java:23"));
                assertFalse(strict.getSuggestion().contains("repo.query(null"));
                assertFalse(strict.getSuggestion().contains("LENIENT"));
                var wrong = diagnostic(diagnostics, "verifyWrong");
                assertEquals("MOCKITO_ARGUMENT_MISMATCH", wrong.getCategory());
                assertTrue(wrong.getSuggestion(), wrong.getSuggestion().contains("参数位置 [0]"));
                assertTrue(wrong.getSuggestion().contains("SubjectTest.java:12"));
                assertTrue(wrong.getSuggestion().contains("Subject.java:4"));
                assertEquals("", wrong.getExpectedValue());
                var missing = diagnostic(diagnostics, "missing");
                assertEquals("MOCKITO_WANTED_BUT_NOT_INVOKED", missing.getCategory());
                assertTrue(missing.getSuggestion(), missing.getSuggestion().contains("期望调用 repo.query"));
                assertTrue(missing.getSuggestion().contains("实际调用 repo.emit（Subject.java:5）"));
                assertEquals(-1, missing.getActualInvocationCount());
                var zero = diagnostic(diagnostics, "zero");
                assertEquals("MOCKITO_WANTED_BUT_NOT_INVOKED", zero.getCategory());
                assertEquals(0, zero.getActualInvocationCount());
                assertEquals(-1, zero.getExpectedInvocationCount());
                assertTrue(zero.getSuggestion().contains("同一实例"));
                assertTrue(zero.getMockWiringEvidence().isEmpty());
            }
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private static RuntimeDiagnostic diagnostic(List<RuntimeDiagnostic> diagnostics, String method) {
        return diagnostics.stream().filter(d -> d.getTestId().equals("sample.SubjectTest#" + method + "()"))
                .findFirst().orElseThrow();
    }

    public void testMockMakerAttachmentFailureIsAnEnvironmentFailureWithoutInventedTestLine() {
        String message = "Could not initialize plugin: interface org.mockito.plugins.MockMaker (alternate: null)";
        var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest#run()", "java.lang.IllegalStateException", message, """
                java.lang.IllegalStateException: Could not initialize plugin: interface org.mockito.plugins.MockMaker (alternate: null)
                    at org.mockito.internal.configuration.plugins.PluginLoader$1.invoke(PluginLoader.java:1)
                    at org.mockito.junit.jupiter.MockitoExtension.beforeEach(MockitoExtension.java:164)
                Caused by: org.mockito.exceptions.base.MockitoInitializationException:
                Could not initialize inline Byte Buddy mock maker.
                Caused by: java.lang.IllegalStateException: Could not self-attach to current VM using external process
                    at net.bytebuddy.agent.ByteBuddyAgent.installExternal(ByteBuddyAgent.java:672)
                """);
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), "class SubjectTest { void run() {} }");
        assertEquals("RUNTIME_DEPENDENCY_UNAVAILABLE", failure.getCategory());
        assertEquals(RuntimeFailurePhase.TEST_SETUP, failure.getFailurePhase());
        assertEquals(-1, failure.getSourceLine());
        assertEquals("", failure.getSourceSnippet());
        assertEquals("", failure.getProductionFrame());
        assertTrue(failure.getSuggestion().contains("Byte Buddy"));
        assertTrue(failure.getSuggestion().contains("附加代理"));
        assertTrue(failure.getRootCauseMessage().contains("self-attach"));
    }

    public void testMockMakerVersionConflictHasDistinctGuidanceAndKeepsBodyLocation() {
        var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest#run()", "java.lang.IllegalStateException",
                "Could not initialize plugin: interface org.mockito.plugins.MockMaker", """
                    at sample.SubjectTest.run(SubjectTest.java:1)
                Caused by: java.lang.IllegalArgumentException: Unsupported class file major version 77
                """);
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), "class SubjectTest { void run() {} }");
        assertEquals("RUNTIME_LINKAGE_VERSION_CONFLICT", failure.getCategory());
        assertEquals(1, failure.getSourceLine());
        assertFalse(failure.getSuggestion().contains("附加代理"));
        assertFalse(RuntimeFailurePhase.TEST_SETUP.equals(failure.getFailurePhase()));
    }

    public void testBusinessAssertionsQuotingMockitoErrorsKeepTheirOriginalMeaning() {
        for (String sample : List.of("Wanted but not invoked:", "Argument(s) are different! Wanted:",
                "Strict stubbing argument mismatch.", "when() requires an argument",
                "Could not initialize plugin: interface org.mockito.plugins.MockMaker")) {
            var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest#run()",
                    "org.opentest4j.AssertionFailedError", sample, sample);
            MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), "class SubjectTest {}");
            assertEquals(sample, "ASSERTION_FAILURE", failure.getCategory());
        }
    }

    public void testForeignAndRegistrationFramesCannotBecomeTheTestLocation() {
        var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest$Nested#run()",
                "org.mockito.exceptions.verification.WantedButNotInvoked", "Wanted but not invoked:", """
                -> at sample.SubjectTest$Nested.other(SubjectTest.java:2)
                    at foreign.SubjectTest$Nested.run(SubjectTest.java:3)
                    at app.module/sample.SubjectTest$Nested.run(SubjectTest.java:4)
                """);
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), "class SubjectTest {\n class Nested {\n\n void run() {}\n }\n}");
        assertEquals(4, failure.getSourceLine());
        assertEquals("void run() {}", failure.getSourceSnippet());
        assertTrue(failure.getTestFrame().contains("app.module/sample.SubjectTest$Nested.run"));
        assertEquals(-1, failure.getActualInvocationCount());
    }

    public void testMultilineArgumentReportKeepsOnlyBoundedCallLocations() {
        String details = """
                Argument(s) are different! Wanted:
                repo.query(
                    "expected",
                    "x"
                );
                -> at sample.SubjectTest.run(SubjectTest.java:5)
                Actual invocations have different arguments at positions [0, 1]:
                """ + "repo.query(\"unrelated object dump\", \"other\");\n-> at sample.Subject.act(Subject.java:17)\n".repeat(20);
        var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest#run()",
                "org.mockito.exceptions.verification.opentest4j.ArgumentsAreDifferent", "short", details);
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), "class SubjectTest {}");
        assertTrue(failure.getSuggestion().contains("参数位置 [0, 1]"));
        assertTrue(failure.getSuggestion().contains("期望调用 repo.query（SubjectTest.java:5）"));
        assertTrue(failure.getSuggestion().contains("实际调用 repo.query（Subject.java:17）"));
        assertFalse(failure.getSuggestion().contains("object dump"));
        assertTrue(failure.getSuggestion().length() < 300);
        assertEquals(details, failure.getFailureDetails());
        assertEquals(-1, failure.getSourceLine());
    }

    public void testMissingInvocationDoesNotBorrowAnUnrelatedPreflightFinding() {
        var failure = JacocoCoverageExecutor.runtimeDiagnostic("sample.SubjectTest#target()",
                "org.mockito.exceptions.misusing.MissingMethodInvocationException", "when() requires an argument",
                "at sample.SubjectTest.target(SubjectTest.java:7)");
        String code = """
                import org.mockito.*;
                import static org.mockito.Mockito.when;
                class SubjectTest {
                    @InjectMocks Subject subject;
                    @Mock Repo repo;
                    void other() { when(subject.load()).thenReturn(null); }
                    void target() { when(repo.load()).thenReturn(null); }
                }
                """;
        assertTrue(CoverageCandidatePreflight.inspect(code).stream().anyMatch(d -> d.getLine() == 6));
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(failure), code);
        assertEquals(7, failure.getSourceLine());
        assertTrue(failure.getSourceSnippet().contains("when(repo.load())"));
        assertFalse(failure.getSourceSnippet().contains("subject.load"));
    }

    public void testMatcherOriginsAreSourceCheckedWithoutChangingJUnitIdentityOrDetectionFrame() {
        String source = "package sample; class T { void origin() { real.call(any()); } void detected() {} }";
        var diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.T#detected()");
        diagnostic.setExceptionType("org.mockito.exceptions.misusing.InvalidUseOfMatchersException");
        diagnostic.setMessage("Misplaced or misused argument matcher detected here:\n-> at sample.T.origin(T.java:1)");
        diagnostic.setStackTrace(List.of("-> at sample.T.origin(T.java:1)",
                "at org.mockito.junit.jupiter.MockitoExtension.beforeEach(MockitoExtension.java:1)",
                "at sample.T.detected(T.java:1)"));
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), source);
        assertEquals("sample.T#detected()", diagnostic.getTestId());
        assertTrue(diagnostic.getTestFrame().contains("T.detected("));
        assertEquals(com.casc.unittestagent.model.RuntimeFailurePhase.TEST_SETUP, diagnostic.getFailurePhase());
        assertEquals(1, diagnostic.getOriginLocations().size());
        assertEquals("sample.T#origin()", diagnostic.getOriginLocations().get(0).testId());
    }

    public void testMatcherOriginsDoNotGuessFromForeignOrStaleSourceOrOtherExceptions() {
        for (String marker : List.of("other.T.origin(T.java:1)", "sample.T.missing(T.java:1)", "sample.T.origin(T.java:900)")) {
            var diagnostic = new RuntimeDiagnostic();
            diagnostic.setTestId("sample.T#detected()");
            diagnostic.setExceptionType("org.mockito.exceptions.misusing.InvalidUseOfMatchersException");
            diagnostic.setMessage("Misplaced or misused argument matcher detected here:\n-> at " + marker);
            MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), "package sample; class T { void origin() { real.call(any()); } }");
            assertTrue(marker, diagnostic.getOriginLocations().isEmpty());
        }
        var domain = new RuntimeDiagnostic(); domain.setExceptionType("java.lang.IllegalArgumentException");
        domain.setMessage("-> at sample.T.origin(T.java:1)");
        MockitoRuntimeDiagnosticEnricher.enrich(List.of(domain), "package sample; class T { void origin() {} }");
        assertTrue(domain.getOriginLocations().isEmpty());
    }

    public void testEnrichesGenericDomainFailureWithTestSourceLocation() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#shouldWork()");
        diagnostic.setExceptionType("java.lang.IllegalArgumentException");
        diagnostic.setMessage("invalid aggregate");
        diagnostic.setStackTrace(List.of(
                "at sample.Subject.run(Subject.java:12)",
                "at sample.SubjectTest.shouldWork(SubjectTest.java:5)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class SubjectTest {
                    void helper() {}
                    @Test
                    void shouldWork() {
                        new Subject().run();
                    }
                }
                """);

        assertEquals("DOMAIN_PRECONDITION_FAILURE", diagnostic.getCategory());
        assertEquals(5, diagnostic.getSourceLine());
        assertTrue(diagnostic.getSourceSnippet().contains("new Subject().run"));
        assertFalse(diagnostic.getSuggestion().isBlank());
    }

    public void testLinksMissingInvocationToIllegalWhenSource() {
        String code = """
                import org.mockito.InjectMocks;
                import static org.mockito.Mockito.when;
                class VisitControllerTest {
                    @InjectMocks VisitController controller;
                    void shouldThrow() { when(controller.load()).thenReturn(null); }
                }
                """;
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.VisitControllerTest#shouldThrow()");
        diagnostic.setExceptionType("org.mockito.exceptions.misusing.MissingMethodInvocationException");
        diagnostic.setMessage("when() requires an argument which has to be 'a method call on a mock'");
        diagnostic.setStackTrace(List.of(
                "at org.mockito.Mockito.when(Mockito.java:1)",
                "at sample.VisitControllerTest.shouldThrow(VisitControllerTest.java:5)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), code);

        assertEquals("MOCKITO_MISSING_METHOD_INVOCATION", diagnostic.getCategory());
        assertEquals(5, diagnostic.getSourceLine());
        assertTrue(diagnostic.getSourceSnippet().contains("when(controller.load())"));
        assertTrue(diagnostic.getSuggestion().contains("@Mock 依赖"));
    }

    public void testProvidesGenericAdviceForUnstubabbleMethodOnKnownMock() {
        String code = """
                import org.mockito.Mock;
                import static org.mockito.Mockito.when;
                class VisitControllerTest {
                    @Mock Visit visit;
                    void shouldThrow() { when(visit.finalValue()).thenReturn(null); }
                }
                """;
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setExceptionType("org.mockito.exceptions.misusing.MissingMethodInvocationException");
        diagnostic.setStackTrace(List.of(
                "at sample.VisitControllerTest.shouldThrow(VisitControllerTest.java:5)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), code);

        assertEquals(5, diagnostic.getSourceLine());
        assertTrue(diagnostic.getSuggestion().contains("private/final/native"));
    }

    public void testClassifiesWrongReturnTypeAndRecommendsSafeSpyStubbing() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#shouldWork()");
        diagnostic.setExceptionType("org.mockito.exceptions.misusing.WrongTypeOfReturnValue");
        diagnostic.setMessage("Boolean cannot be returned by cost(); cost() should return int");
        diagnostic.setStackTrace(List.of(
                "at sample.SubjectTest.shouldWork(SubjectTest.java:6)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class SubjectTest {
                    void helper() {}
                    @Test
                    void shouldWork() {
                        when(subject.matches()).thenReturn(true);
                    }
                }
                """);

        assertEquals("MOCKITO_WRONG_RETURN_TYPE", diagnostic.getCategory());
        assertEquals(6, diagnostic.getSourceLine());
        assertTrue(diagnostic.getSuggestion().contains("doReturn"));
        assertTrue(diagnostic.getSuggestion().contains("真实方法签名"));
    }

    public void testClassifiesReflectiveAssertThrowsMismatch() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("org.jsoup.nodes.AttributeTest#shouldHandleBoundaryValues()");
        diagnostic.setExceptionType("org.opentest4j.AssertionFailedError");
        diagnostic.setMessage("Unexpected exception type thrown, expected: <java.lang.NullPointerException> "
                + "but was: <java.lang.reflect.InvocationTargetException>");
        diagnostic.setExpectedExceptionType("java.lang.NullPointerException");
        diagnostic.setActualExceptionType("java.lang.reflect.InvocationTargetException");
        diagnostic.setRootCauseType("java.lang.NullPointerException");
        diagnostic.setStackTrace(List.of(
                "at org.jsoup.nodes.AttributeTest.shouldHandleBoundaryValues(AttributeTest.java:12)",
                "Caused by: java.lang.reflect.InvocationTargetException",
                "Caused by: java.lang.NullPointerException"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class AttributeTest {
                    @Test
                    void shouldHandleBoundaryValues() {
                        assertThrows(NullPointerException.class, () -> method.invoke(attribute, (Object) null));
                    }
                }
                """);

        assertEquals("ASSERT_THROWS_WRAPPED_BY_REFLECTION", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("getCause"));
        assertTrue(diagnostic.getSuggestion().contains("不要把期望类型改成"));
    }

    public void testClassifiesExpectedExceptionNotThrownWithoutCallingItFixtureFailure() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.ProcessServiceTest#rejectsAtConcurrentLimit()");
        diagnostic.setExceptionType("org.opentest4j.AssertionFailedError");
        diagnostic.setMessage("Expected java.lang.IllegalStateException to be thrown, but nothing was thrown.");
        diagnostic.setExpectedExceptionType("java.lang.IllegalStateException");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class ProcessServiceTest {
                    @Test void rejectsAtConcurrentLimit() {
                        assertThrows(IllegalStateException.class, () -> service.start());
                    }
                }
                """);

        assertEquals("ASSERTION_EXPECTED_EXCEPTION_NOT_THROWN", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("完整生产类源码"));
        assertTrue(diagnostic.getSuggestion().contains("不得归类为 Fixture 缺失"));
    }

    public void testClassifiesContradictoryNoInteractionsOracle() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#returnsEarly()");
        diagnostic.setExceptionType("org.mockito.exceptions.verification.NoInteractionsWanted");
        diagnostic.setMessage("No interactions wanted here");
        diagnostic.setFailureDetails("But found this interaction on mock 'dao': dao.findById(\"a\")");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class SubjectTest {
                    @Test void returnsEarly() {
                        verify(dao).findById("a");
                        verifyNoInteractions(dao);
                    }
                }
                """);

        assertEquals("MOCKITO_NO_INTERACTIONS_CONTRADICTION", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("verifyNoMoreInteractions"));
    }

    public void testClassifiesGeneratedAssertionValueMismatchForOracleAdjudication() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("org.jsoup.nodes.DocumentTypeTest#shouldHandleBoundaryValues()");
        diagnostic.setExceptionType("org.opentest4j.AssertionFailedError");
        diagnostic.setExpectedValue("<!DOCTYPE html>");
        diagnostic.setActualValue("<!DOCTYPE html PUBLIC>");
        diagnostic.setMessage("expected: <<!DOCTYPE html>> but was: <<!DOCTYPE html PUBLIC>>");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class DocumentTypeTest {
                    @Test void shouldHandleBoundaryValues() {
                        assertEquals("<!DOCTYPE html>", type.outerHtml());
                    }
                }
                """);

        assertEquals("ASSERTION_VALUE_MISMATCH", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("仲裁契约"));
    }

    public void testClassifiesMockitoInvocationCountMismatchFromFullFailureDetails() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("org.jsoup.nodes.DocumentTypeTest#shouldHandleBoundaryValues()");
        diagnostic.setExceptionType("org.mockito.exceptions.verification.TooManyActualInvocations");
        diagnostic.setMessage("quietAppendable.append(\" \" );");
        diagnostic.setFailureDetails("""
                quietAppendable.append(" ");
                Wanted 1 time:
                -> at org.jsoup.nodes.DocumentTypeTest.shouldHandleBoundaryValues(DocumentTypeTest.java:57)
                But was 2 times:
                -> at org.jsoup.nodes.DocumentType.outerHtmlHead(DocumentType.java:98)
                -> at org.jsoup.nodes.DocumentType.outerHtmlHead(DocumentType.java:100)
                """);
        diagnostic.setStackTrace(java.util.List.of(
                "at org.jsoup.nodes.DocumentTypeTest.shouldHandleBoundaryValues(DocumentTypeTest.java:57)",
                "at org.jsoup.nodes.DocumentType.outerHtmlHead(DocumentType.java:98)"));

        MockitoRuntimeDiagnosticEnricher.enrich(java.util.List.of(diagnostic), """
                class DocumentTypeTest {
                    @Test void shouldHandleBoundaryValues() {
                        verify(quietAppendable, times(1)).append(" ");
                    }
                }
                """);

        assertEquals("MOCKITO_INVOCATION_COUNT_MISMATCH", diagnostic.getCategory());
        assertEquals(1, diagnostic.getExpectedInvocationCount());
        assertEquals(2, diagnostic.getActualInvocationCount());
        assertTrue(diagnostic.getSuggestion().contains("times(n)"));
        assertTrue(diagnostic.getSuggestion().contains("生产源码"));
        assertTrue(diagnostic.getSuggestion().contains("不得删除 verify"));
    }

    public void testClassifiesDoNothingOnNonVoidMethod() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#shouldLoad()");
        diagnostic.setExceptionType("org.mockito.exceptions.base.MockitoException");
        diagnostic.setFailureDetails("Only void methods can doNothing()!");
        diagnostic.setStackTrace(List.of(
                "at sample.SubjectTest.shouldLoad(SubjectTest.java:7)",
                "at sample.Subject.load(Subject.java:21)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), """
                class SubjectTest {
                    @Test
                    void shouldLoad() {
                        doNothing().when(repository).load();
                    }
                }
                """);

        assertEquals("MOCKITO_VOID_STUB_MISUSE", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("非 void 方法"));
        assertTrue(diagnostic.getTestFrame().contains("SubjectTest.java:7"));
        assertTrue(diagnostic.getProductionFrame().contains("Subject.java:21"));
    }

    public void testClassifiesArgumentMismatchUsingFullMockitoEvidence() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#shouldWrite()");
        diagnostic.setExceptionType("org.mockito.exceptions.verification.junit.ArgumentsAreDifferent");
        diagnostic.setMessage("Argument(s) are different! Wanted: append(\"x\") Actual: append(\"y\")");
        diagnostic.setFailureDetails("Wanted append(\"x\")\nActual append(\"y\")");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic),
                "class SubjectTest { @Test void shouldWrite() { verify(out).append(\"x\"); } }");

        assertEquals("MOCKITO_ARGUMENT_MISMATCH", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("Wanted/Actual"));
        assertTrue(diagnostic.getSuggestion().contains("返回值或状态断言"));
    }

    public void testClassifiesStaticMockRefusalAsForbiddenTarget() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setTestId("sample.SubjectTest#shouldMockSystem()");
        diagnostic.setExceptionType("org.mockito.exceptions.base.MockitoException");
        diagnostic.setMessage("It is not possible to mock static methods of class java.lang.System");
        diagnostic.setStackTrace(List.of(
                "at org.mockito.internal.MockitoCore.mockStatic(MockitoCore.java:1)",
                "at sample.SubjectTest.shouldMockSystem(SubjectTest.java:6)"));

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic),
                "class SubjectTest { @Test void shouldMockSystem() { mockStatic(System.class); } }");

        assertEquals("MOCKITO_STATIC_MOCK_FORBIDDEN_TARGET", diagnostic.getCategory());
        assertTrue(diagnostic.getSuggestion().contains("删除 mockStatic"));
        assertEquals(6, diagnostic.getSourceLine());
    }

    public void testClassifiesCannotInstrumentRefusalAsForbiddenTarget() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setExceptionType("org.mockito.exceptions.base.MockitoException");
        diagnostic.setMessage("Cannot instrument class java.lang.Thread because it is a JDK class");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic), "class SubjectTest { @Test void t() {} }");

        assertEquals("MOCKITO_STATIC_MOCK_FORBIDDEN_TARGET", diagnostic.getCategory());
    }

    public void testStaticMockRefusalDoesNotShadowAssertionFailures() {
        RuntimeDiagnostic diagnostic = new RuntimeDiagnostic();
        diagnostic.setExceptionType("org.opentest4j.AssertionFailedError");
        diagnostic.setMessage("expected: <2> but was: <1>");

        MockitoRuntimeDiagnosticEnricher.enrich(List.of(diagnostic),
                "class SubjectTest { @Test void v() { assertEquals(2, run()); } }");

        // 无 expected/actual 值字段时落入 ASSERTION_FAILURE；关键是未被静态 mock 分支抢占。
        assertEquals("ASSERTION_FAILURE", diagnostic.getCategory());
    }
}
