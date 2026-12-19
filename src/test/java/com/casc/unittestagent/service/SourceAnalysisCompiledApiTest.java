package com.casc.unittestagent.service;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.*;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.util.concurrency.AppExecutorUtil;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

public class SourceAnalysisCompiledApiTest extends LightJavaCodeInsightFixtureTestCase {
    public void testRetryAcrossFilesUsesTheResolvedOverloadAndItsDeclaredException() {
        myFixture.addClass("""
                package remote;
                public interface CatalogClient {
                    String lookup(String key) throws java.io.IOException;
                    String lookup(int key);
                }
                """);
        var file = myFixture.configureByText("Catalog.java", """
                package app;
                import remote.CatalogClient;
                class Catalog {
                    private CatalogClient client;
                    String fetch(String key) throws java.io.IOException {
                        try { return client.<caret>lookup(key); }
                        catch (java.io.IOException first) { return client.lookup(key); }
                    }
                }
                """);
        var service = new UnitTestGenerationService();
        var result = service.analyzeMethod(getProject(), file, myFixture.getEditor());
        service.planScenarios(result);
        service.planMockStrategy(result);
        String code = service.generateRuleBasedTestFile(result).getContent();
        assertEquals(code, 3, result.getScenarios().size());
        assertTrue(code, code.contains("when(client.lookup(key)).thenThrow(attempt1Failure).thenReturn("));
        assertTrue(code, code.contains("assertSame(attempt2Failure, assertThrows(java.io.IOException.class"));
        assertTrue(code, code.contains("verify(client, times(2)).lookup(key);"));
    }

    public void testBatchBindsSameLineTypesWithIdenticalSimpleNames() {
        myFixture.addClass("package first; public class Token {}");
        myFixture.addClass("package second; public class Token {}");
        var file = myFixture.configureByText("Subject.java", "class Subject { "
                + "int size(first.Token value) { return 1; } int size(second.Token value) { return 2; } }");
        var result = new UnitTestGenerationService().analyzeTargetMethod(getProject(), file, "Subject#size(second.Token)");
        assertEquals("(Lsecond/Token;)I", result.getMethodModel().getJvmDescriptor());
        assertEquals(List.of("second.Token"), result.getSymbolSnapshot().getTargetMethod().getParameterTypes());
    }

    public void testEditorAndBatchBindTheSelectedSameLineOverload() {
        var file = myFixture.configureByText("Subject.java",
                "class Subject {\n\tint size(int[] values) { return 1; } int size(int[]... groups) { return <caret>groups.length; }\n}");
        var service = new UnitTestGenerationService();
        var editorResult = service.analyzeMethod(getProject(), file, myFixture.getEditor());
        assertEquals("Subject#size(int[][])", editorResult.getMethodModel().getMethodId());
        assertEquals("int[][]", editorResult.getMethodModel().getParameters().get(0).getType());
        assertTrue(editorResult.getMethodModel().getMethodBodyText().contains("groups.length"));
        var batchResult = service.analyzeTargetMethod(getProject(), file, "Subject#size(int[][])");
        for (var result : List.of(editorResult, batchResult)) {
            assertEquals("size", result.getSymbolSnapshot().getTargetMethod().getName());
            assertTrue(result.getSymbolSnapshot().getTargetMethod().isVarArgs());
            assertEquals("([[I)I", result.getMethodModel().getJvmDescriptor());
        }
    }

    public void testSourceWriteCancelsPsiSearchAndRejectsTheOldAnalysis() throws Exception {
        var source = myFixture.configureByText("Subject.java", "class Subject { int score(int n) { return n + 1; } }");
        var enteredSearch = new AtomicBoolean();
        var builder = new ProjectSymbolSnapshotBuilder() {
            @Override
            public ProjectSymbolSnapshot build(Project project, PsiFile file, int caretOffset, MethodModel method) {
                enteredSearch.set(true);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (System.nanoTime() < deadline) {
                    ProgressManager.checkCanceled();
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
                throw new AssertionError("PSI search did not yield to the pending write");
            }
        };
        var service = new SourceAnalysisService(builder, () -> false);
        var future = AppExecutorUtil.getAppExecutorService().submit(
                () -> service.analyzeTargetMethod(getProject(), source, "Subject#score(int)"));
        try {
            PlatformTestUtil.waitWithEventsDispatching("PSI search", enteredSearch::get, 10);
            WriteCommandAction.runWriteCommandAction(getProject(), () -> {
                var document = myFixture.getEditor().getDocument();
                document.setText("class Subject { int score(int n) { return n + 2; } }");
                PsiDocumentManager.getInstance(getProject()).commitDocument(document);
            });
            PlatformTestUtil.waitWithEventsDispatching("stale source rejection", future::isDone, 10);
            try {
                future.get();
                fail("Analysis must reject the source revision replaced by the write");
            } catch (ExecutionException expected) {
                assertTrue(expected.toString(), expected.getCause() instanceof IllegalStateException);
                assertTrue(expected.toString(), expected.getCause().getMessage().contains("已修改"));
            }
        } finally {
            future.cancel(true);
        }
    }

    public void testUnresolvedPsiChainUsesProvenNestedMemberTypes() {
        String source = """
                package sample;
                public class Controller {
                    private final Config config;
                    public Controller(Config config) { this.config = config; }
                    public String key() { return config.getRsa().getPublicKey(); }
                }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "key");
        var config = new TypeSymbol(); config.setQualifiedName("sample.Config");
        config.getMethods().add(member("getRsa", "sample.Config.Rsa"));
        var rsa = new TypeSymbol(); rsa.setQualifiedName("sample.Config.Rsa"); rsa.getMethods().add(member("getPublicKey", "java.lang.String"));
        var snapshot = new ProjectSymbolSnapshot(); snapshot.setTypes(List.of(config, rsa));
        var analysis = new SourceAnalysisService(new ProjectSymbolSnapshotBuilder(), () -> false);
        var returns = analysis.chainedCallReturnTypes(getProject(), method, snapshot);
        assertTrue(returns.toString(), returns.stream().anyMatch(s -> s.contains("sample.Config.Rsa")));
        assertTrue(returns.toString(), returns.stream().anyMatch(s -> s.contains("java.lang.String")));
        assertFalse(returns.toString(), returns.stream().anyMatch(s -> s.contains("UNKNOWN")));
        var contexts = analysis.enrichChainCallContexts(getProject(), method, snapshot);
        assertTrue(contexts.stream().anyMatch(c -> c.getMethodName().equals("getRsa") && c.getReturnType().equals("sample.Config.Rsa")));
    }
    private CallableSymbol member(String name, String returned) {
        var member = new CallableSymbol(); member.setName(name); member.setReturnType(returned); member.setEvidenceSource("COMPILED_CLASS"); return member;
    }
}
