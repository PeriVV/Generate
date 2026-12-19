package com.casc.unittestagent.toolwindow;

import junit.framework.TestCase;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class BatchArchiveQueueTest extends TestCase {
    public void testSlowWriterCoalescesProgressAndDrainsProtectedCheckpointsInOrder() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var queue = new BatchArchiveQueue(worker);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new CopyOnWriteArrayList<String>();
        try {
            queue.submit(() -> {
                started.countDown();
                try {
                    if (release.await(10, TimeUnit.SECONDS)) saved.add("first progress");
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                }
            }, false);
            assertTrue(started.await(10, TimeUnit.SECONDS));
            for (int i = 0; i < 500; i++) queue.submit(() -> saved.add("superseded progress"), false);
            queue.submit(() -> saved.add("before retry"), true);
            assertTrue(queue.canRetry());
            for (int i = 0; i < 500; i++) queue.submit(() -> saved.add("superseded retry progress"), false);
            assertFalse(queue.canRetry());
            queue.submit(() -> saved.add("review"), true);
            queue.submit(() -> saved.add("cancel"), true);
            queue.submit(() -> saved.add("close"), true);
        } finally {
            queue.close();
            release.countDown();
        }
        assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(List.of("first progress", "before retry", "review", "cancel", "close"), saved);
    }
}
