package com.casc.unittestagent.util;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Separate network/local resource budgets. Interactive waiters get priority, bounded to avoid starvation. */
public final class WorkLimits {
    private static final ThreadLocal<Boolean> BACKGROUND = ThreadLocal.withInitial(() -> false);
    private static final Map<Object, Gate> LOCAL = new WeakHashMap<>();
    private static final Gate MODEL = new Gate(2);
    private static final Object NO_PROJECT = new Object();
    private WorkLimits() { }
    public interface Lease extends AutoCloseable { @Override void close(); }
    public static Lease background() {
        boolean previous = BACKGROUND.get(); BACKGROUND.set(true); return () -> BACKGROUND.set(previous);
    }
    public static Lease model(BooleanSupplier cancelled) { return MODEL.acquire(cancelled); }
    public static Lease local(Object project, BooleanSupplier cancelled) {
        Gate gate;
        synchronized (LOCAL) { gate = LOCAL.computeIfAbsent(project == null ? NO_PROJECT : project, ignored -> new Gate(1)); }
        return gate.acquire(cancelled);
    }
    static final class Gate {
        private final int limit; private int active; private int interactiveStreak;
        private final Deque<Object> interactive = new ArrayDeque<>(), background = new ArrayDeque<>();
        private final ThreadLocal<Integer> held = ThreadLocal.withInitial(() -> 0);
        Gate(int limit) { this.limit = limit; }
        Lease acquire(BooleanSupplier cancelled) {
            var operation = OperationContext.capture(cancelled); operation.checkCancelled();
            if (held.get() > 0) { held.set(held.get() + 1); return this::release; }
            Object ticket = new Object(); boolean low = BACKGROUND.get(); var queue = low ? background : interactive;
            synchronized (this) {
                queue.addLast(ticket);
                try {
                    while (true) {
                        operation.checkCancelled();
                        boolean pickBackground = !background.isEmpty() && (interactive.isEmpty() || interactiveStreak >= 3);
                        Object next = (pickBackground ? background : interactive).peekFirst();
                        if (active < limit && next == ticket) {
                            queue.removeFirst(); active++; held.set(1);
                            interactiveStreak = low ? 0 : interactiveStreak + 1; break;
                        }
                        try { wait(50); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new com.intellij.openapi.progress.ProcessCanceledException(); }
                    }
                } finally { queue.remove(ticket); notifyAll(); }
            }
            return this::release;
        }
        private void release() {
            int depth = held.get() - 1; held.set(depth);
            if (depth == 0) synchronized (this) { active--; notifyAll(); }
        }
    }
}
