package com.casc.unittestagent.writer;

import com.casc.unittestagent.coverage.CandidateEvidenceFactory;
import com.casc.unittestagent.model.CandidateEvidence;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.CheckedDisposable;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent;
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Monitors IDE changes from the start of the background proof check through the final write. */
final class EnvironmentChangeGuard implements BulkFileListener, DocumentListener, AutoCloseable {
    private final CandidateEvidence evidence;
    private final Set<Path> inputs = new HashSet<>();
    private final Set<Path> directories = new HashSet<>();
    private final Set<Path> ancestors = new HashSet<>();
    private final CheckedDisposable lifetime = Disposer.newCheckedDisposable();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean changed;

    EnvironmentChangeGuard(Project project, CandidateEvidence evidence) {
        this.evidence = evidence;
        evidence.inputs().forEach((path, stamp) -> {
            var key = pathKey(path);
            inputs.add(key);
            if (stamp.startsWith("DIRECTORY:")) directories.add(key);
            for (Path parent = key.getParent(); parent != null; parent = parent.getParent()) ancestors.add(parent);
        });
        try {
            ApplicationManager.getApplication().getMessageBus().connect(lifetime).subscribe(VirtualFileManager.VFS_CHANGES, this);
            EditorFactory.getInstance().getEventMulticaster().addDocumentListener(this, lifetime);
            if (project != null && !Disposer.tryRegister(project, lifetime)) {
                throw new IllegalStateException("项目已关闭，已阻止写入。");
            }
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    @Override
    public void before(@NotNull List<? extends VFileEvent> events) {
        for (VFileEvent event : events) {
            if (changed) return;
            if (!event.getFileSystem().getProtocol().equals("file")) continue;
            boolean relevant;
            if (event instanceof VFileMoveEvent move) {
                relevant = affects(move.getOldPath()) || affects(move.getNewPath());
            } else if (event instanceof VFilePropertyChangeEvent property && property.isRename()) {
                relevant = affects(property.getOldPath()) || affects(property.getNewPath());
            } else {
                relevant = affects(event.getPath());
            }
            if (relevant) {
                changed = true;
                return;
            }
        }
    }

    @Override
    public void documentChanged(@NotNull DocumentEvent event) {
        if (changed) return;
        var file = FileDocumentManager.getInstance().getFile(event.getDocument());
        if (file != null && file.isInLocalFileSystem() && inputs.contains(pathKey(file.getPath()))) changed = true;
    }

    boolean isCurrent(Project project) {
        return !closed.get() && !lifetime.isDisposed() && !changed && CandidateEvidenceFactory.hasCurrentRoots(project, evidence);
    }

    private boolean affects(String path) {
        Path key = pathKey(path);
        return inputs.contains(key) || ancestors.contains(key) || directories.contains(key.getParent());
    }

    private static Path pathKey(String path) {
        return Path.of(SystemInfo.isFileSystemCaseSensitive ? path : path.toLowerCase(Locale.ROOT)).normalize();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && !lifetime.isDisposed()) Disposer.dispose(lifetime);
    }
}
