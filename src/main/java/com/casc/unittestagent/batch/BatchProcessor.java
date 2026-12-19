package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestStrategySelection;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@FunctionalInterface
public interface BatchProcessor {
    GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                             BooleanSupplier cancelled) throws Exception;

    /** Older generation-only processors remain valid; full workflows override this overload to report stages. */
    default GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                                     BooleanSupplier cancelled, Consumer<BatchTaskProgress> progress) throws Exception {
        return process(target, guidance, strategies, cancelled);
    }
}
