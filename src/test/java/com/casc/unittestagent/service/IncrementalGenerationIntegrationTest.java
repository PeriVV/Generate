package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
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

/** Real javac and out-of-process JUnit. Only model responses are controlled. */
public class IncrementalGenerationIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final LightProjectDescriptor JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() { return JavaSdk.getInstance().createJdk("IncrementalJdk",System.getProperty("java.home"),false); }
    };
    private Path root; private PsiFile source;
    private final List<GenerationResult> published=new ArrayList<>();
    private final AtomicInteger calls=new AtomicInteger();
    private boolean corruptExtension;
    private boolean overgenerateFirst;
    private boolean overgenerateAlways;
    private boolean splitFirst;
    private boolean manyFirstCases;
    private boolean distinctScopeRetry;
    private boolean failFirstExtension;
    @Override protected LightProjectDescriptor getProjectDescriptor(){return JDK;}
    @Override protected void setUp() throws Exception {
        super.setUp(); IdeaTestUtil.setModuleLanguageLevel(getModule(),LanguageLevel.JDK_17,getTestRootDisposable());
        root=Files.createTempDirectory("unitmind-incremental-"); var path=Files.createDirectories(root.resolve("src/main/java/sample"));
        Files.writeString(path.resolve("Subject.java"),"package sample; public class Subject { public static int doubled(int n) { if (n < 0) throw new IllegalArgumentException(); return Math.multiplyExact(n,2); } }");
        var vfs=LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path.getParent()); PsiTestUtil.addSourceRoot(getModule(),vfs);
        source=PsiManager.getInstance(getProject()).findFile(vfs.findFileByRelativePath("sample/Subject.java"));
    }
    public void testFirstPassingGroupIsPublishedBeforeExtensionAndRevisionsOwnTheirSnapshots() throws Exception {
        var result=runWorkflow();
        assertEquals(result.getWarnings().toString(),ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(3,calls.get()); assertEquals(3,published.size());
        assertEquals(1,published.get(0).getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(5,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(5,result.getIncrementalReport().getCompleted().size()); assertTrue(result.getIncrementalReport().getPending().isEmpty());
        assertEquals(CoverageStatus.NOT_RUN,result.getCoverageReport().getStatus());
        var revision=result.getIncrementalReport().getRevisions().get(0); String original=revision.snapshot().getGeneratedTestFile().getContent();
        published.get(0).getGeneratedTestFile().setContent("edited live review draft");
        revision.snapshot().getGeneratedTestFile().setContent("edited revision copy");
        assertEquals(original,revision.snapshot().getGeneratedTestFile().getContent());
        assertEquals(1,com.casc.unittestagent.validation.JUnitTestInventory.methods(original).size());
        assertTrue(result.getWorkflowReport().getFirstReadyMillis() >= 0);
        var other=GenerationSnapshotFactory.generationCandidate(result); other.getMethodModel().setMethodId("sample.Subject#other(int)");
        GenerationContextPlanner.prepare(getProject(),other,source.getText(),"Subject.java",result.getFixturePlan().environmentHash());
        assertFalse(other.getFixturePlan().verifiedFixtureHash().isBlank());
        assertEquals(List.of("sample.Subject#doubled(int)"),other.getFixturePlan().verifiedMethods());
        assertEquals(ValidationStatus.NOT_RUN,other.getValidationResult().getStatus());
        other.getMockStrategy().setMockFields(List.of("changed policy"));
        GenerationContextPlanner.prepare(getProject(),other,source.getText(),"Subject.java",result.getFixturePlan().environmentHash());
        assertTrue(other.getFixturePlan().verifiedFixtureHash().isBlank());
    }
    public void testRejectedExtensionKeepsPassingRevisionAndUnfinishedScenes() throws Exception {
        corruptExtension=true; var result=runWorkflow();
        assertEquals(ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(1,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(4,result.getIncrementalReport().getPending().size());
        assertNotNull(result.getIncrementalReport().getRejectedCandidate());
        assertEquals(1,result.getIncrementalReport().getRevisions().size());
        assertTrue(result.getIncrementalReport().getStopReason().contains("保留最近通过版本"));
        assertTrue(IncrementalGenerationService.passed(getProject(),result));
    }
    public void testOneSceneCanPublishSeveralConcreteCasesWithoutScopeRetry() throws Exception {
        splitFirst=true;var result=runWorkflow();
        assertEquals(3,calls.get());assertEquals(2,published.get(0).getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(6,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(2,result.getIncrementalReport().getCaseMappings().get(result.getScenarios().get(0).getScenarioId()).size());
        assertTrue(result.getIncrementalReport().getPending().isEmpty());
    }
    public void testThirteenSameSceneCasesAreNotRejectedByAnArbitraryGroupLimit() throws Exception {
        manyFirstCases=true;var result=runWorkflow();assertEquals(ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(3,calls.get());assertEquals(13,published.get(0).getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(13,result.getIncrementalReport().getCaseMappings().get(result.getScenarios().get(0).getScenarioId()).size());
    }
    public void testBothScopeRejectedPayloadsAreKeptAndLatestDiagnosisMatchesVisibleCode() throws Exception {
        overgenerateAlways=true;distinctScopeRetry=true;var result=runWorkflow();
        assertEquals(2,result.getIncrementalReport().getRejectedCandidates().size());
        assertTrue(result.getGeneratedTestFile().getContent().contains("differentRetryExtra"));
        assertEquals(result.getGeneratedTestFile().getContent(),result.getIncrementalReport().getRejectedCandidate().snapshot().getGeneratedTestFile().getContent());
        assertEquals(0,result.getRuntimeValidationReport().getFinalExecution().getFound());
    }
    public void testFailedExtensionDoesNotBlockIndependentRemainingScene() throws Exception {
        failFirstExtension=true;var result=runWorkflow();
        assertEquals(3,calls.get());assertEquals(ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(2,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertEquals(3,result.getIncrementalReport().getBlocked().size());assertEquals(3,result.getIncrementalReport().getPending().size());
        assertTrue(result.getGeneratedTestFile().getContent().contains("doubledCase4"));
        assertFalse(result.getGeneratedTestFile().getContent().contains("doubledCase1"));
        assertTrue(result.getIncrementalReport().getRejectedCandidate().snapshot().getGeneratedTestFile().getContent().contains("doubledCase1"));
    }
    public void testUnselectedFailingExtraIsRejectedBeforeRuntimeAndScopeRetryIsBounded() throws Exception {
        overgenerateFirst=true;var result=runWorkflow();
        assertEquals(ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(4,calls.get());assertEquals(5,result.getRuntimeValidationReport().getFinalExecution().getSucceeded());
        assertNotNull(result.getIncrementalReport().getRejectedCandidate());
        var rejected=result.getIncrementalReport().getRejectedCandidate().snapshot();
        assertTrue(rejected.getGeneratedTestFile().getContent().contains("unselectedExtra"));
        assertEquals(0,rejected.getRuntimeValidationReport().getFinalExecution().getFound());
        assertFalse(result.getGeneratedTestFile().getContent().contains("unselectedExtra"));
        assertTrue(result.getWarnings().stream().anyMatch(w->w.contains("重试一次")));
    }
    public void testRepeatedScopeViolationStopsWithoutRunningUnselectedTests() throws Exception {
        overgenerateAlways=true;var result=runWorkflow();
        assertEquals(2,calls.get());assertTrue(published.isEmpty());
        assertEquals(ClassJUnitStatus.TEST_FAILED,result.getRuntimeValidationReport().getStatus());
        assertEquals(0,result.getRuntimeValidationReport().getFinalExecution().getFound());
        assertTrue(result.getIncrementalReport().getStopReason().contains("未执行业务 JUnit"));
    }
    public void testExplicitRepairFixesCompileFailureAndPreservesOracle() throws Exception {
        compileRepair(false);
    }
    public void testExplicitCompileRepairCannotChangeExpectedValue() throws Exception {
        compileRepair(true);
    }
    private void compileRepair(boolean changeOracle) throws Exception {
        String broken="package sample; class SubjectTest { @org.junit.jupiter.api.Test void existing(){ UndeclaredType actual=Subject.doubled(2); org.junit.jupiter.api.Assertions.assertEquals(4,actual); }}";
        String fixed=broken.replace("UndeclaredType","int");
        var llm=new LlmConfig();llm.setEnabled(true);llm.setMaxCompileRepairRounds(2);
        var count=new AtomicInteger();
        var service=new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(),new ProjectCompileVerifier(),ignored -> request -> {
            count.incrementAndGet();assertFalse(request.getCompilerDiagnostics().isEmpty());
            var response=new LlmGenerationResponse();response.setTestCode(changeOracle?fixed.replace("assertEquals(4,","assertEquals(999,"):fixed);return response;
        }).withLlmConfig(llm);
        var result=background(() -> {
            var input=service.analyzeTargetMethod(getProject(),source,"sample.Subject#doubled(int)");
            var file=new GeneratedTestFile();file.setPackageName("sample");file.setClassName("SubjectTest");file.setFileName("SubjectTest.java");file.setContent(broken);input.setGeneratedTestFile(file);
            return new UnitTestWorkflowService(service).repairCandidate(getProject(),source,input,broken,()->false,null);
        });
        assertEquals(result.getWarnings().toString(),1,count.get());
        assertEquals(result.getRuntimeValidationReport().getMessage()+result.getWarnings(),changeOracle?ClassJUnitStatus.TEST_FAILED:ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertTrue(result.getGeneratedTestFile().getContent().contains("assertEquals(4,"));
        if(changeOracle)assertEquals(broken,result.getGeneratedTestFile().getContent());
    }
    public void testEvidenceResumeRunsJUnitWithoutStartingCoverageAndScopesAuthority() throws Exception {
        String wrong="package sample; class SubjectTest { @org.junit.jupiter.api.Test void existing(){ org.junit.jupiter.api.Assertions.assertEquals(999,Subject.doubled(2)); }}";
        var llm=new LlmConfig();llm.setEnabled(true);var config=new CoverageConfig();config.setMaxRepairRounds(2);config.setStrictOracleGate(false);config.setMaxEvidenceResumes(2);
        var count=new AtomicInteger();
        var service=new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(),new ProjectCompileVerifier(),ignored -> new LlmClient(){
            public LlmGenerationResponse generateUnitTest(LlmGenerationRequest r){throw new AssertionError("Evidence recovery must not regenerate");}
            public LlmGenerationResponse improveCoverage(LlmGenerationRequest r){throw new AssertionError("Evidence recovery must not start coverage");}
            public LlmGenerationResponse repairClassTest(LlmGenerationRequest r){
                var response=new LlmGenerationResponse();boolean resume=count.incrementAndGet()>1;
                response.setRepairDisposition(resume?"REPAIR_TEST":"INCONCLUSIVE");response.setOracleDecision(resume?"CORRECT":"KEEP");
                response.setOracleAuthority(resume?"USER_REQUIREMENT":"NONE");response.setOracleAuthorityRef(resume?"USER_REQUIREMENT:0":"NONE");
                response.setDiagnosisRootCauseCategory("ASSERTION_VALUE_MISMATCH");response.setDiagnosisEvidence(List.of("specific user expectation needed"));
                if(resume){assertEquals(List.of("existing"),r.getScenarios().get(0).getEvidenceScopedFailingTests());response.setTestCode(wrong.replace("assertEquals(999,","assertEquals(4,"));response.setRepairScope("METHOD_ONLY");}
                return response;
            }
        }).withLlmConfig(llm).withCoverageConfig(config);
        var result=background(() -> {
            var input=service.analyzeTargetMethod(getProject(),source,"sample.Subject#doubled(int)");input.setScenarios(new ArrayList<>());
            var file=new GeneratedTestFile();file.setPackageName("sample");file.setClassName("SubjectTest");file.setFileName("SubjectTest.java");file.setContent(wrong);input.setGeneratedTestFile(file);
            service.runRuntimeValidation(getProject(),source,input,wrong,()->false,null);
            assertEquals(ClassJUnitStatus.NEEDS_REVIEW,input.getRuntimeValidationReport().getStatus());
            return new UnitTestWorkflowService(service).resumeWithEvidence(getProject(),source,input,wrong,"Requirement R1: doubled(2) returns 4.",()->false,null);
        });
        assertEquals(result.getRuntimeValidationReport().getMessage(),ClassJUnitStatus.PASSED,result.getRuntimeValidationReport().getStatus());
        assertEquals(2,count.get());assertEquals(1,result.getEvidenceResumeCount());assertEquals(CoverageStatus.NOT_RUN,result.getCoverageReport().getStatus());
    }
    private <T>T background(java.util.concurrent.Callable<T> action) throws Exception {
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            try{return action.call();}catch(Exception ex){throw new RuntimeException(ex);}
        },new EmptyProgressIndicator())).get(120,TimeUnit.SECONDS);
    }
    private GenerationResult runWorkflow() throws Exception {
        var llm=new LlmConfig(); llm.setEnabled(true); llm.setIncrementalGeneration(true); llm.setMaxCompileRepairRounds(0); llm.setFallbackToRuleBased(false);
        var config=new CoverageConfig();config.setMaxRepairRounds(0);config.setMaxRounds(0);
        var service=new UnitTestGenerationService(new ProjectSymbolSnapshotBuilder(),new ProjectCompileVerifier(),ignored -> request -> {
            int number=calls.incrementAndGet();
            boolean scopeRetry=request.getUserInstruction()!=null && request.getUserInstruction().contains("SCENARIO_SCOPE");
            if(scopeRetry)assertTrue("Scope mismatch must be fixed before publishing",published.isEmpty());
            else if(number>1)assertFalse("Publish a passing revision before appending",published.isEmpty());
            String before=request.getExistingTestCodeSummary();
            if(scopeRetry)before="";
            StringBuilder code=new StringBuilder(before==null || before.isBlank() ? "package sample; class SubjectTest {\n" : before.substring(0,before.lastIndexOf('}')));
            for(var scene:request.getScenarios()) {
                int n=Integer.parseInt(scene.getInputValues().get("n"));
                code.append("@org.junit.jupiter.api.Test void ").append(scene.getMethodNameEn()).append("() { org.junit.jupiter.api.Assertions.assertEquals(").append(2*n).append(", Subject.doubled(").append(n).append(")); }\n");
            }
            if(splitFirst && number==1)code.append("@org.junit.jupiter.api.Test void ").append(request.getScenarios().get(0).getMethodNameEn()).append("__anotherInput(){org.junit.jupiter.api.Assertions.assertEquals(18,Subject.doubled(9));}\n");
            if(manyFirstCases && number==1)for(int i=10;i<22;i++)code.append("@org.junit.jupiter.api.Test void ").append(request.getScenarios().get(0).getMethodNameEn()).append("__case").append(i)
                    .append("(){org.junit.jupiter.api.Assertions.assertEquals(").append(i*2).append(",Subject.doubled(").append(i).append("));}\n");
            if(overgenerateAlways || overgenerateFirst && number==1)code.append("@org.junit.jupiter.api.Test void unselectedExtra(){org.junit.jupiter.api.Assertions.assertEquals(999,Subject.doubled(0));}\n");
            code.append("}\n"); String text=code.toString();
            if(distinctScopeRetry && scopeRetry)text=text.replace("unselectedExtra","differentRetryExtra");
            if(corruptExtension && number>1) text=text.replace("assertEquals(0,", "assertEquals(999,");
            if(failFirstExtension && number==2)text=text.replace("assertEquals(2,","assertEquals(999,");
            var response=new LlmGenerationResponse();response.setTestCode(text);return response;
        }).withLlmConfig(llm).withCoverageConfig(config);
        return ApplicationManager.getApplication().executeOnPooledThread(() -> ProgressManager.getInstance().runProcess(() -> {
            var input=service.analyzeTargetMethod(getProject(),source,"sample.Subject#doubled(int)");
            var scenes=new ArrayList<TestScenario>();
            for(int i=0;i<5;i++){var s=new TestScenario();s.setType(i==0?"NORMAL":"BOUNDARY");s.setMethodNameEn("doubledCase"+i);s.setName("case"+i);s.setInputValues(Map.of("n",String.valueOf(i)));s.setExpectedAssertions(List.of("returns "+(2*i)));scenes.add(s);}
            input.setScenarios(scenes);
            return new UnitTestWorkflowService(service).generateAndValidate(getProject(),source,input,()->false,null,false,published::add);
        },new EmptyProgressIndicator())).get(120,TimeUnit.SECONDS);
    }
    @Override protected void tearDown() throws Exception {
        try { ApplicationManager.getApplication().runWriteAction(() -> ModuleRootModificationUtil.updateModel(getModule(),model -> {
            if(root!=null)for(var entry:model.getContentEntries())if(entry.getUrl().contains(root.getFileName().toString()))model.removeContentEntry(entry);
        })); super.tearDown(); }
        finally {if(root!=null)try(var paths=Files.walk(root)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
}
