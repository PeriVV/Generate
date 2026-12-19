package com.casc.unittestagent.service;

import com.casc.unittestagent.batch.BatchResultCopies;
import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.WorkflowBudget;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import java.util.function.BooleanSupplier;

/** A separate, model-free operation on frozen text. Measurement cannot consume generation requests. */
public final class CandidateMeasurementService {
    public static GenerationResult measure(UnitTestGenerationService service, CoverageConfig config, Project project,
            PsiFile source, GenerationResult selected, BooleanSupplier cancelled, CoverageProgressListener progress) {
        var candidate = BatchResultCopies.copy(selected);
        String code = candidate.getGeneratedTestFile().getContent();
        try (var scope = WorkflowBudget.open(new WorkflowBudget(0, Math.max(60, config.getExecutionTimeoutSeconds() * 3L + 30)))) {
            service.withCoverageConfig(config).measureCoverage(project, source, candidate, code, cancelled, progress);
        }
        if (!code.equals(candidate.getGeneratedTestFile().getContent())) throw new IllegalStateException("纯测量不得修改测试代码。");
        candidate.setTestQualityReport(com.casc.unittestagent.validation.TestQualityAnalyzer.assess(candidate,code));
        return candidate;
    }
    private CandidateMeasurementService() { }
}
