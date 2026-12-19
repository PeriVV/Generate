package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.BatchStaleSourceException;
import com.casc.unittestagent.batch.BatchSession;
import com.casc.unittestagent.batch.BatchStatus;
import com.casc.unittestagent.batch.BatchItemStatus;
import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.service.GenerationSnapshotFactory;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.TestCodeValidator;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.testFramework.PlatformTestUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class BatchGenerationProcessorTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String SOURCE = "class Range { static int adjust(int n){ if(n < 0) throw new IllegalArgumentException(); return n+1; } }";

    public void testRealSessionRunsTwoIsolatedGenerationPipelinesConcurrently() throws Exception {
        String batchSource = "class Range { static int addOne(int n){return n+1;} static int twice(int n){return n*2;} }";
        var source = myFixture.addFileToProject("Range.java", batchSource);
        var targets = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        assertEquals(2, targets.size());
        var entered = new CountDownLatch(2); var crossedBarrier = new AtomicInteger();
        var actualTestExecutions = new AtomicInteger(); var createdServices = new AtomicInteger();
        var generationThreads = ConcurrentHashMap.<Long>newKeySet();
        var indicators = ConcurrentHashMap.<com.intellij.openapi.progress.ProgressIndicator>newKeySet();
        var requests = new ConcurrentLinkedQueue<LlmGenerationRequest>(); var models = new ConcurrentLinkedQueue<String>();
        var strategies = new TestStrategySelection(Set.of(TestStrategy.EQUIVALENCE_PARTITIONING));
        String guidance = "每个方法分别保留输入1与期望值2，隔离测试脚手架。";
        var config = new LlmConfig(); config.setEnabled(true); config.setModel("current-model-frozen-for-parallel-batch");
        config.setFallbackToRuleBased(false); config.setMaxCompileRepairRounds(0);
        TestCodeValidator realExecutionValidator = (project, file, generated, code) -> {
            try {
                String fixture = code.replace("RangeTest", "FixtureTest") + "\n" + batchSource;
                var evidence = Path.of(System.getProperty("unitmind.test.reportRoot"), "phase3-1.0.59", "parallel-e2e", UUID.randomUUID().toString());
                var execution = FixtureExecutor.run(fixture, evidence);
                if (!execution.green()) throw new IllegalStateException("真实批量候选未通过 javac/JUnit：" + execution.evidence());
                actualTestExecutions.addAndGet(execution.passed());
                var validation = ValidationResult.status(ValidationStatus.PASSED);
                validation.setCodeHash(CodeFingerprint.sha256(code)); return validation;
            } catch (Exception failure) { throw new IllegalStateException("批量真实执行验证失败", failure); }
        };
        var processor = new BatchGenerationProcessor(getProject(), config, cancelled -> {
            createdServices.incrementAndGet();
            return new GenerationOnlyService(new ProjectSymbolSnapshotBuilder(), realExecutionValidator, frozen -> {
                models.add(frozen.getModel());
                return request -> {
                    var indicator = com.intellij.openapi.progress.ProgressManager.getInstance().getProgressIndicator();
                    if (indicator == null) throw new IllegalStateException("真实并行任务缺少 IDE 进度上下文。");
                    indicators.add(indicator);
                    requests.add(request); generationThreads.add(Thread.currentThread().getId());
                    entered.countDown();
                    if (!entered.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("两个真实任务未同时进入生成，不能宣称批量并行通过。");
                    crossedBarrier.incrementAndGet();
                    var response = new LlmGenerationResponse();
                    response.setTestCode("import org.junit.jupiter.api.Test; import static org.junit.jupiter.api.Assertions.*; class RangeTest { @Test void shouldReturnTwo(){ assertEquals(2, Range."
                            + request.getMethodName() + "(1)); } }");
                    return response;
                };
            }, cancelled);
        });
        // The queued workers must continue using the model captured when this processor was created.
        config.setModel("changed-after-batch-construction"); config.setEnabled(false);
        try (var session = new BatchSession(targets, 2, 2, strategies, guidance, processor, snapshot -> {})) {
            session.start();
            PlatformTestUtil.waitWithEventsDispatching(() -> "真实并行批量未完成：" + session.snapshot(),
                    () -> session.snapshot().status() == BatchStatus.COMPLETED, 20);
            assertEquals(session.snapshot().toString(), 0L, entered.getCount()); assertEquals(2, crossedBarrier.get());
            assertEquals(2, generationThreads.size()); assertEquals(2, createdServices.get());
            assertEquals("两个worker必须拥有独立的IDE进度上下文", 2, indicators.size());
            assertEquals("两份候选都必须实际编译并运行", 2, actualTestExecutions.get());
            assertEquals("每个目标仅发起一次初始生成", 2, requests.size());
            assertTrue("生成和潜在修复客户端均应使用冻结配置", models.size() >= 2);
            assertTrue(models.toString(), models.stream().allMatch("current-model-frozen-for-parallel-batch"::equals));
            assertEquals(Set.of("Range#addOne(int)", "Range#twice(int)"), requests.stream().map(LlmGenerationRequest::getMethodId).collect(java.util.stream.Collectors.toSet()));
            for (var request : requests) {
                assertEquals(guidance, request.getGenerationGuidance()); assertEquals(strategies, request.getTestStrategies());
            }
            for (var item : session.snapshot().items()) {
                assertEquals(item.message(), BatchItemStatus.COMPILED, item.status());
                assertEquals(ValidationStatus.PASSED, item.validationStatus());
                // This generation-specific fixture intentionally leaves the new runtime pipeline NOT_RUN; it cannot prove VERIFIED.
                assertEquals(ClassJUnitStatus.NOT_RUN, item.junitStatus());
                var result = session.result(item.target().id()); assertNotNull(result);
                assertTrue(result.getWarnings().toString(), result.isGeneratedByLlm());
                assertFalse(result.isRuleBasedFallback());
                assertEquals(item.target().methodSignature(), result.getMethodModel().getMethodId());
                assertEquals(guidance, result.getGenerationGuidance()); assertEquals(strategies, result.getTestStrategies());
                assertTrue(result.getValidationResult().isPassedFor(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent())));
            }
        }
        assertEquals(batchSource, source.getText()); assertNull(myFixture.findFileInTempDir("RangeTest.java"));
    }

    public void testCancellationTokenCancelsDeepIdeProgressQueries() throws Exception {
        var source = myFixture.addFileToProject("Range.java", SOURCE);
        var target = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false).get(0);
        var requested = new java.util.concurrent.atomic.AtomicBoolean();
        var entered = new CountDownLatch(1);
        var deepIndicator = new java.util.concurrent.atomic.AtomicReference<com.intellij.openapi.progress.ProgressIndicator>();
        var processor = new BatchGenerationProcessor(getProject(), new LlmConfig(), cancelled -> new UnitTestGenerationService(cancelled) {
            @Override public boolean preflightEnvironment(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile source,
                    GenerationResult result, java.util.function.BooleanSupplier c, com.casc.unittestagent.coverage.CoverageProgressListener p) { return true; }

            @Override public GenerationResult generateArtifacts(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile file, GenerationResult result) {
                var indicator = com.intellij.openapi.progress.ProgressManager.getInstance().getProgressIndicator();
                if (indicator == null) throw new IllegalStateException("缺少IDE进度上下文");
                deepIndicator.set(indicator); entered.countDown();
                while (true) {
                    // Observe only platform progress cancellation here: the user token is not read
                    // by this simulated deep PSI query, and the test never interrupts the worker.
                    com.intellij.openapi.progress.ProgressManager.checkCanceled();
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                    if (Thread.currentThread().isInterrupted()) throw new ProcessCanceledException();
                }
            }
        });
        try (var session = new BatchSession(List.of(target), 1, 1, TestStrategySelection.defaults(), "",
                (job, guidance, strategies, cancelled) -> processor.process(job, guidance, strategies,
                        () -> requested.get() || cancelled.getAsBoolean()), snapshot -> {})) {
            session.start();
            PlatformTestUtil.waitWithEventsDispatching(() -> "未进入真实后台生成：" + session.snapshot(),
                    () -> entered.getCount() == 0, 20);
            requested.set(true);
            PlatformTestUtil.waitWithEventsDispatching(() -> "取消未传播至IDE深层查询：" + session.snapshot(),
                    () -> session.snapshot().status() == BatchStatus.COMPLETED, 20);
            assertNotNull(deepIndicator.get()); assertTrue(deepIndicator.get().isCanceled());
            assertEquals(BatchItemStatus.CANCELLED, session.snapshot().items().get(0).status());
            assertFalse(session.snapshot().items().get(0).hasResult());
        } finally { requested.set(true); }
    }

    public void testRuleCandidateCompilesAndReallyRunsWithoutWritingProjectFiles() throws Exception {
        var source = myFixture.addFileToProject("Range.java",SOURCE);
        var target = new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false).get(0);
        var created = new AtomicInteger(); var config = new LlmConfig(); config.setEnabled(false);
        var processor = new BatchGenerationProcessor(getProject(),config,cancelled -> {
            created.incrementAndGet();
            return new GenerationOnlyService(new ProjectSymbolSnapshotBuilder(), passingValidator(), ignored -> { throw new AssertionError("规则批次不应调用模型"); }, cancelled);
        });
        var strategy = new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE));
        var result = processor.process(target,"检查临界点，保留源码异常契约。",strategy,()->false);
        assertEquals(1,created.get()); assertEquals(strategy,result.getTestStrategies());
        assertEquals("检查临界点，保留源码异常契约。",result.getGenerationGuidance());
        assertNotNull(result.getGeneratedTestFile());
        assertTrue(result.getValidationResult().isPassedFor(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent())));
        String code = result.getGeneratedTestFile().getContent().replace("RangeTest","FixtureTest")+"\n"+SOURCE;
        var execution = FixtureExecutor.run(code, Files.createTempDirectory("unitmind-batch-rules-"));
        assertTrue(execution.evidence(),execution.green());
        assertNull(myFixture.findFileInTempDir("RangeTest.java")); assertEquals(SOURCE,source.getText());
        assertEquals(result.getGenerationGuidance(), GenerationSnapshotFactory.generationCandidate(result).getGenerationGuidance());
    }

    public void testGuidanceAndFrozenCurrentModelReachInitialGenerationAndCompileRepair() throws Exception {
        var source = myFixture.addFileToProject("Range.java",SOURCE);
        var target = new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false).get(0);
        var requests = new ArrayList<LlmGenerationRequest>(); var models = new ArrayList<String>();
        String fixed = "import org.junit.jupiter.api.Test; import static org.junit.jupiter.api.Assertions.*; class RangeTest { @Test void shouldAdjust(){ assertEquals(2, Range.adjust(1)); } }";
        String broken = fixed.replace("assertEquals(2", "missing(); assertEquals(2");
        var config = new LlmConfig(); config.setEnabled(true); config.setModel("current-model-snapshot"); config.setMaxCompileRepairRounds(2);
        TestCodeValidator validator = (project,file,generated,code) -> {
            var result = ValidationResult.status(code.contains("missing()") ? ValidationStatus.FAILED : ValidationStatus.PASSED);
            result.setCodeHash(CodeFingerprint.sha256(code));
            if (code.contains("missing()")) result.setDiagnostics(List.of(new CompileDiagnostic("ERROR","CANNOT_FIND_SYMBOL","missing",1,1,"missing()",true)));
            return result;
        };
        var processor = new BatchGenerationProcessor(getProject(),config,cancelled -> new GenerationOnlyService(
                new ProjectSymbolSnapshotBuilder(),validator, snapshot -> {
            models.add(snapshot.getModel());
            return new LlmClient() {
                @Override public LlmGenerationResponse generateUnitTest(LlmGenerationRequest request) {
                    requests.add(request); var response = new LlmGenerationResponse(); response.setTestCode(broken); return response;
                }
                @Override public LlmGenerationResponse repairUnitTest(LlmGenerationRequest request) {
                    requests.add(request); var response = new LlmGenerationResponse(); response.setTestCode(fixed); return response;
                }
            };
        },cancelled));
        config.setModel("changed-after-batch-start"); config.setEnabled(false);
        var strategies = new TestStrategySelection(Set.of(TestStrategy.EQUIVALENCE_PARTITIONING));
        var result = processor.process(target,"优先检查合法输入，保留期望值2。",strategies,()->false);
        assertTrue(result.getWarnings().toString(),requests.size()>=2);
        assertTrue(models.toString(),models.stream().allMatch("current-model-snapshot"::equals));
        for (var request : requests) {
            assertEquals(strategies,request.getTestStrategies()); assertEquals("优先检查合法输入，保留期望值2。",request.getGenerationGuidance());
            var builder = new LlmPromptBuilder();
            for (String prompt : List.of(builder.userPrompt(request),builder.repairPrompt(request),builder.coveragePrompt(request))) {
                assertTrue(prompt,prompt.contains("generationGuidance")); assertTrue(prompt,prompt.contains("保留期望值2"));
            }
        }
        assertNotNull(result.getGeneratedTestFile());
        assertTrue(result.getValidationResult().getDiagnostics().toString(),result.getValidationResult().isPassedFor(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent())));
        var execution = FixtureExecutor.run(result.getGeneratedTestFile().getContent().replace("RangeTest","FixtureTest")+"\n"+SOURCE,
                Files.createTempDirectory("unitmind-batch-guidance-"));
        assertTrue(execution.evidence(),execution.green());
    }

    public void testChangedSourceAndCancellationCannotPublishAnOldCandidate() throws Exception {
        var source = myFixture.addFileToProject("Range.java",SOURCE);
        var target = new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false).get(0);
        assertTrue(BatchTargetCollector.isCurrent(getProject(), target));
        var config = new LlmConfig();
        var processor = new BatchGenerationProcessor(getProject(),config,cancelled -> {
            throw new AssertionError("过期或取消任务不得创建生成服务");
        });
        try { processor.process(target,"",TestStrategySelection.defaults(),()->true); fail(); }
        catch (ProcessCanceledException expected) { }
        var document = FileDocumentManager.getInstance().getDocument(source.getVirtualFile()); assertNotNull(document);
        WriteCommandAction.runWriteCommandAction(getProject(),()->document.setText(SOURCE.replace("n+1","n+2")));
        try { processor.process(target,"",TestStrategySelection.defaults(),()->false); fail(); }
        catch (BatchStaleSourceException expected) { assertTrue(expected.getMessage().contains("源码已改变")); }
    }

    public void testSourceEditDuringGenerationRejectsTheCompletedCandidate() throws Exception {
        var source = myFixture.addFileToProject("Range.java",SOURCE);
        var target = new BatchTargetCollector().collect(getProject(),List.of(source.getVirtualFile()),()->false).get(0);
        var document = FileDocumentManager.getInstance().getDocument(source.getVirtualFile()); assertNotNull(document);
        var enteredGeneration = new java.util.concurrent.atomic.AtomicBoolean();
        var processor = new BatchGenerationProcessor(getProject(),new LlmConfig(),cancelled -> new UnitTestGenerationService(cancelled) {
            @Override public boolean preflightEnvironment(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile source,
                    GenerationResult result, java.util.function.BooleanSupplier c, com.casc.unittestagent.coverage.CoverageProgressListener p) { return true; }

            @Override public GenerationResult generateArtifacts(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile file, GenerationResult result) {
                enteredGeneration.set(true);
                WriteCommandAction.runWriteCommandAction(project,()->document.setText(SOURCE.replace("n+1","n+2")));
                var generated = new GeneratedTestFile(); generated.setContent("class RangeTest {}"); result.setGeneratedTestFile(generated);
                return result;
            }
        });
        try { processor.process(target,"",TestStrategySelection.defaults(),()->false); fail(); }
        catch (BatchStaleSourceException expected) { assertTrue(expected.getMessage().contains("源码已改变")); }
        assertTrue("必须实际进入生成后才能验证完成时的过期门禁", enteredGeneration.get());
    }

    private TestCodeValidator passingValidator() {
        return (project,file,generated,code) -> { var result = ValidationResult.status(ValidationStatus.PASSED); result.setCodeHash(CodeFingerprint.sha256(code)); return result; };
    }

    /** These focused generation tests use a mocked execution boundary; full-pipeline tests use real JVM/JaCoCo separately. */
    private static final class GenerationOnlyService extends UnitTestGenerationService {
        @Override public boolean preflightEnvironment(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile source,
                GenerationResult result, java.util.function.BooleanSupplier cancelled, com.casc.unittestagent.coverage.CoverageProgressListener progress) { return true; }

        private GenerationOnlyService(ProjectSymbolSnapshotBuilder symbols, TestCodeValidator validator, LlmClientFactory factory,
                                      java.util.function.BooleanSupplier cancelled) { super(symbols, validator, factory, cancelled); }
        @Override public GenerationResult runRuntimeValidation(com.intellij.openapi.project.Project project, com.intellij.psi.PsiFile source,
                GenerationResult result, String code, java.util.function.BooleanSupplier cancelled,
                com.casc.unittestagent.coverage.CoverageProgressListener progress) { return result; }
    }
}
