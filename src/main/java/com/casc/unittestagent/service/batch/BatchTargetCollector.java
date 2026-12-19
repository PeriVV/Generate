package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.BatchTarget;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.OperationContext;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiManager;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Bounded collection of top-level concrete business methods; no model request or project mutation. */
public final class BatchTargetCollector {
    public static final int MAX_TARGETS = 500;
    private static final int MAX_VISITED = 20000;
    private static final Set<String> SKIP_DIRECTORIES = Set.of(".git", ".idea", ".gradle", "build", "target", "out", "node_modules", "generated", "generated-sources", "generated-test-sources");
    public record CollectionResult(List<BatchTarget> targets, List<String> skipped) {
        public CollectionResult { targets = List.copyOf(targets); skipped = List.copyOf(skipped); }
    }

    public List<BatchTarget> collect(Project project, Collection<VirtualFile> roots, BooleanSupplier cancelled) {
        return collectDetailed(project, roots, cancelled).targets();
    }

    public CollectionResult collectDetailed(Project project, Collection<VirtualFile> roots, BooleanSupplier cancelled) {
        Objects.requireNonNull(project, "project"); Objects.requireNonNull(roots, "roots");
        var operation = OperationContext.capture(cancelled); var queue = new ArrayDeque<VirtualFile>();
        var analyzer = new JavaSourceAnalyzer();
        roots.stream().filter(Objects::nonNull).sorted(Comparator.comparing(VirtualFile::getPath)).forEach(queue::addLast);
        var visited = new HashSet<String>(); var targets = new LinkedHashMap<String, BatchTarget>(); var skipped = new ArrayList<String>();
        while (!queue.isEmpty()) {
            operation.checkCancelled();
            if (project.isDisposed()) throw new IllegalStateException("项目已关闭，无法继续收集批量目标。");
            var file = queue.removeFirst();
            if (!visited.add(file.getPath())) continue;
            if (visited.size() > MAX_VISITED) throw new IllegalArgumentException("选择范围过大，请缩小到源码目录或部分 Java 文件（最多扫描 " + MAX_VISITED + " 项）。");
            boolean eligible = ReadAction.compute(() -> inProject(project, file));
            if (!eligible) { addSkipped(skipped, file.getPath() + "：跳过项目范围外、测试、生成、排除或输出文件。"); continue; }
            if (file.isDirectory()) {
                Arrays.stream(file.getChildren()).sorted(Comparator.comparing(VirtualFile::getName)).forEach(queue::addLast);
                continue;
            }
            if (!"java".equalsIgnoreCase(file.getExtension())) continue;
            var snapshot = ReadAction.compute(() -> snapshot(project, file));
            if (snapshot == null) { addSkipped(skipped, file.getPath() + "：不是可分析的 Java 源文件。"); continue; }
            try {
                String path = file.getPath();
                analyzer.scanTargets(snapshot.text(), methodId -> {
                    String identity = path + "#" + methodId;
                    targets.computeIfAbsent(identity, key -> new BatchTarget(CodeFingerprint.sha256(key),
                            path, methodId, snapshot.hash(), methodId));
                    if (targets.size() > MAX_TARGETS) throw new TooManyTargetsException();
                }, reason -> addSkipped(skipped, file.getName() + reason), operation::checkCancelled);
            } catch (TooManyTargetsException tooMany) {
                throw new IllegalArgumentException("批量目标超过 " + MAX_TARGETS + " 个方法，请缩小选择范围后重试。");
            } catch (com.intellij.openapi.progress.ProcessCanceledException cancelledWork) { throw cancelledWork; }
            catch (RuntimeException unsupported) { addSkipped(skipped, file.getName() + "：" + safeMessage(unsupported)); }
        }
        var sorted = targets.values().stream().sorted(Comparator.comparing(BatchTarget::sourcePath).thenComparing(BatchTarget::methodSignature)).toList();
        return new CollectionResult(sorted, skipped);
    }

    public static String currentSourceHash(Project project, String path) {
        if (project == null || project.isDisposed() || path == null) return "";
        return ReadAction.compute(() -> {
            var file = resolveSource(project, path);
            if (file == null || !file.isValid()) return "";
            var snapshot = snapshot(project, file); return snapshot == null ? "" : snapshot.hash();
        });
    }

    public static boolean isCurrent(Project project, BatchTarget target) {
        return target != null && !target.sourceHash().isBlank() && target.sourceHash().equals(currentSourceHash(project, target.sourcePath()));
    }

    /** Resolve through this project's actual VFS roots, retaining the file system and document identity. */
    public static VirtualFile resolveSource(Project project, String path) {
        if (project == null || project.isDisposed() || path == null || path.isBlank()) return null;
        return ReadAction.compute(() -> {
            String normalized = path.replace('\\', '/');
            var roots = new LinkedHashSet<VirtualFile>();
            Collections.addAll(roots, ProjectRootManager.getInstance(project).getContentSourceRoots());
            Collections.addAll(roots, ProjectRootManager.getInstance(project).getContentRoots());
            for (var root : roots.stream().sorted(Comparator.comparingInt((VirtualFile file) -> file.getPath().length()).reversed()).toList()) {
                String rootPath = root.getPath(); String prefix = rootPath.endsWith("/") ? rootPath : rootPath + "/";
                VirtualFile candidate = normalized.equals(rootPath) ? root
                        : normalized.startsWith(prefix) ? root.findFileByRelativePath(normalized.substring(prefix.length())) : null;
                if (candidate != null && candidate.isValid()) return candidate;
            }
            var local = LocalFileSystem.getInstance().findFileByPath(normalized);
            return local != null && local.isValid() ? local : null;
        });
    }

    private static boolean inProject(Project project, VirtualFile file) {
        if (!file.isValid() || !file.isInLocalFileSystem() || SKIP_DIRECTORIES.contains(file.getName()) && file.isDirectory()) return false;
        var index = ProjectFileIndex.getInstance(project);
        if (index.isExcluded(file) || index.isInTestSourceContent(file)
                || com.intellij.openapi.roots.GeneratedSourcesFilter.isGeneratedSourceByAnyFilter(file, project)) return false;
        String path = file.getPath().replace('\\', '/');
        if (path.contains("/src/test/") || path.contains("/src/testFixtures/") || path.contains("/generated/") || path.contains("/generated-sources/")
                || path.contains("/build/") || path.contains("/target/") || path.contains("/out/")) return false;
        if (!file.isDirectory()) return index.isInSourceContent(file) && !file.getName().equals("module-info.java") && !file.getName().equals("package-info.java");
        String base = project.getBasePath();
        return index.isInContent(file) || base != null && (path.equals(base.replace('\\', '/')) || path.startsWith(base.replace('\\', '/') + "/"));
    }

    private record SourceSnapshot(String text, String hash) { }
    private static SourceSnapshot snapshot(Project project, VirtualFile file) {
        var psi = PsiManager.getInstance(project).findFile(file);
        if (!(psi instanceof PsiJavaFile)) return null;
        var document = FileDocumentManager.getInstance().getCachedDocument(file);
        String text = document == null ? psi.getText() : document.getText();
        return new SourceSnapshot(text, CodeFingerprint.sha256(text));
    }
    private static void addSkipped(List<String> skipped, String message) {
        if (skipped.size() < 2000) skipped.add(message);
        else if (skipped.size() == 2000) skipped.add("更多跳过说明已省略，请缩小范围查看完整原因。");
    }
    private static String safeMessage(Throwable error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private static final class TooManyTargetsException extends RuntimeException { }
}
