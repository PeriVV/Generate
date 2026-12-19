package com.casc.unittestagent.toolwindow;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Serializes archive writes and replaces a pending progress update with the newest checkpoint. */
final class BatchArchiveQueue implements AutoCloseable {
    // An in-flight retry can still produce a result, a review/completion, cancellation and close.
    // Reserve slots for these checkpoints before admitting another retry.
    private static final int MAX_PENDING = 6;
    private final Deque<Entry> pending = new ArrayDeque<>();
    private final ExecutorService worker;
    private boolean draining;
    private boolean closed;

    BatchArchiveQueue() {
        this(Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "unitmind-batch-archive");
            thread.setDaemon(true);
            return thread;
        }));
    }

    BatchArchiveQueue(ExecutorService worker) {
        this.worker = worker;
    }

    synchronized boolean canRetry() {
        return !closed && pending.size() <= MAX_PENDING - 5;
    }

    synchronized void submit(Runnable write, boolean preserve) {
        if (closed) throw new IllegalStateException("批次归档已关闭。");
        if (!pending.isEmpty() && !pending.getLast().preserve()) pending.removeLast();
        if (pending.size() >= MAX_PENDING) throw new IllegalStateException("正在保存批次检查点。");
        pending.addLast(new Entry(write, preserve));
        if (!draining) {
            draining = true;
            worker.execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            Entry next;
            synchronized (this) {
                next = pending.pollFirst();
                if (next == null) {
                    draining = false;
                    return;
                }
            }
            try {
                next.write().run();
            } catch (RuntimeException failure) {
                com.intellij.openapi.diagnostic.Logger.getInstance(BatchArchiveQueue.class)
                        .warn("批次归档任务失败", failure);
            }
        }
    }

    /** The submitted close checkpoint and remaining protected entries still drain. */
    @Override public synchronized void close() {
        closed = true;
        worker.shutdown();
    }

    private record Entry(Runnable write, boolean preserve) { }
}
