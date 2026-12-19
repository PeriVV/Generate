package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public class BatchTargetCollectorTest extends LightJavaCodeInsightFixtureTestCase {
    public void testSameLineTopLevelClassesKeepTheirOwnTargetsAndSkippedReasons() {
        var source = myFixture.addFileToProject("batch/Combined.java", "package batch; "
                + "class First { int f(){return 1;} } class Second { int f(){return 2;} } "
                + "class OnlyHelpers { private void setup(){} } interface Contract { void run(); }");
        var collected = new BatchTargetCollector().collectDetailed(getProject(), List.of(source.getVirtualFile()), () -> false);
        assertEquals(List.of("batch.First#f()", "batch.Second#f()"),
                collected.targets().stream().map(target -> target.methodSignature()).toList());
        assertTrue(collected.skipped().toString(), collected.skipped().stream()
                .anyMatch(reason -> reason.contains("OnlyHelpers") && reason.contains("setup") && reason.contains("private")));
        assertTrue(collected.skipped().stream().anyMatch(reason -> reason.contains("Contract")));
        var second = collected.targets().get(1);
        var result = new UnitTestGenerationService().analyzeTargetMethod(getProject(), source, second.methodSignature());
        assertEquals(second.sourceHash(), result.getMethodModel().getAnalyzedSourceHash());
        assertTrue(result.getMethodModel().getMethodBodyText().contains("return 2;"));
    }

    public void testCancellationDuringMethodScanDoesNotReturnPartialTargets() {
        var source = myFixture.addFileToProject("Batch.java", "class Batch { int a(){return 1;} int b(){return 2;} }");
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        try {
            new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> checks.incrementAndGet() >= 4);
            fail("Cancellation during a large file scan must propagate");
        } catch (ProcessCanceledException expected) { }
    }

    public void testSameLineOverloadsAreCollectedAndAnalyzedByExactIdentity() {
        var source = myFixture.addFileToProject("batch/Overloaded.java", "package batch; class Overloaded { int v; Overloaded(){} int f(int x){return x+1;} String f(String x){return x.trim();} int getV(){return v;} void setV(int x){v=x;} private int hidden(){return 2;} public String toString(){return \"x\";} }");
        var collection = new BatchTargetCollector().collectDetailed(getProject(), List.of(source.getVirtualFile()), () -> false);
        assertEquals(Set.of("batch.Overloaded#f(int)", "batch.Overloaded#f(String)"), collection.targets().stream().map(t -> t.methodSignature()).collect(Collectors.toSet()));
        assertTrue(collection.skipped().toString(), collection.skipped().size() >= 4);
        for (var target : collection.targets()) {
            var result = new UnitTestGenerationService().analyzeTargetMethod(getProject(), source, target.methodSignature());
            assertEquals(target.methodSignature(), result.getMethodModel().getMethodId());
            assertEquals(target.sourceHash(), result.getMethodModel().getAnalyzedSourceHash());
            assertEquals(target.methodSignature().endsWith("(int)") ? "int" : "String", result.getMethodModel().getParameters().get(0).getType());
        }
    }

    public void testUncommittedDocumentChangesInvalidateSourceAndAreUsedOnRecollection() {
        var source = myFixture.addFileToProject("Fresh.java", "class Fresh { int f(int x){ return x+1; } }");
        var collector = new BatchTargetCollector(); var target = collector.collect(getProject(), List.of(source.getVirtualFile()), () -> false).get(0);
        var resolved = BatchTargetCollector.resolveSource(getProject(), target.sourcePath());
        assertNotNull(resolved);
        assertEquals(source.getVirtualFile().getUrl(), resolved.getUrl());
        assertTrue(BatchTargetCollector.isCurrent(getProject(), target));
        var document = FileDocumentManager.getInstance().getDocument(source.getVirtualFile()); assertNotNull(document);
        assertSame(document, FileDocumentManager.getInstance().getDocument(resolved));
        WriteCommandAction.runWriteCommandAction(getProject(), () -> document.setText("class Fresh { int f(int x){ return x+2; } int g(){return 3;} }"));
        assertFalse(BatchTargetCollector.isCurrent(getProject(), target));
        assertEquals(CodeFingerprint.sha256(document.getText()), BatchTargetCollector.currentSourceHash(getProject(), source.getVirtualFile().getPath()));
        var recollected = collector.collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        assertEquals(2, recollected.size()); assertFalse(target.sourceHash().equals(recollected.get(0).sourceHash()));
    }

    public void testTestAndOutputSelectionsAreExcludedAndDuplicatesAreDeduplicated() {
        var good = myFixture.addFileToProject("prod/Real.java", "class Real { int f(){return 1;} }");
        var test = myFixture.addFileToProject("src/test/java/TestSubject.java", "class TestSubject { int f(){return 1;} }");
        var generated = myFixture.addFileToProject("generated/Generated.java", "class Generated { int f(){return 1;} }");
        var output = myFixture.addFileToProject("build/Output.java", "class Output { int f(){return 1;} }");
        var targets = new BatchTargetCollector().collect(getProject(), List.of(good.getVirtualFile(),good.getVirtualFile(),test.getVirtualFile(),generated.getVirtualFile(),output.getVirtualFile()), () -> false);
        assertEquals(1,targets.size()); assertEquals("Real#f()",targets.get(0).methodSignature());
    }

    public void testTooManyMethodsAreRejectedWithoutSilentTruncationAndCancellationPropagates() {
        var code = new StringBuilder("class TooMany {");
        for (int i=0;i<=BatchTargetCollector.MAX_TARGETS;i++) code.append("int m").append(i).append("(){return ").append(i).append(";}");
        code.append('}'); var source = myFixture.addFileToProject("TooMany.java",code.toString());
        try { new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> true); fail(); }
        catch (ProcessCanceledException expected) { }
        try { new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false); fail(); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("500")); }
    }
}
