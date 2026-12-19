package com.casc.unittestagent.action;

import com.casc.unittestagent.toolwindow.BatchToolWindowPanel;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindowManager;
import org.jetbrains.annotations.NotNull;
import java.util.Arrays;

/** Editor/project-view entry point; scanning and generation always run off the event thread. */
public final class GenerateBatchTestsAction extends AnAction {
    @Override public void actionPerformed(@NotNull AnActionEvent event) {
        var project = event.getProject(); if (project == null) return;
        var files = selected(event);
        var window = ToolWindowManager.getInstance(project).getToolWindow("UnitMind");
        if (window == null) { Messages.showInfoMessage(project, "请先打开 UnitMind 工具窗口。", "批量生成"); return; }
        window.show(() -> ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) return;
            for (var content : window.getContentManager().getContents()) {
                if (content.getComponent() instanceof BatchToolWindowPanel panel) {
                    window.getContentManager().setSelectedContent(content);
                    if (files.length > 0) panel.loadSources(Arrays.asList(files));
                    return;
                }
            }
        }));
    }
    @Override public void update(@NotNull AnActionEvent event) {
        var files = selected(event);
        event.getPresentation().setEnabledAndVisible(event.getProject() != null && Arrays.stream(files)
                .anyMatch(file -> file.isDirectory() || "java".equalsIgnoreCase(file.getExtension())));
    }
    private VirtualFile[] selected(AnActionEvent event) {
        var files = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
        if (files != null) return files;
        var file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        return file == null ? new VirtualFile[0] : new VirtualFile[]{file};
    }
}
