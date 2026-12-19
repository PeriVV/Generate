package com.casc.unittestagent.model;

import com.casc.unittestagent.batch.BatchResultCopies;
import com.casc.unittestagent.util.CodeFingerprint;
import java.util.List;

/** Frozen review revision; its snapshot never recursively holds revision history. */
public record CandidateRevision(int number, String parentCodeHash, List<String> scenarioIds, GenerationResult snapshot) {
    public CandidateRevision {
        scenarioIds = List.copyOf(scenarioIds);
        snapshot = BatchResultCopies.copy(snapshot);
        snapshot.setIncrementalReport(new IncrementalGenerationReport());
    }
    @Override public GenerationResult snapshot() { return BatchResultCopies.copy(snapshot); }
    public String codeHash() { return CodeFingerprint.sha256(snapshot.getGeneratedTestFile() == null ? "" : snapshot.getGeneratedTestFile().getContent()); }
}
