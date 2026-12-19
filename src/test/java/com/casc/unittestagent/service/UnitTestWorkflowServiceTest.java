package com.casc.unittestagent.service;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import junit.framework.TestCase;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

public class UnitTestWorkflowServiceTest extends TestCase {
    public void testWorkflowUsesConfiguredLimitsInsteadOfTheTransportTimeout() {
        var config = new com.casc.unittestagent.llm.LlmConfig();
        config.setTimeoutSeconds(60);
        config.setWorkflowTimeoutSeconds(300);
        config.setWorkflowMaxModelRequests(9);
        var service = new UnitTestGenerationService() {
            @Override public boolean preflightEnvironment(Project p, PsiFile f, GenerationResult r,
                                                           BooleanSupplier c, CoverageProgressListener l) { return true; }

            @Override public GenerationResult generateTestCode(Project p, PsiFile f, GenerationResult r) {
                var budget = com.casc.unittestagent.util.WorkflowBudget.current();
                assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(budget.remainingNanos()) > 180);
                return r;
            }
        }.withLlmConfig(config).withCoverageConfig(new com.casc.unittestagent.coverage.CoverageConfig());
        var result = new GenerationResult();
        new UnitTestWorkflowService(service, false).generateAndValidate(null, null, result, () -> false, null);
        assertEquals(9, result.getWorkflowReport().getRequestLimit());
    }

    public void testTerminalModelFailureIsReportedAsConfigurationReviewInsteadOfRuntimeFailure() {
        var calls = new ArrayList<String>(); var result = new GenerationResult();
        var service = new UnitTestGenerationService() {
            @Override public boolean preflightEnvironment(Project p, PsiFile f, GenerationResult r, BooleanSupplier c, CoverageProgressListener l) { return true; }
            @Override public GenerationResult generateTestCode(Project p, PsiFile f, GenerationResult r) {
                calls.add("model");
                com.casc.unittestagent.util.WorkflowBudget.current().stopForModelFailure("[LLM-AUTHENTICATION] 服务返回 401");
                throw new AssertionError("Terminal failure did not stop generation");
            }
            @Override public GenerationResult runRuntimeValidation(Project p, PsiFile f, GenerationResult r, String code, BooleanSupplier c, CoverageProgressListener l) {
                fail("Authentication failure must not start runtime repair"); return r;
            }
        }.withLlmConfig(new com.casc.unittestagent.llm.LlmConfig()).withCoverageConfig(new com.casc.unittestagent.coverage.CoverageConfig());
        new UnitTestWorkflowService(service, false).generateAndValidate(null, null, result, () -> false, null);
        assertEquals(List.of("model"), calls);
        assertEquals(ClassJUnitStatus.NEEDS_REVIEW, result.getRuntimeValidationReport().getStatus());
        assertEquals(ClassJUnitStopReason.MODEL_ERROR, result.getRuntimeValidationReport().getStopReason());
        assertTrue(result.getRuntimeValidationReport().getMessage().contains("401"));
    }
    public void testEnvironmentFailureStopsBeforeGeneration() {
        var calls = new ArrayList<String>(); var result = new GenerationResult();
        new UnitTestWorkflowService(service(calls, false)).generateAndValidate(null, null, result, () -> false, null);
        assertEquals(List.of("preflight"), calls);
    }
    public void testBothGenerationEntrypointsRunSameRuntimePolicy() {
        for (boolean planned : new boolean[]{false, true}) {
            var calls = new ArrayList<String>(); var result = new GenerationResult();
            new UnitTestWorkflowService(service(calls, true)).generateAndValidate(null, null, result, () -> false, null, planned);
            assertEquals(List.of("preflight", "generate", "runtime"), calls);
            assertEquals(ClassJUnitStatus.TEST_FAILED, result.getRuntimeValidationReport().getStatus());
        }
    }
    private UnitTestGenerationService service(List<String> calls, boolean ready) {
        return new UnitTestGenerationService() {
            @Override public boolean preflightEnvironment(Project p, PsiFile f, GenerationResult r, BooleanSupplier c, CoverageProgressListener l) {
                calls.add("preflight"); return ready;
            }
            @Override public GenerationResult generateArtifacts(Project p, PsiFile f, GenerationResult r) { return generateTestCode(p,f,r); }
            @Override public GenerationResult generateTestCode(Project p, PsiFile f, GenerationResult r) {
                calls.add("generate"); var file = new GeneratedTestFile(); file.setContent("class ExampleTest {}");
                r.setGeneratedTestFile(file); r.setValidationResult(ValidationResult.status(ValidationStatus.PASSED)); return r;
            }
            @Override public GenerationResult runRuntimeValidation(Project p, PsiFile f, GenerationResult r, String code, BooleanSupplier c, CoverageProgressListener l) {
                calls.add("runtime"); r.setRuntimeValidationReport(ClassJUnitRepairReport.status(ClassJUnitStatus.TEST_FAILED)); return r;
            }
        }.withLlmConfig(new com.casc.unittestagent.llm.LlmConfig()).withCoverageConfig(new com.casc.unittestagent.coverage.CoverageConfig());
    }
}
