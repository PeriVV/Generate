package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.CandidateEvidence;
import com.casc.unittestagent.model.CandidateIdentity;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.ProjectFileText;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.vfs.LocalFileSystem;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.TreeMap;

/** Captures inputs before compilation and rechecks them before evidence is used for writing. */
public final class CandidateEvidenceFactory {
    private CandidateEvidenceFactory() { }

    public static CandidateEvidence capture(ProjectTestEnvironment environment, String code) {
        var inputs = new TreeMap<String, String>();
        if (!environment.getSourceFilePath().isBlank()) add(inputs, Path.of(environment.getSourceFilePath()));
        var dependencies = new LinkedHashSet<>(environment.getPlatformClasspath());
        dependencies.addAll(environment.getRuntimeClasspath());
        dependencies.addAll(environment.getAnnotationProcessorPath());
        var production = environment.productionCompilation;
        if (production != null) {
            dependencies.addAll(production.classpath);
            dependencies.addAll(production.annotationProcessorPath);
        }
        addFiles(inputs, dependencies);
        // javac can load any Java source from -sourcepath, including qualified references,
        // transitive symbols and names introduced by annotation processing.
        var sourceRoots = environment.getSourcePath();
        if (production != null) sourceRoots.addAll(production.sourcePath);
        for (File root : sourceRoots) {
            Path path = root.toPath();
            if (!Files.isDirectory(path)) {
                add(inputs, path);
                continue;
            }
            try (var contents = Files.walk(path, java.nio.file.FileVisitOption.FOLLOW_LINKS)) {
                contents.filter(entry -> Files.isDirectory(entry) || entry.getFileName().toString().endsWith(".java"))
                        .forEach(entry -> add(inputs, entry));
            } catch (IOException ex) {
                throw new IllegalStateException("无法捕获 javac 源路径快照。", ex);
            }
        }
        addExecutable(inputs, environment.getJavaExecutable());
        for (File root : environment.getSourcePath()) add(inputs, root.toPath().resolve("module-info.java"));
        if (environment.getProject() != null && environment.getProject().getBasePath() != null)
            add(inputs, Path.of(environment.getProject().getBasePath(), ".idea", "compiler.xml"));
        var runtime = environment.getRuntimeConfiguration();
        for (File input : runtime.getConfigurationInputs()) add(inputs, input.toPath(), true);
        addExecutable(inputs, runtime.getJavaExecutable());
        Path directory = !environment.getSourceFilePath().isBlank() ? Path.of(environment.getSourceFilePath()).getParent()
                : environment.getWorkingDirectory() == null ? null : environment.getWorkingDirectory().toPath();
        Path boundary = environment.getProject() == null || environment.getProject().getBasePath() == null
                ? directory : Path.of(environment.getProject().getBasePath());
        if (boundary != null && directory != null && !directory.startsWith(boundary)) boundary = null;
        for (Path current = directory; current != null; current = current.getParent()) {
            for (String name : new String[]{"pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
                    "settings.gradle.kts", "gradle.properties", ".unitmind/test-runtime.json", ".mvn/maven.config",
                    ".mvn/jvm.config", ".mvn/extensions.xml", "gradle/wrapper/gradle-wrapper.properties",
                    ".mvn/wrapper/maven-wrapper.properties"}) add(inputs, current.resolve(name));
            if (current.equals(boundary) || boundary != null && !current.startsWith(boundary)) break;
        }
        // An absent file is also an input: creating a local override invalidates old proof.
        if (boundary != null) add(inputs, boundary.resolve(".unitmind/test-runtime.json"));
        add(inputs, Path.of(System.getProperty("user.home"), ".m2", "settings.xml"));
        long revision = rootsRevision(environment.getProject());
        String settings = environment.getPlatformClasspath() + "\n" + environment.getRuntimeClasspath() + "\n"
                + environment.getAnnotationProcessorPath() + "\n" + environment.getSourcePath() + "\n"
                + environment.isProcessorsFromClasspath() + "\n" + environment.isProcessorModulePath() + "\n"
                + environment.getJavaExecutable() + "\n" + environment.getLanguageFeature() + "\n" + environment.getCompilerLevelOptions() + "\n"
                + environment.isPreviewLanguage() + "\n" + environment.isJpms() + "\n" + environment.getProductionModuleName() + "\n"
                + environment.getAnnotationProcessors() + "\n" + new TreeMap<>(environment.getAnnotationProcessorOptions())
                + "\n" + runtime.getJvmArguments() + "\n" + new TreeMap<>(runtime.getSystemProperties())
                + "\n" + new TreeMap<>(runtime.getEnvironment()) + "\n" + new java.util.TreeSet<>(runtime.getExcludedEnvironment())
                + "\n" + runtime.isInheritEnvironment() + "\n" + runtime.getWorkingDirectory() + "\n" + runtime.getJavaExecutable();
        if (production != null) settings += "\n" + production.compilerLevelOptions + "\n" + production.previewLanguage
                + "\n" + production.sourcePath + "\n" + production.classpath + "\n" + environment.testCompilationRoots
                + "\n" + production.annotationProcessorPath + "\n" + production.annotationProcessors
                + "\n" + new TreeMap<>(production.annotationProcessorOptions) + "\n" + production.processorModulePath
                + "\n" + production.processorsFromClasspath;
        String environmentHash = CodeFingerprint.sha256(settings + "\n" + revision + "\n" + inputs);
        return new CandidateEvidence(new CandidateIdentity(CodeFingerprint.sha256(environment.getSourceText()),
                CodeFingerprint.sha256(code), environmentHash), revision, inputs);
    }

    public static boolean isCurrent(Project project, CandidateEvidence evidence) {
        if (!hasCurrentRoots(project, evidence)) return false;
        return evidence.inputs().entrySet().stream().allMatch(entry -> entry.getValue().equals(
                stamp(Path.of(entry.getKey()), entry.getValue().startsWith("TEXT:"))))
                && hasCurrentRoots(project, evidence);
    }

    /** Cheap project-model check for callers holding the IDE write lock. */
    public static boolean hasCurrentRoots(Project project, CandidateEvidence evidence) {
        return evidence != null && (project == null || !project.isDisposed())
                && rootsRevision(project) == evidence.projectRootsRevision();
    }

    private static long rootsRevision(Project project) {
        return project == null ? 0 : ReadAction.compute(() -> ProjectRootModificationTracker.getInstance(project).getModificationCount());
    }

    private static void addExecutable(Map<String, String> inputs, String executable) {
        if (executable == null || executable.isBlank()) return;
        Path binary = Path.of(executable).toAbsolutePath().normalize();
        add(inputs, binary);
        if (binary.getParent() != null && binary.getParent().getParent() != null) {
            add(inputs, binary.getParent().getParent().resolve("release"));
            add(inputs, binary.getParent().resolve(binary.getFileName().toString().endsWith(".exe") ? "javac.exe" : "javac"));
        }
    }

    private static void addFiles(Map<String, String> inputs, Collection<File> files) {
        for (File file : files) {
            if (file == null) continue;
            Path path = file.toPath();
            if (Files.isDirectory(path)) {
                try (var contents = Files.walk(path)) {
                    contents.forEach(entry -> add(inputs, entry));
                } catch (IOException ex) { throw new IllegalStateException("无法捕获测试环境目录快照。", ex); }
            } else add(inputs, path);
        }
    }

    private static void add(Map<String, String> inputs, Path path) {
        add(inputs, path, false);
    }

    private static void add(Map<String, String> inputs, Path path, boolean configurationText) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!configurationText && inputs.containsKey(absolute.toString())) return;
        String value = stamp(absolute, configurationText);
        if (value.equals("UNREADABLE")) throw new IllegalStateException("无法读取验证输入：" + absolute.getFileName());
        inputs.put(absolute.toString(), value);
    }

    private static String stamp(Path path, boolean configurationText) {
        if (ApplicationManager.getApplication() != null) ProgressManager.checkCanceled();
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (attributes.isDirectory()) return "DIRECTORY:" + attributes.lastModifiedTime();
            if (!attributes.isRegularFile()) return "UNREADABLE";
            String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            String disk = ProjectFileText.diskHash(path);
            if (!configurationText && !(name.endsWith(".java") || name.endsWith(".xml") || name.endsWith(".json")
                    || name.endsWith(".properties") || name.endsWith(".gradle") || name.endsWith(".kts")
                    || name.endsWith(".config") || name.endsWith(".txt") || name.equals("release")))
                return "BINARY:" + attributes.size() + ":" + attributes.lastModifiedTime() + ":" + disk;
            String live = ApplicationManager.getApplication() == null ? "" : ReadAction.compute(() -> {
                var virtual = LocalFileSystem.getInstance().findFileByNioFile(path);
                var document = virtual == null ? null : FileDocumentManager.getInstance().getCachedDocument(virtual);
                return document == null || !FileDocumentManager.getInstance().isDocumentUnsaved(document)
                        ? "" : CodeFingerprint.sha256(document.getText());
            });
            return "TEXT:" + disk + ":" + live;
        } catch (NoSuchFileException missing) {
            return "ABSENT";
        } catch (IOException ex) {
            return "UNREADABLE";
        }
    }
}
