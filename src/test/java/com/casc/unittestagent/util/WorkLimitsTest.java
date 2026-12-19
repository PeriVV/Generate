package com.casc.unittestagent.util;

import junit.framework.TestCase;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class WorkLimitsTest extends TestCase {
    public void testLocalExecutionSerializedButModelRequestsCanOverlap() throws Exception {
        Object project = new Object(); var pool = Executors.newFixedThreadPool(4);
        var active = new AtomicInteger(); var max = new AtomicInteger();
        try {
            var jobs = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) jobs.add(pool.submit(() -> {
                try (var lease = WorkLimits.local(project, () -> false)) {
                    max.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try { Thread.sleep(30); } catch (InterruptedException e) { throw new AssertionError(e); }
                    active.decrementAndGet();
                }
            }));
            for (var job : jobs) job.get(10, TimeUnit.SECONDS);
            assertEquals(1, max.get());
            var both = new CountDownLatch(2);
            jobs.clear();
            for (int i = 0; i < 2; i++) jobs.add(pool.submit(() -> {
                try (var lease = WorkLimits.model(() -> false)) {
                    both.countDown();
                    try { assertTrue(both.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
                }
            }));
            for (var job : jobs) job.get(10, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }
    public void testCancelledWaiterReleasesItsQueuePosition() throws Exception {
        var gate = new WorkLimits.Gate(1); var cancelled = new AtomicBoolean();
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> waiting;
            try (var held = gate.acquire(() -> false)) {
                waiting = pool.submit(() -> gate.acquire(cancelled::get));
                cancelled.set(true);
                try { waiting.get(3, TimeUnit.SECONDS); fail(); }
                catch (ExecutionException expected) { assertTrue(expected.getCause() instanceof com.intellij.openapi.progress.ProcessCanceledException); }
            }
            try (var next = gate.acquire(() -> false); var nested = gate.acquire(() -> false)) { }
        } finally { pool.shutdownNow(); }
    }
}
