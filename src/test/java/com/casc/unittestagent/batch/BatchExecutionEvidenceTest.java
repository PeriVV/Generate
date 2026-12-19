package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import junit.framework.TestCase;
import java.util.List;
import java.util.Map;

/** Invalid or stale report combinations cannot become a completed-workflow success. */
public class BatchExecutionEvidenceTest extends TestCase {
    public void testRawAndCanonicalCoverageIdentitiesRequireCurrentFullExecution() {
        var result = complete(CoverageStatus.PASSED);
        var canonical = BatchExecutionEvidence.assess(result, "source");
        assertEquals(BatchItemStatus.VERIFIED, canonical.status());
        assertTrue(canonical.compileVerified()); assertTrue(canonical.junitVerified()); assertTrue(canonical.coverageVerified());
        assertEquals(0.9d, canonical.lineCoverage(), 0.0001); assertEquals(0.8d, canonical.branchCoverage(), 0.0001);
        result.getCoverageReport().setCodeHash(CodeFingerprint.sha256(result.getGeneratedTestFile().getContent()));
        assertEquals(BatchItemStatus.VERIFIED, BatchExecutionEvidence.assess(result, "source").status());
    }

    public void testGreenLabelsWithoutMatchingFinalCandidateOrCompleteRunAreRejected() {
        for (int corrupt = 0; corrupt < 6; corrupt++) {
            var result = complete(CoverageStatus.PASSED); var coverage = result.getCoverageReport();
            switch (corrupt) {
                case 0 -> result.getRuntimeValidationReport().setCodeHash("previous test code");
                case 1 -> coverage.getGenerated().setCandidateEvidence(new CandidateEvidence(new CandidateIdentity("source", "old", "env"), 1, Map.of()));
                case 2 -> coverage.setCodeHash("some other AST");
                case 3 -> coverage.setSourceHash("previous source");
                case 4 -> coverage.getGenerated().getExecution().setTestCases(List.of());
                case 5 -> coverage.setLineThreshold(0.95);
                default -> throw new AssertionError();
            }
            assertEquals("corruption " + corrupt, BatchItemStatus.NEEDS_REVIEW, BatchExecutionEvidence.assess(result, "source").status());
        }
    }

    public void testBelowTargetOracleAndEnvironmentRemainSeparateFromVerified() {
        var below = complete(CoverageStatus.BELOW_THRESHOLD);
        below.getCoverageReport().getGenerated().setLine(new CoverageMetric(8, 2));
        var measured = BatchExecutionEvidence.assess(below, "source");
        assertEquals(BatchItemStatus.BELOW_TARGET, measured.status());
        assertTrue(measured.message().contains("补测 0 轮"));
        assertFalse(measured.message().contains("自动补测结束"));
        below.getRuntimeValidationReport().incrementRuntimeRepairRounds();
        below.getCoverageReport().incrementRepairRounds(); below.getCoverageReport().incrementRepairRounds();
        below.getCoverageReport().incrementExplorationRounds();
        var assessment = BatchExecutionEvidence.assess(below, "source");
        assertEquals(BatchItemStatus.BELOW_TARGET, assessment.status()); assertEquals(3, assessment.repairRounds());
        assertEquals(1, assessment.explorationRounds()); assertTrue(assessment.junitVerified()); assertTrue(assessment.coverageVerified());
        assertTrue(assessment.message().contains("补测 1 轮"));
        // Runtime history may include the coverage loop's repair; the workflow total must not double-count it.
        below.getRuntimeValidationReport().incrementRuntimeRepairRounds();
        below.getCoverageReport().setWorkflowRepairRounds(3);
        assertEquals(3, BatchExecutionEvidence.assess(below, "source").repairRounds());
        var oracle = complete(CoverageStatus.NEEDS_REVIEW); oracle.getCoverageReport().setStopReason(CoverageStopReason.ORACLE_INCONCLUSIVE);
        assertEquals(BatchItemStatus.NEEDS_REVIEW, BatchExecutionEvidence.assess(oracle, "source").status());
        var environment = complete(CoverageStatus.ENVIRONMENT_ERROR);
        environment.getRuntimeValidationReport().setStatus(ClassJUnitStatus.ENVIRONMENT_ERROR);
        assertEquals(BatchItemStatus.NEEDS_REVIEW, BatchExecutionEvidence.assess(environment, "source").status());
        var stale = complete(CoverageStatus.STALE);
        var staleAssessment = BatchExecutionEvidence.assess(stale, "source");
        assertEquals(BatchItemStatus.NEEDS_REVIEW, staleAssessment.status());
        assertFalse(staleAssessment.coverageVerified()); assertNull(staleAssessment.lineCoverage());
        assertNull(staleAssessment.branchCoverage());
    }

    public void testCompilationOnlyAndNoApplicableBranchesAreNotFalselyEquivalent() {
        var compiled = BatchSessionTest.compiled("legacy generation only");
        var partial = BatchExecutionEvidence.assess(compiled, "source");
        assertEquals(BatchItemStatus.COMPILED, partial.status()); assertFalse(partial.junitVerified()); assertFalse(partial.coverageVerified());
        assertNull(partial.lineCoverage()); assertNull(partial.branchCoverage());
        var noBranches = complete(CoverageStatus.PASSED);
        noBranches.getCoverageReport().getGenerated().setBranch(new CoverageMetric());
        var full = BatchExecutionEvidence.assess(noBranches, "source");
        assertEquals(BatchItemStatus.VERIFIED, full.status()); assertNull(full.branchCoverage()); assertNotNull(full.lineCoverage());
    }

    public void testPassingRuntimeWithoutCoverageIsAValidReviewableResult() {
        var result = complete(CoverageStatus.NOT_RUN);
        result.setCoverageReport(CoverageReport.status(CoverageStatus.NOT_RUN));
        var assessed = BatchExecutionEvidence.assess(result, "source");
        assertEquals(BatchItemStatus.TEST_PASSED, assessed.status());
        assertTrue(assessed.compileVerified()); assertTrue(assessed.junitVerified());
        assertFalse(assessed.coverageVerified()); assertNull(assessed.lineCoverage());
        result.getRuntimeValidationReport().setCodeHash("other version");
        assertEquals(BatchItemStatus.NEEDS_REVIEW, BatchExecutionEvidence.assess(result, "source").status());
    }

    static GenerationResult complete(CoverageStatus status) {
        var result = BatchSessionTest.compiled("full workflow");
        result.getGeneratedTestFile().setContent("class ExampleTest { void verifyValue() { } }");
        String rawHash = CodeFingerprint.sha256(result.getGeneratedTestFile().getContent());
        result.getValidationResult().setCodeHash(rawHash);
        var evidence = new CandidateEvidence(new CandidateIdentity("source", rawHash, "environment"), 1, Map.of());
        result.getValidationResult().setCandidateEvidence(evidence);
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED);
        runtime.setCodeHash(rawHash); runtime.setSourceHash("source"); runtime.setCandidateEvidence(evidence); runtime.setFinalExecution(executed());
        result.setRuntimeValidationReport(runtime);
        var measured = new CoverageSnapshot(); measured.setAvailable(true); measured.setCandidateEvidence(evidence);
        measured.setLine(new CoverageMetric(9, 1)); measured.setBranch(new CoverageMetric(4, 1)); measured.setExecution(executed());
        var report = CoverageReport.status(status); report.setSourceHash("source");
        report.setCodeHash(CodeFingerprint.sha256(StaticJavaParser.parse(result.getGeneratedTestFile().getContent()).toString()));
        report.setGenerated(measured); report.setCandidateEvidence(evidence); report.setLineThreshold(0.9); report.setBranchThreshold(0.8);
        result.setCoverageReport(report); return result;
    }
    private static TestExecutionSummary executed() {
        var execution = new TestExecutionSummary(); execution.setFound(1); execution.setSucceeded(1); execution.setExitCode(0);
        execution.setTestCases(List.of(new TestCaseExecution("ExampleTest#verifyValue()", true, false))); return execution;
    }
}
