package com.casc.unittestagent.util;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;

/** PSI searches yield to pending writes and retain the initiating task's cancellation. */
public final class ProjectReadActions {
    public static <T> T inSmartMode(Project project, OperationContext operation, Computable<T> computation) {
        Computable<T> checked = () -> {
            operation.checkCancelled();
            ProgressManager.checkCanceled();
            T result = computation.compute();
            ProgressManager.checkCanceled();
            operation.checkCancelled();
            return result;
        };
        var app = ApplicationManager.getApplication();
        if (project == null) return ReadAction.compute(checked::compute);
        if (app.isDispatchThread() || app.isReadAccessAllowed()) {
            // Synchronous callers with an existing read lock cannot wait for a second read action.
            return DumbService.getInstance(project).runReadActionInSmartMode(checked);
        }
        var indicator = new EmptyProgressIndicator();
        try (var registration = operation.watch(indicator::cancel)) {
            return ReadAction.nonBlocking(checked::compute).inSmartMode(project).withDocumentsCommitted(project)
                    .expireWith(project).wrapProgress(indicator).executeSynchronously();
        } catch (ProcessCanceledException cancellation) {
            operation.checkCancelled();
            throw cancellation;
        }
    }

    private ProjectReadActions() { }
}
