package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.ui.step.TestCodeStepPanel;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import java.util.Set;

/** Reviews own their source and method identity, independently of the main editor and draft. */
public class BatchReviewStateTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String GUIDANCE = "验证空白输入边界，并保留原有异常契约。";
    private static final TestStrategySelection STRATEGIES = new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE, TestStrategy.EXCEPTION_PATHS));
    private UnitMindToolWindowPanel main;
    private UnitMindToolWindowPanel review;
    public void testClosingDuringPureMeasurementDoesNotRestoreAnInfiniteRunningState() throws Exception {
        var source=myFixture.configureByText("Stop.java","class Stop { static int f(int n){return n+1;} }");
        var result=draft(source,"Stop#f(int)","class StopTest { void draft(){} }");
        result.getValidationResult().setStatus(ValidationStatus.PASSED);
        result.getValidationResult().setCodeHash(com.casc.unittestagent.util.CodeFingerprint.sha256(result.getGeneratedTestFile().getContent()));
        result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.PASSED);result.getCoverageReport().setStatus(CoverageStatus.RUNNING);
        review=new UnitMindToolWindowPanel(getProject());review.openBatchResult(source,result);
        var selected=new java.util.concurrent.atomic.AtomicReference<GenerationResult>();
        write(review,"coverageRunning",true);review.bindReview((draft,busy)->selected.set(draft),hash->{});
        review.dispose();
        assertEquals(CoverageStatus.CANCELLED,selected.get().getCoverageReport().getStatus());
        assertEquals(ClassJUnitStatus.PASSED,selected.get().getRuntimeValidationReport().getStatus());
    }
    public void testSourceEditAfterFirstReadyCancelsGenerationAndRevokesLateCallbacks() throws Exception {
        var source=myFixture.configureByText("Changed.java","class Changed { static int f(int n){return n+1;} }");
        var result=draft(source,"Changed#f(int)","class ChangedTest { void draft(){} }");
        review=new UnitMindToolWindowPanel(getProject());review.openBatchResult(source,result);
        write(review,"generationInFlight",true);write(review,"generationStatus",GenerationStatus.SUCCESS);
        int old=(Integer)read(review,"analysisSequence");
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),()->myFixture.getEditor().getDocument().setText("class Changed { static int f(int n){return n+2;} }"));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertFalse((Boolean)read(review,"generationInFlight"));assertTrue((Integer)read(review,"analysisSequence")>old);
        var called=new java.util.concurrent.atomic.AtomicBoolean();review.queueCurrentRequestUpdate(old,source,result,()->called.set(true));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();assertFalse(called.get());
        assertEquals(ClassJUnitStatus.STALE,current(review).getRuntimeValidationReport().getStatus());
    }
    public void testChoosingCandidateKeepsManualReviewDraftAndInvalidatesMissingProof() throws Exception {
        var source=myFixture.configureByText("Chosen.java","package review; class Chosen { int f(int n){return n+1;} }");
        var original=draft(source,"review.Chosen#f(int)","class ChosenTest { void first(){} }");
        review=new UnitMindToolWindowPanel(getProject());review.openBatchResult(source,original);
        String manual="class ChosenTest { void manualReview(){} }";editor(review).setCode(manual);
        var next=draft(source,"review.Chosen#f(int)","class ChosenTest { void anotherVersion(){} }");
        review.adoptCandidateVersion(next);
        assertTrue(editor(review).getCode().contains("anotherVersion"));
        var history=(java.util.List<?>)read(review,"reviewDraftHistory");assertEquals(1,history.size());
        assertEquals(manual,((GenerationResult)history.get(0)).getGeneratedTestFile().getContent());
        assertEquals(ValidationStatus.STALE,current(review).getValidationResult().getStatus());
    }

    @Override protected void tearDown() throws Exception {
        try {
            if (review != null) review.dispose();
            if (main != null) main.dispose();
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        } finally { super.tearDown(); }
    }

    public void testReanalysisKeepsReviewedOverloadWhenCaretIsInAnotherMethodOfSameFile() throws Exception {
        var source = myFixture.configureByText("Overloaded.java", "package review; class Overloaded { "
                + "int f(int value){return value+1;} String f(String value){return value.trim();} "
                + "int other(){<caret>return 42;} }");
        String targetId = "review.Overloaded#f(String)";
        var batchDraft = draft(source, targetId, "class OverloadedTest { void batchDraft(){} }");
        review = new UnitMindToolWindowPanel(getProject()); review.openBatchResult(source, batchDraft);
        assertEquals(targetId, current(review).getMethodModel().getMethodId());
        assertNull(read(review, "currentEditor"));
        assertEquals(targetId, read(review, "batchReviewMethodId"));
        reanalyze(review);
        assertReviewedTarget(review, source, targetId);
        assertEquals("String", current(review).getMethodModel().getParameters().get(0).getType());
        assertNull(current(review).getGeneratedTestFile()); // Static reanalysis never silently generates another draft.
        assertTrue(editor(review).getCode().isEmpty());
        // The fixed identity must survive subsequent analysis cycles as well.
        reanalyze(review); assertReviewedTarget(review, source, targetId);
    }

    public void testReviewAndReanalysisOfAnotherFileDoNotReplaceMainPanelsManualDraft() throws Exception {
        var target = myFixture.addFileToProject("review/Target.java", "package review; class Target { "
                + "int f(int value){return value+1;} String f(String value){return value.trim();} int second(){return 2;} }");
        var active = myFixture.configureByText("Active.java", "package review; class Active { int untouched(){<caret>return 77;} }");
        main = new UnitMindToolWindowPanel(getProject()); main.setCurrentContext(myFixture.getEditor(), active);
        var mainResult = draft(active, "review.Active#untouched()", "class ActiveTest { void original(){} }");
        call(main, "applyGenerationResult", new Class<?>[]{GenerationResult.class}, mainResult);
        String manual = "class ActiveTest { void userEditedMainDraft(){} }";
        editor(main).setCode(manual);
        String targetId = "review.Target#f(String)";
        review = new UnitMindToolWindowPanel(getProject());
        review.openBatchResult(target, draft(target, targetId, "class TargetTest { void reviewedDraft(){} }"));
        assertSame(mainResult, current(main)); assertEquals(manual, editor(main).getCode());
        editor(review).setCode("class TargetTest { void userEditedReviewOnly(){} }");
        assertEquals(manual, editor(main).getCode());
        reanalyze(review); assertReviewedTarget(review, target, targetId);
        assertSame(mainResult, current(main)); assertEquals("review.Active#untouched()", current(main).getMethodModel().getMethodId());
        assertSame(active, read(main, "currentPsiFile")); assertSame(myFixture.getEditor(), read(main, "currentEditor"));
        assertNull(read(main, "batchReviewMethodId")); assertEquals(manual, editor(main).getCode());
        assertSame(active, myFixture.getFile());
    }

    private void assertReviewedTarget(UnitMindToolWindowPanel panel, PsiFile source, String methodId) {
        var result = current(panel); assertNotNull(String.valueOf(read(panel, "lastError")), result);
        assertNotNull(result.getWarnings().toString(), result.getMethodModel());
        assertEquals(methodId, result.getMethodModel().getMethodId());
        assertEquals(STRATEGIES, result.getTestStrategies()); assertEquals(GUIDANCE, result.getGenerationGuidance());
        assertSame(source, read(panel, "currentPsiFile")); assertEquals(methodId, read(panel, "batchReviewMethodId"));
        assertNull(read(panel, "currentEditor")); assertEquals(GenerationStatus.IDLE, read(panel, "generationStatus"));
    }

    private void reanalyze(UnitMindToolWindowPanel panel) throws Exception {
        call(panel, "analyzeCurrentMethod", new Class<?>[0]);
        PlatformTestUtil.waitWithEventsDispatching(
                () -> "审阅方法重新分析未完成：" + read(panel, "generationStatus") + "; " + read(panel, "lastError"),
                () -> read(panel, "generationStatus") != GenerationStatus.RUNNING, 20);
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
    }

    private GenerationResult draft(PsiFile source, String methodId, String code) {
        String owner = methodId.substring(0, methodId.indexOf('#')); String className = owner.substring(owner.lastIndexOf('.') + 1);
        var method = new JavaSourceAnalyzer().analyzeClass(source.getText(), className, -1).getMethods().stream()
                .filter(candidate -> methodId.equals(candidate.getMethodId())).findFirst().orElseThrow();
        var result = new GenerationResult(); result.setMethodModel(method); result.setTestStrategies(STRATEGIES); result.setGenerationGuidance(GUIDANCE);
        var file = new GeneratedTestFile(); file.setClassName(className + "Test"); file.setFileName(className + "Test.java"); file.setPackageName("review"); file.setContent(code);
        result.setGeneratedTestFile(file); return result;
    }
    private GenerationResult current(UnitMindToolWindowPanel panel) { return (GenerationResult)read(panel, "generationResult"); }
    private TestCodeStepPanel editor(UnitMindToolWindowPanel panel) {
        try {
            write(panel, "currentStepIndex", 3);
            call(panel, "showCurrentStep", new Class<?>[0]);
            return (TestCodeStepPanel) read(panel, "testCodeStepPanel");
        } catch (Exception error) { throw new AssertionError(error); }
    }
    private Object read(UnitMindToolWindowPanel panel, String name) {
        try { var field = UnitMindToolWindowPanel.class.getDeclaredField(name); field.setAccessible(true); return field.get(panel); }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private void write(UnitMindToolWindowPanel panel,String name,Object value)throws Exception {var field=UnitMindToolWindowPanel.class.getDeclaredField(name);field.setAccessible(true);field.set(panel,value);}
    private Object call(UnitMindToolWindowPanel panel, String name, Class<?>[] types, Object... values) throws Exception {
        var method = UnitMindToolWindowPanel.class.getDeclaredMethod(name, types); method.setAccessible(true); return method.invoke(panel, values);
    }
}
