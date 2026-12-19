package com.casc.unittestagent.batch;

/** The current stage of one automatic method workflow. */
public enum BatchTaskPhase {
    QUEUED, ANALYZING, GENERATING, COMPILING, EXECUTING, MEASURING, REPAIRING, FINISHED
}
