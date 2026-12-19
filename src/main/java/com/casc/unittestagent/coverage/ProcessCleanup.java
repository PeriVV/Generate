package com.casc.unittestagent.coverage;

import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bounded cleanup for an interrupted or timed out worker, including its current child processes. */
final class ProcessCleanup {
    private ProcessCleanup() { }

    static void terminate(Process process) {
        if (process == null || !process.isAlive()) return;
        // Cleanup must still wait when the worker thread arrived here already interrupted.
        boolean interrupted = Thread.interrupted();
        try {
            List<ProcessHandle> children;
            try (var descendants = process.descendants()) {
                children = descendants.toList();
            } catch (RuntimeException unavailable) {
                // Some JDKs wrap an OS permission error in a plain RuntimeException.
                // The Process we launched can still be terminated directly.
                children = List.of();
            }
            children.forEach(child -> terminateChild(child, false));
            process.destroy();
            try {
                process.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                interrupted = true;
            }
            children.forEach(child -> terminateChild(child, true));
            if (process.isAlive()) process.destroyForcibly();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void terminateChild(ProcessHandle child, boolean force) {
        try {
            if (force) child.destroyForcibly();
            else child.destroy();
        } catch (RuntimeException inaccessible) {
            // A child can disappear or become inaccessible independently of the parent.
        }
    }
}
