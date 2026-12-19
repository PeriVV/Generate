package com.casc.unittestagent.util;

import junit.framework.TestCase;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class WorkflowBudgetTest extends TestCase {
    public void testNestedStagesAndTransportRetriesShareRequestLimit() {
        var budget = new WorkflowBudget(2, 180);
        try (var outer = WorkflowBudget.open(budget)) {
            budget.modelRequest();
            try (var inner = WorkflowBudget.open(new WorkflowBudget(100, 600))) {
                assertSame(budget, inner.budget()); inner.budget().modelRequest();
                try { inner.budget().modelRequest(); fail(); }
                catch (WorkflowBudget.Exceeded expected) { assertTrue(expected.reason().contains("2 次")); }
            }
            assertEquals(2, budget.requests());
        }
        assertNull(WorkflowBudget.current());
    }
    public void testCapturedOperationObservesDeadlineAfterScopeCloses() {
        var now = new AtomicLong(); var budget = new WorkflowBudget(6, 3, now::get);
        OperationContext operation;
        try (var scope = WorkflowBudget.open(budget)) { operation = OperationContext.capture(() -> false); }
        now.set(TimeUnit.SECONDS.toNanos(3));
        assertTrue(operation.isCancelled());
        try { operation.checkCancelled(); fail(); }
        catch (WorkflowBudget.Exceeded expected) { assertTrue(expected.reason().contains("时限")); }
        assertEquals(0, budget.requests());
    }
    public void testUserCancellationIsDifferentFromBudgetExhaustion() {
        try (var scope = WorkflowBudget.open(new WorkflowBudget(6, 180))) {
            try { OperationContext.capture(() -> true).checkCancelled(); fail(); }
            catch (com.intellij.openapi.progress.ProcessCanceledException expected) {
                assertFalse(expected instanceof WorkflowBudget.Exceeded); assertFalse(scope.budget().isExpired());
            }
        }
    }
    public void testStageLimitIsObservedWithoutResettingTaskRequests() {
        var now = new AtomicLong(); var budget = new WorkflowBudget(6, 180, now::get);
        try (var scope = WorkflowBudget.open(budget)) {
            budget.modelRequest();
            try (var stage = budget.limitStage(2, "preflight limit")) {
                now.set(TimeUnit.SECONDS.toNanos(2));
                try { OperationContext.capture(() -> false).checkCancelled(); fail(); }
                catch (WorkflowBudget.Exceeded expected) { assertEquals("preflight limit", expected.reason()); }
            }
            assertTrue(budget.isExpired()); assertEquals(1, budget.requests());
        }
    }
    public void testWatcherObservedStageTimeoutSurvivesStageScopeExit() {
        var now = new AtomicLong(); var budget = new WorkflowBudget(6, 180, now::get);
        try (var scope = WorkflowBudget.open(budget)) {
            try (var stage = budget.limitStage(2, "environment deadline")) {
                now.set(TimeUnit.SECONDS.toNanos(2));
                assertTrue(OperationContext.capture(() -> false).isCancelled());
            }
            try { budget.check(); fail(); }
            catch (WorkflowBudget.Exceeded expected) { assertEquals("environment deadline", expected.reason()); }
        }
    }
}
