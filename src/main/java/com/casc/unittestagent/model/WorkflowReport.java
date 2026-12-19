package com.casc.unittestagent.model;

/** Task metrics are independent of compilation, runtime and coverage proof. */
public class WorkflowReport {
    private String environmentHash = "";
    public String getEnvironmentHash() { return environmentHash == null ? "" : environmentHash; }
    public void setEnvironmentHash(String value) { environmentHash = value == null ? "" : value; }
    private int modelRequests;
    private long firstReadyMillis = -1;
    public long getFirstReadyMillis() { return firstReadyMillis; }
    public void setFirstReadyMillis(long value) { firstReadyMillis = value; }
    private int requestLimit;
    private long durationMillis;
    private String stopReason = "";
    public int getModelRequests() { return modelRequests; }
    public void setModelRequests(int value) { modelRequests = value; }
    public int getRequestLimit() { return requestLimit; }
    public void setRequestLimit(int value) { requestLimit = value; }
    public long getDurationMillis() { return durationMillis; }
    public void setDurationMillis(long value) { durationMillis = value; }
    public String getStopReason() { return stopReason; }
    public void setStopReason(String value) { stopReason = value == null ? "" : value; }
}
