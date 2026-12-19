package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.TestStrategySelection;
import java.util.List;

public record BatchSnapshot(String id, long revision, BatchStatus status, int wave, int activeCount,
                            int queuedCount, int completedCount, int concurrency, int waveSize,
                            String guidance, TestStrategySelection strategies, String pauseReason,
                            List<BatchItemSnapshot> items) {
    public BatchSnapshot { items = List.copyOf(items); }
}
