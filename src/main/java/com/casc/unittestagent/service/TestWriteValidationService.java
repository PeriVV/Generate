package com.casc.unittestagent.service;

import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.util.OperationContext;
import com.casc.unittestagent.writer.TestFileWriter;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import java.util.function.BooleanSupplier;

/** Prepares reviewable write output; committing remains a separate optimistic-lock operation on the EDT. */
public final class TestWriteValidationService {
    private final TestFileWriter writer;
    private final UnitTestGenerationService generation;

    public TestWriteValidationService(TestFileWriter writer, UnitTestGenerationService generation) {
        this.writer = writer;
        this.generation = generation;
    }

    public record Outcome(TestFileWriter.PreparedWrite preparedWrite, GenerationResult result) { }

    public Outcome validate(Project project, PsiFile source, GenerationResult candidate, String editedCode,
                            TestFileWriter.PreparedWrite prepared, boolean force, BooleanSupplier cancelled,
                            CoverageProgressListener progress) {
        var operation = OperationContext.capture(cancelled);
        operation.checkCancelled();
        var listener = progress == null ? CoverageProgressListener.NONE : progress;
        if (force) {
            var draft = GenerationSnapshotFactory.runtimeCandidate(candidate, prepared.getContent());
            draft.setValidationResult(generation.validateCode(project, source, draft.getGeneratedTestFile(),
                    prepared.getContent(), cancelled));
            return new Outcome(prepared, draft);
        }
        var finalResult = GenerationSnapshotFactory.runtimeCandidate(candidate, prepared.getContent());
        var report = new com.casc.unittestagent.model.FinalTestFileReport();
        report.setTargetPath(prepared.getTargetFile().getAbsolutePath());
        finalResult.setFinalTestFileReport(report);
        new UnitTestWorkflowService(generation).validateCandidate(project, source, finalResult,
                prepared.getContent(), cancelled, listener);
        operation.checkCancelled();
        return new Outcome(prepared, finalResult);
    }
}
