package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.batch.BatchResultCopies;
import com.casc.unittestagent.batch.BatchTarget;
import com.casc.unittestagent.coverage.CandidateEvidenceFactory;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.service.GenerationEvidenceInvalidator;
import com.casc.unittestagent.service.batch.*;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.psi.PsiManager;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.NotNull;
import java.util.Objects;

/** Persistent workspace entry points; a method has one review view with explicit revision selection. */
public class UnitMindToolWindowFactory implements ToolWindowFactory {
    private static final com.intellij.openapi.util.Key<String> REVIEW_KEY = com.intellij.openapi.util.Key.create("unitmind.batch.review");
    @Override public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow window) {
        createContents(project, window.getContentManager());
    }
    static void createContents(Project project, ContentManager manager) {
        var factory = ContentFactory.getInstance(); var store = BatchReviewStore.get(project);
        var main = new UnitMindToolWindowPanel(project); UnitMindToolWindowRegistry.register(project, main);
        Content single = factory.createContent(main, "单方法", false);
        single.setDisposer(() -> { main.dispose(); UnitMindToolWindowRegistry.unregister(project); }); manager.addContent(single);
        final BatchToolWindowPanel[] holder = new BatchToolWindowPanel[1]; final Content[] batchContent = new Content[1];
        var batches = new BatchToolWindowPanel(project, (target, generated) -> {
            openReview(project, manager, store, holder[0], batchContent[0], single, holder[0].reviewKey(target), target, generated);
        });
        holder[0] = batches; batches.setReviewStore(store);
        batches.setRestoreAction(saved -> {
            new com.intellij.openapi.progress.Task.Backgroundable(project, "恢复审阅草稿", true) {
                private com.casc.unittestagent.model.GenerationResult result;
                @Override public void run(@NotNull com.intellij.openapi.progress.ProgressIndicator indicator) {
                    try { result = store.loadSelected(saved.key(), () -> indicator.isCanceled() || project.isDisposed()); }
                    catch (java.util.concurrent.CancellationException cancelled) { throw new com.intellij.openapi.progress.ProcessCanceledException(); }
                    indicator.checkCanceled();
                }
                @Override public void onSuccess() {
                    if (project.isDisposed() || manager.isDisposed() || !java.util.Arrays.asList(manager.getContents()).contains(batchContent[0])) return;
                    if (result != null) openReview(project,manager,store,batches,batchContent[0],single,saved.key(),saved.target(),result);
                    else com.intellij.openapi.ui.Messages.showInfoMessage(project,
                            store.persistenceError().isBlank() ? "草稿已不存在，请刷新历史列表。" : store.persistenceError(), "恢复审阅草稿");
                }
            }.queue();
        });
        batches.setEvidenceUpdates((target, measured) -> {
            var key = batches.reviewKey(target); String identity = key.batchId() + ":" + key.targetId() + ":" + key.sourceHash();
            for (Content existing : manager.getContents()) if (identity.equals(existing.getUserData(REVIEW_KEY)))
            {
                ((UnitMindToolWindowPanel)existing.getComponent()).offerBatchVersion(measured);
                ((UnitMindToolWindowPanel)existing.getComponent()).applyBatchEvidence(measured);
            }
        });
        batchContent[0] = factory.createContent(batches, "批量生成", false); batchContent[0].setDisposer(batches); manager.addContent(batchContent[0]);
        main.configureWorkspaceNavigation(false, () -> manager.setSelectedContent(batchContent[0]), null);
        batches.setSingleMethodNavigation(() -> manager.setSelectedContent(single));
        manager.setSelectedContent(batchContent[0]);
    }

    private static void openReview(Project project, ContentManager manager, BatchReviewStore store, BatchToolWindowPanel batches,
            Content batchContent, Content single, BatchReviewStore.Key key, BatchTarget target, GenerationResult generated) {
        if (project.isDisposed() || manager.isDisposed()) return;
        if (!BatchTargetCollector.isCurrent(project, target)) {
            Messages.showInfoMessage(project, "源码已修改或不可用，请重新收集该方法。", "批量结果已失效");
            return;
        }
        String identity = key.batchId() + ":" + key.targetId() + ":" + key.sourceHash();
        if (focusExistingReview(manager, identity, generated)) return;
        var frozen = store.freezeSelected(key);
        var draft = frozen == null ? BatchResultCopies.copy(generated) : frozen.get();
        var proof = draft.getValidationResult().getCandidateEvidence();
        boolean passed = draft.getRuntimeValidationReport().getStatus() == ClassJUnitStatus.PASSED;
        if (passed && proof != null) {
            new Task.Backgroundable(project, "核验审阅草稿", true) {
                private boolean current;
                @Override public void run(@NotNull ProgressIndicator indicator) {
                    current = CandidateEvidenceFactory.isCurrent(project, proof);
                    indicator.checkCanceled();
                }
                @Override public void onSuccess() {
                    if (project.isDisposed() || manager.isDisposed() || batchContent.getManager() != manager) return;
                    if (!BatchTargetCollector.isCurrent(project, target)) {
                        Messages.showInfoMessage(project, "源码已修改或不可用，请重新收集该方法。", "批量结果已失效");
                        return;
                    }
                    if (focusExistingReview(manager, identity, generated)) return;
                    if (!Objects.equals(frozen, store.freezeSelected(key))) {
                        openReview(project, manager, store, batches, batchContent, single, key, target, generated);
                        return;
                    }
                    if (!current || !CandidateEvidenceFactory.hasCurrentRoots(project, proof)) invalidateProof(draft);
                    showReview(project, manager, store, batches, batchContent, single, key, target, generated, identity, draft, frozen != null);
                }
            }.queue();
            return;
        }
        if (passed) invalidateProof(draft);
        showReview(project, manager, store, batches, batchContent, single, key, target, generated, identity, draft, frozen != null);
    }

    private static boolean focusExistingReview(ContentManager manager, String identity, GenerationResult generated) {
        for (Content existing : manager.getContents()) {
            if (identity.equals(existing.getUserData(REVIEW_KEY))) {
                ((UnitMindToolWindowPanel) existing.getComponent()).offerBatchVersion(generated);
                manager.setSelectedContent(existing);
                return true;
            }
        }
        return false;
    }

    private static void invalidateProof(GenerationResult draft) {
        if (draft.getGeneratedTestFile() != null) {
            GenerationEvidenceInvalidator.testEdited(draft, draft.getGeneratedTestFile().getContent());
        }
    }

    private static void showReview(Project project, ContentManager manager, BatchReviewStore store, BatchToolWindowPanel batches,
            Content batchContent, Content single, BatchReviewStore.Key key, BatchTarget target, GenerationResult generated,
            String identity, GenerationResult draft, boolean hadSelection) {
        var source = ReadAction.compute(() -> {
            var file = BatchTargetCollector.resolveSource(project, target.sourcePath());
            return file == null ? null : PsiManager.getInstance(project).findFile(file);
        });
        if (source == null || !BatchTargetCollector.isCurrent(project, target)) {
            Messages.showInfoMessage(project, "源码已修改或不可用，请重新收集该方法。", "批量结果已失效");
            return;
        }
        var review = new UnitMindToolWindowPanel(project);
        review.openBatchResult(source, draft);
        if (hadSelection) review.offerBatchVersion(generated);
        review.configureWorkspaceNavigation(true, () -> manager.setSelectedContent(batchContent), () -> manager.setSelectedContent(single));
        review.setReviewBatchId(key.batchId());
        review.bindReview((updated, busy) -> {
            store.select(key, updated, busy);
            batches.refreshReviewedDraft(key);
        }, (code, hash) -> store.edit(key, code, hash), hash -> {
            store.committed(key, hash);
            batches.refreshReviewedDraft(key);
        });
        var content = ContentFactory.getInstance().createContent(review, "审阅 · " + target.displayName(), true);
        content.putUserData(REVIEW_KEY, identity);
        content.setDisposer(review);
        manager.addContent(content);
        manager.setSelectedContent(content);
    }
}
