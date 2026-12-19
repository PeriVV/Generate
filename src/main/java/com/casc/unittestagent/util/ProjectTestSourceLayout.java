package com.casc.unittestagent.util;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.TestModuleProperties;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.psi.PsiFile;
import org.jetbrains.jps.model.java.JavaSourceRootType;

import javax.lang.model.SourceVersion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

/** Resolves Java test locations from the imported IDEA module model. */
public final class ProjectTestSourceLayout {
    private static final Path CONVENTIONAL_TEST_ROOT = Path.of("src", "test", "java");

    public static Path targetFile(PsiFile source, String packageName, String fileName) {
        if (!packageName.isEmpty() && !SourceVersion.isName(packageName)) {
            throw new IllegalStateException("生成的 Java 包名无效，无法确定测试文件目录。");
        }
        var layout = ReadAction.compute(() -> {
            var file = source.getVirtualFile();
            var index = ProjectFileIndex.getInstance(source.getProject());
            Module module = index.getModuleForFile(file);
            var content = index.getContentRootForFile(file);
            var sourcePath = Path.of(file.getPath());
            Path moduleDirectory = moduleDirectory(sourcePath, content == null ? null : Path.of(content.getPath()));
            return new Layout(sourcePath, moduleDirectory, module == null ? List.of() : roots(testModule(module)));
        });
        if (layout.roots().isEmpty()) {
            if (layout.directory() == null) {
                // Preserve export for files outside an imported module or conventional Java layout.
                return layout.source().getParent().resolve("generated-test").resolve(fileName);
            }
            return packagePath(defaultRoot(layout.directory()), packageName).resolve(fileName);
        }

        Path standardRoot = layout.directory() == null ? null : defaultRoot(layout.directory());
        var candidates = layout.roots().stream().filter(root -> root.accepts(packageName))
                .sorted(Comparator.<Root>comparingInt(root -> root.prefix().length()).reversed()
                        .thenComparing(root -> !root.path().equals(standardRoot)))
                .map(root -> root.target(packageName, fileName)).distinct().toList();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("模块已配置测试源码根，但其包前缀与生成的包名不匹配：" + packageName);
        }
        var existing = candidates.stream().filter(Files::isRegularFile).toList();
        if (existing.size() > 1) {
            throw new IllegalStateException("多个测试源码根中存在同名测试文件，请先消除写入目标歧义：" + fileName);
        }
        return existing.isEmpty() ? candidates.get(0) : existing.get(0);
    }

    public static Module testModule(Module source) {
        String name = source.getName();
        if (name.endsWith(".main")) {
            // Gradle often imports the main and test source sets as separate IDEA modules.
            var test = ModuleManager.getInstance(source.getProject()).findModuleByName(
                    name.substring(0, name.length() - ".main".length()) + ".test");
            if (test != null) {
                String owner = TestModuleProperties.getInstance(test).getProductionModuleName();
                if (owner != null && !owner.isBlank()) return owner.equals(name) ? test : source;
                var dependencies = new HashSet<Module>();
                ModuleUtilCore.getDependencies(test, dependencies);
                if (dependencies.contains(source)) return test;
            }
        }
        return source;
    }

    public static Path rootForDependencySetup(Module testModule, Path moduleDirectory) {
        return ReadAction.compute(() -> {
            var configured = roots(testModule);
            return configured.isEmpty() ? defaultRoot(moduleDirectory) : configured.get(0).path();
        });
    }

    public static Path moduleDirectory(Path source, Path contentRoot) {
        // Detached files and older imports can still use the conventional project layout.
        for (Path parent = source.getParent(); parent != null && parent.getParent() != null; parent = parent.getParent()) {
            if (parent.endsWith(Path.of("src", "main", "java"))) {
                return parent.getParent().getParent().getParent();
            }
            if (parent.equals(contentRoot)) break;
        }
        return contentRoot;
    }

    private static List<Root> roots(Module module) {
        var result = new ArrayList<Root>();
        for (var entry : ModuleRootManager.getInstance(module).getContentEntries()) {
            for (var folder : entry.getSourceFolders()) {
                if (folder.getRootType() != JavaSourceRootType.TEST_SOURCE) continue;
                var properties = folder.getJpsElement().getProperties(JavaSourceRootType.TEST_SOURCE);
                if (properties != null && properties.isForGeneratedSources()) continue;
                result.add(new Root(Path.of(VfsUtilCore.urlToPath(folder.getUrl())), folder.getPackagePrefix()));
            }
        }
        return result;
    }

    private static Path defaultRoot(Path directory) {
        return directory.resolve(CONVENTIONAL_TEST_ROOT);
    }

    private static Path packagePath(Path root, String packageName) {
        return packageName.isEmpty() ? root : root.resolve(packageName.replace('.', java.io.File.separatorChar));
    }

    private record Layout(Path source, Path directory, List<Root> roots) { }

    private record Root(Path path, String prefix) {
        boolean accepts(String packageName) {
            return prefix.isEmpty() || packageName.equals(prefix) || packageName.startsWith(prefix + ".");
        }

        Path target(String packageName, String fileName) {
            String suffix = prefix.isEmpty() ? packageName : packageName.equals(prefix) ? "" : packageName.substring(prefix.length() + 1);
            return packagePath(path, suffix).resolve(fileName);
        }
    }

    private ProjectTestSourceLayout() { }
}
