package com.casc.unittestagent.batch;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.generator.JUnitMockitoTestGenerator;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;
import java.util.*;
import java.util.concurrent.*;

public class BatchResultCopiesTest extends TestCase {
    public void testRealGeneratedAndExecutedResultRetainsEvidenceWithoutSharingMutableGraph() throws Exception {
        String source = "class Range { public static int choose(int n) {if(n < 1) throw new IllegalArgumentException(); return n;} }";
        var original = new GenerationResult(); original.setMethodModel(new JavaSourceAnalyzer().analyze(source, "choose"));
        original.setTestStrategies(new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)));
        original.setScenarios(new TestScenarioPlanner().plan(original.getMethodModel(), original.getTestStrategies()));
        var generator = new JUnitMockitoTestGenerator(); generator.setMockitoAvailable(false);
        var file = generator.generate(original.getMethodModel(), original.getScenarios(), new MockStrategy());
        file.setContent(file.getContent().replace("RangeTest", "FixtureTest") + "\n" + source); original.setGeneratedTestFile(file);
        var execution = FixtureExecutor.run(file.getContent(), java.nio.file.Files.createTempDirectory("unitmind-batch-copy-"));
        assertTrue(execution.evidence(), execution.green());
        var evidence = new CandidateEvidence(new CandidateIdentity(CodeFingerprint.sha256(source), CodeFingerprint.sha256(file.getContent()), "fixed-test-environment"), 7, Map.of("source", source));
        var validation = ValidationResult.status(ValidationStatus.PASSED); validation.setCandidateEvidence(evidence);
        validation.setCodeHash(evidence.identity().codeHash()); validation.setDurationMillis(execution.millis()); original.setValidationResult(validation);
        // A synthetic warning proves diagnostic objects are detached as well as their container.
        var diagnostic = new CompileDiagnostic("WARNING", "COPY_SENTINEL", "original warning", 1, 1, "", false);
        validation.setDiagnostics(new ArrayList<>(List.of(diagnostic)));
        var symbol = new CallableSymbol(); symbol.setName("choose"); symbol.setOwnerQualifiedName("Range");
        var type = new TypeSymbol(); type.setQualifiedName("Range"); type.setMethods(new ArrayList<>(List.of(symbol)));
        var snapshot = new ProjectSymbolSnapshot(); snapshot.setTargetMethod(symbol); snapshot.setTypes(new ArrayList<>(List.of(type))); original.setSymbolSnapshot(snapshot);
        var summary = new TestExecutionSummary(); summary.setFound(execution.found()); summary.setSucceeded(execution.passed()); summary.setFailed(0); summary.setSkipped(0); summary.setExitCode(0);
        summary.setTestCases(execution.outcomes().keySet().stream().map(id -> new TestCaseExecution(id, true, false)).toList());
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED); runtime.setCandidateEvidence(evidence);
        runtime.setCodeHash(evidence.identity().codeHash()); runtime.setSourceHash(evidence.identity().sourceHash()); runtime.setFinalExecution(summary);
        runtime.recordCandidateRejection(new RepairCandidateRejection("COPY_SENTINEL", "candidate", "original rejection", List.of("FRAMEWORK")));
        original.setRuntimeValidationReport(runtime); original.getCoverageReport().setCandidateEvidence(evidence);
        original.getFinalTestFileReport().setTargetPath("/src/FixtureTest.java");
        try (var session = new BatchSession(List.of(new BatchTarget("one", "/src/Range.java", "Range#choose(int)", evidence.identity().sourceHash(), "choose")),
                1, 1, original.getTestStrategies(), "", (target, guidance, strategies, cancelled) -> original, ignored -> {})) {
            session.start(); awaitDone(session);
            assertEquals("JUnit proof without coverage is ready for review",
                    BatchItemStatus.TEST_PASSED, session.snapshot().items().get(0).status());
            original.getMethodModel().getParameters().get(0).setName("mutated by former worker");
            original.getGeneratedTestFile().setContent("worker mutation"); diagnostic.setMessage("worker mutation");
            original.getSymbolSnapshot().getTypes().get(0).setQualifiedName("worker mutation");
            original.getRuntimeValidationReport().getFinalExecution().setFound(999);
            var opened = session.result("one");
            assertEquals("n", opened.getMethodModel().getParameters().get(0).getName());
            assertEquals("original warning", opened.getValidationResult().getDiagnostics().get(0).getMessage());
            assertEquals("Range", opened.getSymbolSnapshot().getTypes().get(0).getQualifiedName());
            assertEquals(execution.found(), opened.getRuntimeValidationReport().getFinalExecution().getFound());
            assertTrue(opened.getRuntimeValidationReport().isPassedFor(evidence.identity().codeHash(), evidence.identity().sourceHash()));
            assertEquals(evidence, opened.getValidationResult().getCandidateEvidence());
            assertEquals(evidence, opened.getCoverageReport().getCandidateEvidence());
            assertEquals("/src/FixtureTest.java", opened.getFinalTestFileReport().getTargetPath());
            assertEquals(1, opened.getRuntimeValidationReport().getCandidateRejections().size());
            opened.getMethodModel().setMethodName("user edit"); opened.getSymbolSnapshot().getTargetMethod().setName("user edit");
            opened.getValidationResult().setStatus(ValidationStatus.FAILED); opened.getRuntimeValidationReport().getFinalExecution().getTestCases().get(0).setTestId("user edit");
            var reopened = session.result("one");
            assertEquals("choose", reopened.getMethodModel().getMethodName()); assertEquals("choose", reopened.getSymbolSnapshot().getTargetMethod().getName());
            assertEquals(ValidationStatus.PASSED, reopened.getValidationResult().getStatus());
            assertFalse(reopened.getRuntimeValidationReport().getFinalExecution().getTestCases().get(0).getTestId().equals("user edit"));
            session.markStale("one", "source edited after completion");
            var stale = session.result("one");
            assertEquals(ValidationStatus.STALE, stale.getValidationResult().getStatus());
            assertEquals(ClassJUnitStatus.STALE, stale.getRuntimeValidationReport().getStatus());
            assertEquals(CoverageStatus.STALE, stale.getCoverageReport().getStatus());
        }
    }

    private static void awaitDone(BatchSession session) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (session.snapshot().status() != BatchStatus.COMPLETED) {
            if (System.nanoTime() > deadline) fail("batch did not finish: " + session.snapshot());
            Thread.sleep(5);
        }
    }
}
