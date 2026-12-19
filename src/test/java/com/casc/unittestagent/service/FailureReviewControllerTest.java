package com.casc.unittestagent.service;

import com.casc.unittestagent.llm.*;
import junit.framework.TestCase;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

public class FailureReviewControllerTest extends TestCase {
    private static final class Queue implements Executor {
        final ArrayDeque<Runnable> pending = new ArrayDeque<>();
        public void execute(Runnable command) { pending.add(command); }
        void next() { pending.remove().run(); }
    }
    private LlmConfig config() { var value = new LlmConfig(); value.setEnabled(true); value.setModel("fixture"); return value; }
    private FailureReviewRequest request(String key) { return new FailureReviewRequest(key, key); }
    private FailureReviewExplanation explanation(String text) { return new FailureReviewExplanation(text, "需要核对调用条件", "检查测试准备的输入"); }

    public void testSameFailureIsRequestedOnceAndSuccessfulResultIsReused() {
        var worker = new Queue(); var ui = new Queue(); var calls = new AtomicInteger();
        var controller = new FailureReviewController(worker, ui, (request, config, cancelled) -> {
            calls.incrementAndGet(); return explanation(request.facts());
        }, ignored -> {});
        controller.select(request("one"), config()); controller.select(request("one"), config());
        assertEquals(1, worker.pending.size()); worker.next(); ui.next();
        assertEquals(FailureReviewController.Phase.READY, controller.state().phase());
        controller.clear(); controller.select(request("one"), config());
        assertEquals(1, calls.get()); assertTrue(worker.pending.isEmpty());
        assertEquals("one", controller.state().explanation().summary()); controller.dispose();
    }
    public void testOldCallbackCannotReplaceTheCurrentCandidateExplanation() {
        var worker = new Queue(); var ui = new Queue();
        var controller = new FailureReviewController(worker, ui, (request, config, cancelled) -> explanation(request.facts()), ignored -> {});
        controller.select(request("old"), config()); worker.next();
        controller.select(request("new"), config()); ui.next();
        assertEquals(FailureReviewController.Phase.RUNNING, controller.state().phase());
        worker.next(); ui.next(); assertEquals("new", controller.state().explanation().summary()); controller.dispose();
    }
    public void testFailureDoesNotRetryOnRefreshButExplicitRetryWorks() {
        var worker = new Queue(); var ui = new Queue(); var calls = new AtomicInteger();
        var controller = new FailureReviewController(worker, ui, (request, config, cancelled) -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("secret provider response");
            return explanation("available");
        }, ignored -> {});
        controller.select(request("one"), config()); worker.next(); ui.next();
        assertEquals(FailureReviewController.Phase.FAILED, controller.state().phase());
        assertFalse(controller.state().message().contains("secret"));
        controller.select(request("one"), config()); assertTrue(worker.pending.isEmpty());
        controller.retry(); worker.next(); ui.next(); assertEquals(2, calls.get());
        assertEquals(FailureReviewController.Phase.READY, controller.state().phase()); controller.dispose();
    }
    public void testStopAndDisposalSuppressLateResults() {
        var worker = new Queue(); var ui = new Queue();
        var controller = new FailureReviewController(worker, ui, (request, config, cancelled) -> explanation("late"), ignored -> {});
        controller.select(request("one"), config()); worker.next(); controller.stop(); ui.next();
        assertEquals(FailureReviewController.Phase.CANCELLED, controller.state().phase());
        controller.select(request("one"), config()); assertTrue(worker.pending.isEmpty());
        controller.retry(); worker.next(); controller.dispose(); ui.next();
        assertEquals(FailureReviewController.Phase.EMPTY, controller.state().phase());
    }
    public void testDisabledModelDoesNotScheduleOrReadCredentials() {
        var worker = new Queue();
        var controller = new FailureReviewController(worker, Runnable::run, (request, config, cancelled) -> {
            fail("Disabled model must not run"); return null;
        }, ignored -> {});
        var config = config(); config.setEnabled(false); controller.select(request("one"), config);
        assertEquals(FailureReviewController.Phase.DISABLED, controller.state().phase()); assertTrue(worker.pending.isEmpty()); controller.dispose();
    }
}
