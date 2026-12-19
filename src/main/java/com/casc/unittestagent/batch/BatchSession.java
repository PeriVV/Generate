package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** A project-owned bounded queue. No worker shares a mutable result or writes project files.
 * Completed results can be reviewed while independent work continues. Explicit stage limits and manual pauses
 * drain in-flight work before waiting for human input. */
public final class BatchSession implements AutoCloseable {
    private final Object lock = new Object();
    private final String id = UUID.randomUUID().toString();
    private final LinkedHashMap<String, Item> items = new LinkedHashMap<>();
    private final Map<String, Run> running = new HashMap<>();
    private final int concurrency;
    private final int waveSize;
    private final Duration reviewInterval;
    private final BatchProcessor processor;
    private final Consumer<BatchSnapshot> listener;
    private final ExecutorService workers;
    private final ScheduledExecutorService timer;
    private ScheduledFuture<?> deadline;
    private BatchStatus status = BatchStatus.READY;
    private long revision;
    private int wave;
    private int dispatchedInWave;
    private String guidance;
    private TestStrategySelection strategies;
    private String pauseReason = "";

    /** Unattended execution with independent, immediately reviewable results. */
    public BatchSession(List<BatchTarget> targets, int concurrency,
                        TestStrategySelection strategies, String guidance, BatchProcessor processor,
                        Consumer<BatchSnapshot> listener) {
        this(targets, concurrency, targets == null ? 1 : Math.max(1, targets.size()),
                strategies, guidance, processor, listener, Duration.ZERO);
    }

    /** Explicit opt-in stage limit; callers that want unattended execution use the constructor above. */
    public BatchSession(List<BatchTarget> targets, int concurrency, int waveSize,
                        TestStrategySelection strategies, String guidance, BatchProcessor processor,
                        Consumer<BatchSnapshot> listener) {
        this(targets, concurrency, waveSize, strategies, guidance, processor, listener, Duration.ZERO);
    }

    public BatchSession(List<BatchTarget> targets, int concurrency, int waveSize,
                        TestStrategySelection strategies, String guidance, BatchProcessor processor,
                        Consumer<BatchSnapshot> listener, Duration reviewInterval) {
        if (concurrency < 1 || concurrency > 4) throw new IllegalArgumentException("并发数须为 1–4。");
        if (waveSize < 1) throw new IllegalArgumentException("人工检查间隔至少为 1 个任务。");
        if (targets == null || targets.isEmpty()) throw new IllegalArgumentException("请选择需要生成的方法。");
        for (var target : targets) {
            Objects.requireNonNull(target);
            if (items.putIfAbsent(target.id(), new Item(target)) != null) throw new IllegalArgumentException("批量任务标识重复：" + target.id());
        }
        this.concurrency = concurrency; this.waveSize = waveSize;
        this.strategies = Objects.requireNonNull(strategies); this.guidance = text(guidance);
        this.processor = Objects.requireNonNull(processor); this.listener = listener == null ? snapshot -> {} : listener;
        this.reviewInterval = Objects.requireNonNull(reviewInterval);
        if (reviewInterval.isNegative()) throw new IllegalArgumentException("人工检查时间间隔不能为负。");
        items.values().forEach(item -> { item.guidance = this.guidance; item.strategies = strategies; });
        workers = Executors.newFixedThreadPool(concurrency, task -> daemon(task, "unitmind-batch-" + id.substring(0, 8)));
        timer = Executors.newSingleThreadScheduledExecutor(task -> daemon(task, "unitmind-batch-review-" + id.substring(0, 8)));
    }

    public void start() {
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status != BatchStatus.READY) throw new IllegalStateException("批量任务已经启动。");
            beginWaveLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    /** New work stops immediately; a checkpoint is visible after all current calls return. */
    public void pause() { requestPause("人工暂停：当前任务结束后等待指导。", -1); }

    public void resume(String newGuidance, TestStrategySelection newStrategies, Set<String> retryIds) {
        Objects.requireNonNull(newStrategies); Objects.requireNonNull(retryIds);
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status != BatchStatus.AWAITING_REVIEW && status != BatchStatus.COMPLETED)
                throw new IllegalStateException("请等待当前阶段结束后再继续。");
            if (!running.isEmpty()) throw new IllegalStateException("在途任务尚未结束。");
            for (String targetId : retryIds) {
                var item = requireItem(targetId);
                if (!item.status.canRetry())
                    throw new IllegalArgumentException("方法正在处理或源码已失效：" + targetId);
            }
            guidance = text(newGuidance); strategies = newStrategies;
            for (String targetId : retryIds) {
                var item = requireItem(targetId); item.status = BatchItemStatus.QUEUED;
                item.result = null; item.message = "等待按新指导生成。";
                item.validationStatus = ValidationStatus.NOT_RUN; item.junitStatus = ClassJUnitStatus.NOT_RUN;
                item.phase = BatchTaskPhase.QUEUED; item.coverageStatus = CoverageStatus.NOT_RUN;
                item.lineCoverage = null; item.branchCoverage = null; item.repairRounds = 0; item.explorationRounds = 0;
                item.startedAtMillis = 0; item.finishedAtMillis = 0;
            }
            items.values().stream().filter(item -> item.status == BatchItemStatus.QUEUED).forEach(item -> {
                item.guidance = guidance; item.strategies = strategies;
            });
            beginWaveLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    /** Retry completed targets while unrelated workers continue. Running targets are never duplicated. */
    public void retry(String newGuidance, TestStrategySelection newStrategies, Set<String> retryIds) {
        Objects.requireNonNull(newStrategies); Objects.requireNonNull(retryIds);
        if (retryIds.isEmpty()) throw new IllegalArgumentException("请选择已完成的方法。  ");
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status == BatchStatus.CANCELLED || status == BatchStatus.CLOSED || status == BatchStatus.PAUSING)
                throw new IllegalStateException("当前批次不可重跑。");
            for (String id : retryIds) {
                var item = requireItem(id);
                if (!item.status.canRetry())
                    throw new IllegalArgumentException("方法正在处理或源码已失效：" + id);
            }
            // Put explicitly requested work ahead of untouched queued work; Run captures its own inputs.
            var prioritized = new LinkedHashMap<String, Item>();
            for (String id : retryIds) {
                var item = requireItem(id); item.status = BatchItemStatus.QUEUED;
                item.guidance = text(newGuidance); item.strategies = newStrategies;
                item.message = "等待定向重跑；历史版本保留在检查点。";
                item.result = null; item.validationStatus = ValidationStatus.NOT_RUN; item.junitStatus = ClassJUnitStatus.NOT_RUN;
                item.coverageStatus = CoverageStatus.NOT_RUN; item.phase = BatchTaskPhase.QUEUED;
                item.lineCoverage = null; item.branchCoverage = null; item.repairRounds = 0; item.explorationRounds = 0;
                prioritized.put(id, item);
            }
            items.forEach(prioritized::putIfAbsent); items.clear(); items.putAll(prioritized);
            if (status == BatchStatus.COMPLETED || status == BatchStatus.AWAITING_REVIEW) {
                status = BatchStatus.RUNNING; pauseReason = ""; wave++; dispatchedInWave = 0;
            }
            dispatchedInWave = Math.max(0, dispatchedInWave - retryIds.size());
            dispatchLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    public void cancel() {
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status == BatchStatus.CANCELLED || status == BatchStatus.CLOSED) return;
            status = BatchStatus.CANCELLED; pauseReason = "批量任务已取消。"; cancelDeadlineLocked();
            for (var item : items.values()) if (item.status == BatchItemStatus.QUEUED || item.status == BatchItemStatus.RUNNING) {
                item.status = BatchItemStatus.CANCELLED; item.message = "已取消。"; item.finishedAtMillis = System.currentTimeMillis();
                item.phase = BatchTaskPhase.FINISHED; item.coverageStatus = CoverageStatus.CANCELLED;
                item.lineCoverage = null; item.branchCoverage = null;
            }
            running.values().forEach(Run::cancel); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    /** Can be called by a source-document listener; a late worker result cannot undo STALE. */
    public void markStale(String targetId, String reason) {
        markStale(List.of(targetId), reason);
    }

    /** Invalidate every affected target before allowing dispatch to inspect the queue again. */
    public void markStale(Collection<String> targetIds, String reason) {
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status == BatchStatus.CLOSED) return;
            var affected = targetIds.stream().distinct().map(this::requireItem)
                    .filter(item -> item.status != BatchItemStatus.STALE).toList();
            if (affected.isEmpty()) return;
            long changedAt = System.currentTimeMillis();
            for (var item : affected) {
                item.status = BatchItemStatus.STALE;
                item.message = text(reason).isBlank() ? "源码已变化，请重新选择批量目标。" : reason;
                item.validationStatus = ValidationStatus.STALE; item.junitStatus = ClassJUnitStatus.STALE;
                item.phase = BatchTaskPhase.FINISHED; item.coverageStatus = CoverageStatus.STALE;
                item.lineCoverage = null; item.branchCoverage = null;
                item.finishedAtMillis = changedAt;
                var run = running.get(item.target.id()); if (run != null) run.cancel();
            }
            settleLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    public BatchSnapshot snapshot() { synchronized (lock) { return snapshotLocked(); } }
    public BatchStatus status() { synchronized (lock) { return status; } }

    /** Caller owns this complete result graph. Opening/editing one result cannot alter the batch. */
    public GenerationResult result(String targetId) {
        java.util.function.Supplier<GenerationResult> frozen;
        synchronized (lock) {
            frozen = freezeResult(requireItem(targetId));
        }
        return frozen.get();
    }

    public record Checkpoint(BatchSnapshot snapshot, Map<String, java.util.function.Supplier<GenerationResult>> results) {
        public Checkpoint { results = Map.copyOf(results); }
    }

    /** Freeze the row metadata and its model references under the same lock; the archive copies on its worker. */
    public Checkpoint checkpoint() {
        synchronized (lock) {
            var results = new LinkedHashMap<String, java.util.function.Supplier<GenerationResult>>();
            for (var item : items.values()) if (item.result != null) results.put(item.target.id(), freezeResult(item));
            return new Checkpoint(snapshotLocked(), results);
        }
    }

    private static java.util.function.Supplier<GenerationResult> freezeResult(Item item) {
        boolean stale = item.status == BatchItemStatus.STALE;
        return new FrozenResult(item.result, stale, stale ? item.message : "");
    }

    /** Equality means the same privately owned model and the same stale transformation. */
    private record FrozenResult(GenerationResult model, boolean stale, String message)
            implements java.util.function.Supplier<GenerationResult> {
        @Override public GenerationResult get() {
            var result = model == null ? null : BatchResultCopies.copy(model);
            if (result != null && stale) {
                result.getValidationResult().setStatus(ValidationStatus.STALE);
                result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.STALE);
                result.getCoverageReport().setStatus(CoverageStatus.STALE);
                result.getFinalTestFileReport().markStale(message);
            }
            return result;
        }
    }

    @Override public void close() {
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status == BatchStatus.CLOSED) return;
            status = BatchStatus.CLOSED; pauseReason = "批量任务已关闭。"; cancelDeadlineLocked();
            running.values().forEach(Run::cancel);
            for (var item : items.values()) if (item.status == BatchItemStatus.QUEUED || item.status == BatchItemStatus.RUNNING) {
                item.status = BatchItemStatus.CANCELLED; item.message = "项目或批量窗口已关闭。";
                item.phase = BatchTaskPhase.FINISHED; item.coverageStatus = CoverageStatus.CANCELLED;
                item.lineCoverage = null; item.branchCoverage = null;
                item.finishedAtMillis = System.currentTimeMillis();
            }
            running.clear(); workers.shutdownNow(); timer.shutdownNow(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    private void beginWaveLocked() {
        cancelDeadlineLocked(); pauseReason = ""; wave++; dispatchedInWave = 0;
        if (items.values().stream().noneMatch(item -> item.status == BatchItemStatus.QUEUED)) {
            status = BatchStatus.COMPLETED; return;
        }
        status = BatchStatus.RUNNING;
        if (!reviewInterval.isZero()) {
            int expectedWave = wave;
            long millis = Math.max(1, reviewInterval.toMillis());
            deadline = timer.schedule(() -> requestPause("已到人工检查时间，等待本阶段任务结束后指导。", expectedWave), millis, TimeUnit.MILLISECONDS);
        }
        dispatchLocked();
    }

    private void dispatchLocked() {
        if (status != BatchStatus.RUNNING) return;
        for (var item : items.values()) {
            if (running.size() >= concurrency || dispatchedInWave >= waveSize) break;
            if (item.status != BatchItemStatus.QUEUED) continue;
            item.status = BatchItemStatus.RUNNING; item.attempt++; item.wave = wave;
            item.message = "正在生成与验证测试。";
            item.phase = BatchTaskPhase.ANALYZING;
            item.startedAtMillis = System.currentTimeMillis(); item.finishedAtMillis = 0;
            var run = new Run(item, item.guidance, item.strategies); running.put(item.target.id(), run); dispatchedInWave++;
            workers.execute(() -> execute(run));
        }
    }

    private void execute(Run run) {
        run.thread = Thread.currentThread(); GenerationResult result = null; Throwable failure = null;
        BatchExecutionEvidence.Assessment assessment = null;
        try {
            if (run.cancelled.get()) throw new CancellationException();
            result = processor.process(run.item.target, run.guidance, run.strategies,
                    () -> run.cancelled.get() || run.thread != null && run.thread.isInterrupted(),
                    progress -> updateProgress(run, progress));
            if (!run.cancelled.get()) {
                if (result != null) result = BatchResultCopies.copy(result);
                // Parsing and evidence checks can fail too. Keep them inside this job's failure
                // boundary, before removing it from running, and outside the session lock.
                assessment = inspectCandidate(result, run.item.target.sourceHash());
            }
        } catch (Exception | LinkageError | AssertionError error) { failure = error; }
        finally {
            if (Thread.currentThread().isInterrupted()) run.cancelled.set(true);
            Thread.interrupted(); // A cancelled job must not poison the next task on the same worker.
            finish(run, result, assessment, failure); run.thread = null;
        }
    }

    private void updateProgress(Run run, BatchTaskProgress progress) {
        if (progress == null) return;
        var candidate = progress.candidate();
        var candidateAssessment = candidate == null ? null : inspectCandidate(candidate, run.item.target.sourceHash());
        boolean ready = candidateAssessment != null && (candidateAssessment.status() == BatchItemStatus.TEST_PASSED
                || candidateAssessment.status() == BatchItemStatus.VERIFIED || candidateAssessment.status() == BatchItemStatus.BELOW_TARGET);
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (running.get(run.item.target.id()) != run || run.cancelled.get()
                    || run.item.status != BatchItemStatus.RUNNING
                    || status != BatchStatus.RUNNING && status != BatchStatus.PAUSING) return;
            var item = run.item;
            if (ready) {
                item.result = candidate; item.candidateRevision++; item.validationStatus = candidate.getValidationResult().getStatus();
                item.junitStatus = candidate.getRuntimeValidationReport().getStatus();
            }
            item.phase = progress.phase(); item.coverageStatus = progress.coverageStatus();
            item.lineCoverage = progress.lineCoverage(); item.branchCoverage = progress.branchCoverage();
            item.repairRounds = Math.max(item.repairRounds, progress.repairRounds());
            item.explorationRounds = Math.max(item.explorationRounds, progress.explorationRounds());
            if (!progress.message().isBlank()) item.message = progress.message();
            snapshot = changedLocked();
        }
        emit(snapshot);
    }

    private void finish(Run run, GenerationResult result, BatchExecutionEvidence.Assessment assessment, Throwable failure) {
        BatchSnapshot snapshot;
        synchronized (lock) {
            var item = run.item;
            if (running.get(item.target.id()) != run) return;
            running.remove(item.target.id());
            if (item.status == BatchItemStatus.RUNNING && status != BatchStatus.CANCELLED && status != BatchStatus.CLOSED) {
                item.finishedAtMillis = System.currentTimeMillis();
                if (run.cancelled.get() || failure instanceof InterruptedException || failure instanceof CancellationException
                        || failure != null && failure.getClass().getSimpleName().equals("ProcessCanceledException")) {
                    item.status = BatchItemStatus.CANCELLED; item.message = "任务已取消。"; item.coverageStatus = CoverageStatus.CANCELLED;
                    item.lineCoverage = null; item.branchCoverage = null;
                } else if (failure instanceof BatchStaleSourceException) {
                    item.status = BatchItemStatus.STALE; item.message = message(failure);
                    item.validationStatus = ValidationStatus.STALE; item.junitStatus = ClassJUnitStatus.STALE;
                    item.coverageStatus = CoverageStatus.STALE; item.lineCoverage = null; item.branchCoverage = null;
                } else if (failure != null) {
                    item.status = BatchItemStatus.FAILED; item.message = message(failure);
                    if (item.result == null) { item.validationStatus = ValidationStatus.NOT_RUN; item.junitStatus = ClassJUnitStatus.NOT_RUN; }
                    item.coverageStatus = CoverageStatus.NOT_RUN; item.lineCoverage = null; item.branchCoverage = null;
                } else acceptResult(item, result, assessment);
            }
            item.phase = BatchTaskPhase.FINISHED;
            item.attempts.add(new BatchAttemptSnapshot(run.number, run.wave, run.guidance, run.strategies,
                    item.status, item.message, item.validationStatus, item.junitStatus, run.startedAtMillis, System.currentTimeMillis(),
                    item.phase, item.coverageStatus, item.lineCoverage, item.branchCoverage, item.repairRounds, item.explorationRounds));
            settleLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    private void acceptResult(Item item, GenerationResult result, BatchExecutionEvidence.Assessment assessment) {
        item.result = result;
        item.candidateRevision++;
        item.validationStatus = result == null ? ValidationStatus.NOT_RUN : result.getValidationResult().getStatus();
        item.junitStatus = result == null ? ClassJUnitStatus.NOT_RUN : result.getRuntimeValidationReport().getStatus();
        item.coverageStatus = result == null ? CoverageStatus.NOT_RUN : result.getCoverageReport().getStatus();
        item.status = assessment.status(); item.message = assessment.message();
        item.lineCoverage = assessment.lineCoverage(); item.branchCoverage = assessment.branchCoverage();
        item.repairRounds = assessment.repairRounds(); item.explorationRounds = assessment.explorationRounds();
    }

    private void requestPause(String reason, int expectedWave) {
        BatchSnapshot snapshot;
        synchronized (lock) {
            if (status != BatchStatus.RUNNING || expectedWave >= 0 && wave != expectedWave) return;
            status = BatchStatus.PAUSING; pauseReason = reason; cancelDeadlineLocked();
            settleLocked(); snapshot = changedLocked();
        }
        emit(snapshot);
    }

    private void settleLocked() {
        if (status == BatchStatus.CANCELLED || status == BatchStatus.CLOSED || status == BatchStatus.READY) return;
        if (status == BatchStatus.RUNNING) dispatchLocked();
        if (!running.isEmpty()) return;
        boolean queued = items.values().stream().anyMatch(item -> item.status == BatchItemStatus.QUEUED);
        cancelDeadlineLocked();
        if (!queued) { status = BatchStatus.COMPLETED; return; }
        status = BatchStatus.AWAITING_REVIEW;
        if (pauseReason.isBlank()) pauseReason = "本阶段已完成 " + dispatchedInWave + " 个任务，等待人工指导后继续。";
    }

    private Item requireItem(String targetId) {
        var item = items.get(targetId); if (item == null) throw new IllegalArgumentException("未知批量目标：" + targetId); return item;
    }
    private void cancelDeadlineLocked() { if (deadline != null) { deadline.cancel(false); deadline = null; } }
    private BatchSnapshot changedLocked() { revision++; return snapshotLocked(); }
    private BatchSnapshot snapshotLocked() {
        var snapshots = items.values().stream().map(item -> new BatchItemSnapshot(item.target, item.status, item.attempt,
                item.wave, item.guidance, item.strategies, item.message, item.validationStatus, item.junitStatus,
                item.result != null && item.result.getGeneratedTestFile() != null && item.result.getGeneratedTestFile().getContent() != null
                        && !item.result.getGeneratedTestFile().getContent().isBlank(), item.startedAtMillis, item.finishedAtMillis,
                item.attempts, item.phase, item.coverageStatus, item.lineCoverage, item.branchCoverage,
                item.repairRounds, item.explorationRounds,
                item.result == null ? "" : item.result.getTestQualityReport().codeHash(),
                BatchItemSnapshot.CandidateView.from(item.candidateRevision, item.result))).toList();
        int queued = (int)items.values().stream().filter(item -> item.status == BatchItemStatus.QUEUED).count();
        int completed = (int)items.values().stream().filter(item -> item.status != BatchItemStatus.QUEUED && item.status != BatchItemStatus.RUNNING).count();
        return new BatchSnapshot(id, revision, status, wave, running.size(), queued, completed, concurrency, waveSize,
                guidance, strategies, pauseReason, snapshots);
    }
    private void emit(BatchSnapshot snapshot) { try { listener.accept(snapshot); } catch (RuntimeException ignored) { /* UI delivery cannot terminate workers. */ } }
    private static Thread daemon(Runnable task, String name) {
        var thread = new Thread(task, name); thread.setDaemon(true); return thread;
    }
    private static String text(String value) { return value == null ? "" : value; }
    private static String message(Throwable failure) { return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(); }

    private static final class Item {
        private final BatchTarget target;
        private BatchItemStatus status = BatchItemStatus.QUEUED;
        private int attempt;
        private int wave;
        private String guidance = "";
        private TestStrategySelection strategies = TestStrategySelection.defaults();
        private String message = "等待生成。";
        private ValidationStatus validationStatus = ValidationStatus.NOT_RUN;
        private ClassJUnitStatus junitStatus = ClassJUnitStatus.NOT_RUN;
        private BatchTaskPhase phase = BatchTaskPhase.QUEUED;
        private CoverageStatus coverageStatus = CoverageStatus.NOT_RUN;
        private Double lineCoverage;
        private Double branchCoverage;
        private int repairRounds;
        private int explorationRounds;
        private GenerationResult result;
        private long candidateRevision;
        private long startedAtMillis;
        private long finishedAtMillis;
        private final List<BatchAttemptSnapshot> attempts = new ArrayList<>();
        private Item(BatchTarget target) { this.target = target; }
    }

    private static BatchExecutionEvidence.Assessment inspectCandidate(GenerationResult result, String sourceHash) {
        if (result == null || result.getGeneratedTestFile() == null) {
            return BatchExecutionEvidence.assess(result, sourceHash, com.casc.unittestagent.model.TestQualityReport.empty());
        }
        var quality = com.casc.unittestagent.validation.TestQualityAnalyzer.assess(result, result.getGeneratedTestFile().getContent());
        result.setTestQualityReport(quality);
        return BatchExecutionEvidence.assess(result, sourceHash, quality);
    }
    private static final class Run {
        private final Item item;
        private final String guidance;
        private final TestStrategySelection strategies;
        private final int number;
        private final int wave;
        private final long startedAtMillis;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile Thread thread;
        private Run(Item item, String guidance, TestStrategySelection strategies) {
            this.item = item; this.guidance = guidance; this.strategies = strategies;
            this.number = item.attempt; this.wave = item.wave; this.startedAtMillis = item.startedAtMillis;
        }
        private void cancel() { cancelled.set(true); var owner = thread; if (owner != null) owner.interrupt(); }
    }
}
