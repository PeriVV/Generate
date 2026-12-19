package com.casc.unittestagent.util;

import com.intellij.openapi.progress.ProcessCanceledException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** A task-wide budget, also captured by cancellation watchers; nested stages cannot reset it. */
public final class WorkflowBudget {
    private static final ThreadLocal<WorkflowBudget> CURRENT = new ThreadLocal<>();
    private final int requestLimit;
    private final long durationNanos;
    private final long started;
    private final LongSupplier clock;
    private int requests;
    private String exhausted = "";
    private boolean terminalModelFailure;
    private long stageDeadline = Long.MAX_VALUE;
    private String stageReason = "";

    public WorkflowBudget(int requestLimit, long seconds) { this(requestLimit, seconds, System::nanoTime); }
    WorkflowBudget(int requestLimit, long seconds, LongSupplier clock) {
        this.requestLimit = Math.max(0, requestLimit);
        this.durationNanos = TimeUnit.SECONDS.toNanos(Math.max(1, seconds));
        this.clock = clock; this.started = clock.getAsLong();
    }
    public static WorkflowBudget current() { return CURRENT.get(); }
    public static Scope open(WorkflowBudget proposed) {
        var previous = CURRENT.get(); var budget = previous == null ? proposed : previous;
        CURRENT.set(budget); return new Scope(previous, budget);
    }
    private void observeDeadline() {
        if (exhausted.isEmpty() && clock.getAsLong() >= stageDeadline) exhausted = stageReason;
        if (exhausted.isEmpty() && clock.getAsLong() - started >= durationNanos) exhausted = "任务总时限已到";
    }
    public synchronized void check() {
        observeDeadline();
        if (!exhausted.isEmpty()) throw new Exceeded(exhausted);
    }
    public synchronized boolean isExpired() {
        observeDeadline(); return !exhausted.isEmpty();
    }
    /** Authentication/access failures cannot be repaired by generating another candidate. */
    public synchronized void stopForModelFailure(String reason) {
        if (exhausted.isEmpty()) { exhausted = reason; terminalModelFailure = true; }
        check();
    }
    public synchronized boolean hasTerminalModelFailure() { return terminalModelFailure; }
    public synchronized long remainingNanos() { check(); return Math.max(1, Math.min(durationNanos - (clock.getAsLong() - started), stageDeadline - clock.getAsLong())); }
    public synchronized Stage limitStage(long seconds, String reason) {
        long previous = stageDeadline; String previousReason = stageReason;
        long deadline = clock.getAsLong() + TimeUnit.SECONDS.toNanos(Math.max(1, seconds));
        if (deadline < stageDeadline) { stageDeadline = deadline; stageReason = reason; }
        return new Stage(previous, previousReason);
    }
    public final class Stage implements AutoCloseable {
        private final long previous; private final String reason;
        private Stage(long previous, String reason) { this.previous = previous; this.reason = reason; }
        @Override public void close() { synchronized (WorkflowBudget.this) { stageDeadline = previous; stageReason = reason; } }
    }
    public synchronized void checkModelRequestAvailable() {
        check();
        if (requests >= requestLimit) { exhausted = "模型请求总额度已用完（" + requestLimit + " 次，包含网络重试）"; throw new Exceeded(exhausted); }
    }
    public synchronized void modelRequest() {
        checkModelRequestAvailable();
        requests++;
    }
    public synchronized int requests() { return requests; }
    public long elapsedMillis() { return TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - started); }
    public int requestLimit() { return requestLimit; }
    public static final class Exceeded extends ProcessCanceledException {
        private final String reason;
        Exceeded(String reason) { this.reason = reason; }
        public String reason() { return reason; }
    }
    public static final class Scope implements AutoCloseable {
        private final WorkflowBudget previous;
        private final WorkflowBudget budget;
        private Scope(WorkflowBudget previous, WorkflowBudget budget) { this.previous = previous; this.budget = budget; }
        public WorkflowBudget budget() { return budget; }
        @Override public void close() { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
