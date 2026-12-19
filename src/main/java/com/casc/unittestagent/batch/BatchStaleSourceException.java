package com.casc.unittestagent.batch;

/** A changed source can never borrow an earlier candidate's compile evidence. */
public final class BatchStaleSourceException extends Exception {
    public BatchStaleSourceException(String message) { super(message); }
}
