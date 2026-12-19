package com.casc.unittestagent.ui.component;

import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.search.GlobalSearchScope;

import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/** Resolves reported frames by class identity, including tests that exist only in the preview. */
public record ReportNavigation(Project project, String sourcePath, String sourceClass,
                               String methodLabel, String testClass, IntConsumer openPreviewLine) {
    private static final Pattern FRAME = Pattern.compile("([\\w.$/]+)\\.[^\\s(]+\\(([^():]+):(\\d+)\\)");
    public static final ReportNavigation NONE = new ReportNavigation(null, "", "", "", "", null);

    public ReportNavigation {
        sourcePath = value(sourcePath); sourceClass = value(sourceClass);
        methodLabel = value(methodLabel); testClass = value(testClass);
    }

    public String fileLabel() {
        int slash = Math.max(sourcePath.lastIndexOf('/'), sourcePath.lastIndexOf('\\'));
        return sourcePath.isBlank() ? "未提供文件" : sourcePath.substring(slash + 1);
    }

    public boolean sourceMatches(String hash) {
        if (sourcePath.isBlank() || hash == null || hash.isBlank()) return true;
        return ReadAction.compute(() -> {
            var file = sourceFile();
            if (file == null || !file.isValid()) return false;
            var document = FileDocumentManager.getInstance().getDocument(file);
            return document != null && CodeFingerprint.sha256(document.getText()).equals(hash);
        });
    }

    public boolean canOpenSource() { return project != null && !project.isDisposed() && !sourcePath.isBlank(); }

    public boolean openSource(int oneBasedLine) { return canOpenSource() && open(sourceFile(), oneBasedLine); }

    public boolean openFrame(String frame) {
        var location = parseFrame(frame);
        if (location == null || project == null || project.isDisposed()) return false;
        String owner = topLevel(location.className());
        if (!testClass.isBlank() && owner.equals(topLevel(testClass)) && openPreviewLine != null) {
            openPreviewLine.accept(location.line());
            return true;
        }
        if (owner.equals(topLevel(sourceClass))) return openSource(location.line());
        if (DumbService.isDumb(project)) return false;
        VirtualFile file = ReadAction.compute(() -> {
            var type = JavaPsiFacade.getInstance(project).findClass(owner, GlobalSearchScope.projectScope(project));
            return type == null || type.getContainingFile() == null ? null : type.getContainingFile().getVirtualFile();
        });
        return open(file, location.line());
    }

    private VirtualFile sourceFile() { return LocalFileSystem.getInstance().findFileByPath(sourcePath); }

    private boolean open(VirtualFile file, int line) {
        if (file == null || !file.isValid() || line <= 0) return false;
        var document = FileDocumentManager.getInstance().getDocument(file);
        // A stale location must not silently jump to an unrelated last line.
        if (document == null || line > document.getLineCount()) return false;
        var editor = FileEditorManager.getInstance(project).openTextEditor(new OpenFileDescriptor(project, file, line - 1, 0), true);
        if (editor == null) return false;
        editor.getSelectionModel().setSelection(document.getLineStartOffset(line - 1), document.getLineEndOffset(line - 1));
        return true;
    }

    public static FrameLocation parseFrame(String frame) {
        var match = FRAME.matcher(value(frame));
        if (!match.find()) return null;
        String name = match.group(1);
        name = name.substring(name.lastIndexOf('/') + 1);
        try {
            int line = Integer.parseInt(match.group(3));
            return line > 0 ? new FrameLocation(name, match.group(2), line) : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    public record FrameLocation(String className, String fileName, int line) { }
    private static String topLevel(String name) { return value(name).split("\\$", 2)[0]; }
    private static String value(String text) { return text == null ? "" : text; }
}
