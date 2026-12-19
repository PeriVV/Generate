package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.CompileDiagnostic;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public class TestSandboxCompilerTest extends TestCase {
    public void testSelectedJava11SdkRejectsNewerApiBeforeRuntime() throws Exception {
        String java11 = System.getProperty("unitmind.test.java11.home", "");
        if (java11.isBlank()) return;
        Path root = Files.createTempDirectory("unitmind-selected-sdk-");
        try {
            var environment = environment(root);
            environment.javaExecutable = Path.of(java11, "bin", "java").toString();
            environment.languageFeature = 11;
            environment.sourceFileName = "Subject.java";
            environment.sourcePackage = "sample";
            environment.sourceText = "package sample; public class Subject { public String value() { return \"value\"; } }";
            var file = new com.casc.unittestagent.model.GeneratedTestFile();
            file.setPackageName("sample"); file.setClassName("SubjectTest");
            String candidate = "package sample; class SubjectTest { String value() { return new Subject().value().stripIndent(); } }";
            try (var artifact = new TestSandboxCompiler().compile(environment, file, candidate, "sample.Subject")) {
                assertFalse("A host-JDK API must not pass validation for the selected Java11 SDK", artifact.isSuccessful());
                assertEquals(1, artifact.getDiagnostics().size());
                var diagnostic = artifact.getDiagnostics().get(0);
                assertEquals(diagnostic.getMessage(), "TEST_SOURCE", diagnostic.getSourceOrigin());
                assertEquals("CANNOT_FIND_SYMBOL", diagnostic.getCode());
                assertTrue(diagnostic.isRepairable());
                assertTrue(diagnostic.getMessage().contains("stripIndent"));
            }
            candidate = candidate.replace(".stripIndent()", "");
            try (var artifact = new TestSandboxCompiler().compile(environment, file, candidate, "sample.Subject")) {
                assertTrue(artifact.getDiagnostics().toString(), artifact.isSuccessful());
                try (var bytes = new java.io.DataInputStream(Files.newInputStream(artifact.getClasses().resolve("sample/SubjectTest.class")))) {
                    assertEquals(0xCAFEBABE, bytes.readInt());
                    bytes.readUnsignedShort();
                    assertEquals(55, bytes.readUnsignedShort());
                }
                assertEquals(environment.javaExecutable, artifact.getJavaExecutable());
            }
        } finally { deleteTree(root); }
    }

    public void testModuleJavacImplicitDependencyKeepsItsOwnLocation() throws Exception {
        Path root = Files.createTempDirectory("unitmind-dependency-diagnostic-");
        try {
            Path subject = root.resolve("Subject.java"), test = root.resolve("SubjectTest.java");
            Path dependency = root.resolve("Dependency.java");
            Files.writeString(dependency, "class Dependency {\n  missing.library.Type value;\n}\n");
            var diagnostic = compilerDiagnostic(dependency.toUri().toString(), "package missing.library does not exist",
                    2, 18, test, subject, java.util.List.of(subject, test), java.util.List.of(root));
            assertEquals("TARGET_SOURCE", diagnostic.getSourceOrigin());
            assertEquals("Dependency.java", diagnostic.getSourcePath());
            assertEquals(2, diagnostic.getLine()); assertEquals(18, diagnostic.getColumn());
            assertEquals("missing.library.Type value;", diagnostic.getSnippet());
            assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacExplicitDependencyOutsideSourceRootsIsProduction() throws Exception {
        Path root = Files.createTempDirectory("unitmind-explicit-dependency-");
        try {
            Path dependency = root.resolve("Dependency.java");
            Files.writeString(dependency, "class Dependency { Missing value; }");
            var diagnostic = compilerDiagnostic(dependency.toString(), "cannot find symbol", 1, 20,
                    root.resolve("SubjectTest.java"), root.resolve("Subject.java"),
                    java.util.List.of(dependency), java.util.List.of());
            assertEquals("TARGET_SOURCE", diagnostic.getSourceOrigin());
            assertEquals("Dependency.java", diagnostic.getSourcePath());
            assertFalse(diagnostic.getSnippet().isBlank()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacOnlyExplicitCandidateLocationIsRepairable() throws Exception {
        Path root = Files.createTempDirectory("unitmind-candidate-location-");
        try {
            Path test = root.resolve("SubjectTest.java"), subject = root.resolve("Subject.java");
            var diagnostic = compilerDiagnostic(test.toUri().toString(), "cannot find symbol", 1, 4,
                    test, subject, java.util.List.of(test, subject), java.util.List.of(root));
            assertEquals("TEST_SOURCE", diagnostic.getSourceOrigin());
            assertEquals("SubjectTest.java", diagnostic.getSourcePath());
            assertEquals("class SubjectTest {}", diagnostic.getSnippet()); assertTrue(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacUnlocatedErrorDoesNotBorrowCandidateName() throws Exception {
        Path root = Files.createTempDirectory("unitmind-unknown-location-");
        try {
            var diagnostic = compilerDiagnostic(null, "compilation failed while processing SubjectTest.java",
                    -1, -1, root.resolve("SubjectTest.java"), root.resolve("Subject.java"),
                    java.util.List.of(), java.util.List.of(root));
            assertEquals("UNKNOWN", diagnostic.getSourceOrigin()); assertEquals("", diagnostic.getSourcePath());
            assertEquals("", diagnostic.getSnippet()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacUntrustedUrlDoesNotReadItsSourceOrBorrowCandidateName() throws Exception {
        Path root = Files.createTempDirectory("unitmind-untrusted-location-");
        try {
            Path outside = root.resolve("Outside.java");
            Files.writeString(outside, "content outside configured sources");
            var diagnostic = compilerDiagnostic(outside.toUri().toString(), "SubjectTest.java cannot find symbol",
                    1, 1, root.resolve("SubjectTest.java"), root.resolve("Subject.java"),
                    java.util.List.of(), java.util.List.of());
            assertEquals("UNKNOWN", diagnostic.getSourceOrigin()); assertEquals("Outside.java", diagnostic.getSourcePath());
            assertEquals("", diagnostic.getSnippet()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJdkAttributesImplicitDependencyErrorToProduction() throws Exception {
        Path root = Files.createTempDirectory("unitmind-module-dependency-");
        try {
            Path sourceRoot = Files.createDirectories(root.resolve("source"));
            Path classes = Files.createDirectories(root.resolve("classes"));
            Path subject = sourceRoot.resolve("Subject.java"), test = sourceRoot.resolve("SubjectTest.java");
            Files.writeString(subject, "public class Subject { Dependency dependency; }");
            Files.writeString(test, "class SubjectTest {}");
            Files.writeString(sourceRoot.resolve("Dependency.java"), "class Dependency {\n missing.library.Type value;\n}\n");
            var diagnostic = new TestSandboxCompiler().compileSandboxWithModuleJdk(environment(sourceRoot),
                    sourceRoot, classes, subject, test, "Subject", "SubjectTest");
            assertNotNull(diagnostic); assertEquals(diagnostic.getMessage(), "TARGET_SOURCE", diagnostic.getSourceOrigin());
            assertEquals("Dependency.java", diagnostic.getSourcePath()); assertEquals(2, diagnostic.getLine());
            assertEquals("missing.library.Type value;", diagnostic.getSnippet()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacUnlocatedFailureRemainsUnknown() throws Exception {
        Path root = Files.createTempDirectory("unitmind-module-unknown-");
        try {
            var diagnostic = new TestSandboxCompiler().moduleJavacFailure("error: annotation processor failed",
                    root, java.util.List.of(root.resolve("Subject.java"), root.resolve("SubjectTest.java")),
                    java.util.List.of(root.toFile()), true);
            assertEquals("UNKNOWN", diagnostic.getSourceOrigin()); assertEquals("", diagnostic.getSourcePath());
            assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacFilenameInsideSourceSnippetIsNotMixedFailure() throws Exception {
        Path root = Files.createTempDirectory("unitmind-module-filename-snippet-");
        try {
            Path subject = root.resolve("Subject.java"), test = root.resolve("SubjectTest.java");
            String output = subject + ":2: error: cannot find symbol\n String value = missing(\"SubjectTest.java\");\n                ^\n1 error";
            var diagnostic = new TestSandboxCompiler().moduleJavacFailure(output, root,
                    java.util.List.of(subject, test), java.util.List.of(root.toFile()), true);
            assertEquals("TARGET_COMPILE_FAILED", diagnostic.getCode());
            assertEquals("Subject.java", diagnostic.getSourcePath()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    public void testModuleJavacGlobalErrorPreventsRepairOfLocatedCandidateError() throws Exception {
        Path root = Files.createTempDirectory("unitmind-module-global-error-");
        try {
            Path subject = root.resolve("Subject.java"), test = root.resolve("SubjectTest.java");
            String output = test + ":1: error: cannot find symbol\nerror: annotation processor failed\n2 errors";
            var diagnostic = new TestSandboxCompiler().moduleJavacFailure(output, root,
                    java.util.List.of(subject, test), java.util.List.of(root.toFile()), true);
            assertEquals("UNKNOWN", diagnostic.getSourceOrigin()); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }

    private CompileDiagnostic compilerDiagnostic(String url, String message, int line, int column,
                                                  Path test, Path subject, java.util.List<Path> sources,
                                                  java.util.List<Path> sourceRoots) throws java.io.IOException {
        Files.writeString(test, "class SubjectTest {}");
        Files.writeString(subject, "class Subject {}");
        var joint = new java.util.ArrayList<Path>(java.util.List.of(subject, test));
        sources.stream().filter(path -> !joint.contains(path)).forEach(joint::add);
        String output = url == null ? message : url + ":" + line + ":" + column + ": error: " + message;
        return new TestSandboxCompiler().moduleJavacFailure(output, test.getParent().resolve("sandbox"), joint,
                sourceRoots.stream().map(Path::toFile).toList(), true);
    }

    public void testModuleJavacCompoundFailureRequiresIndependentProductionProof() throws Exception {
        Path root = Files.createTempDirectory("unitmind-compound-compile-");
        try {
            Path sourceRoot = Files.createDirectories(root.resolve("source/sample"));
            Path classes = Files.createDirectories(root.resolve("classes"));
            Path subject = sourceRoot.resolve("Subject.java"), test = sourceRoot.resolve("SubjectTest.java");
            Files.writeString(subject, "package sample; @lombok.extern.slf4j.Slf4j public class Subject { void value() { log.info(\"value\"); } }");
            Files.writeString(test, "package sample; class SubjectTest implements Subject {}");
            var environment = environment(sourceRoot.getParent()); environment.sourcePackage = "sample";
            environment.classpath.addAll(classpathFiles());
            environment.annotationProcessorPath.add(new java.io.File(com.intellij.util.PathUtil.getJarPathForClass(lombok.Data.class)));
            var compiler = new TestSandboxCompiler();
            var mixed = compiler.compileSandboxWithModuleJdk(environment, sourceRoot.getParent(), classes, subject, test,
                    "sample.Subject", "sample.SubjectTest");
            assertNotNull(mixed); assertEquals("MIXED_COMPILE_FAILURE", mixed.getCode());
            assertFalse(mixed.isRepairable());
            var diagnostics = new java.util.ArrayList<>(java.util.List.of(mixed));
            compiler.isolateCascadingSourceErrors(environment, root, subject, test, "sample.Subject",
                    java.util.List.of(subject.toFile(), test.toFile()), diagnostics);
            assertEquals(1, diagnostics.size()); assertEquals("TEST_SOURCE", mixed.getSourceOrigin());
            assertTrue(mixed.isRepairable()); assertFalse(Files.exists(classes.resolve("sample/SubjectTest.class")));
            assertTrue(mixed.getMessage().contains("生产源码已独立编译通过"));
        } finally { deleteTree(root); }
    }

    public void testProductionErrorAloneIsNeverSuppressed() throws Exception {
        Path root = Files.createTempDirectory("unitmind-production-error-");
        try {
            var diagnostic = new CompileDiagnostic("ERROR", "CANNOT_FIND_SYMBOL", "missing production dependency",
                    1, 1, "", false, "TARGET_SOURCE", "Subject.java");
            var errors = new java.util.ArrayList<>(java.util.List.of(diagnostic));
            new TestSandboxCompiler().isolateCascadingSourceErrors(new ProjectTestEnvironment(), root,
                    root.resolve("Subject.java"), root.resolve("SubjectTest.java"), "sample.Subject", java.util.List.of(), errors);
            assertEquals(1, errors.size()); assertSame(diagnostic, errors.get(0)); assertFalse(diagnostic.isRepairable());
        } finally { deleteTree(root); }
    }
    public void testModuleJdkEmitsTargetClassIntoSandbox() throws Exception {
        Path root = Files.createTempDirectory("unitmind-target-compiler-test-");
        try {
            Path sourceRoot = root.resolve("source");
            Path sourcePackage = sourceRoot.resolve("sample");
            Path classes = root.resolve("classes");
            Files.createDirectories(sourcePackage);
            Files.createDirectories(classes);
            Path source = sourcePackage.resolve("Subject.java");
            Files.writeString(source, """
                    package sample;
                    public class Subject {
                        public int value() { return 42; }
                    }
                    """, StandardCharsets.UTF_8);

            ProjectTestEnvironment environment = new ProjectTestEnvironment();
            environment.javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name", "").toLowerCase().contains("win")
                            ? "java.exe" : "java").toString();
            environment.languageFeature = 17;
            environment.sourcePath.add(sourceRoot.toFile());

            CompileDiagnostic diagnostic = new TestSandboxCompiler().compileTargetWithModuleJdk(
                    environment, sourceRoot, classes, source, "sample.Subject");

            assertNull(diagnostic == null ? "" : diagnostic.getMessage(), diagnostic);
            assertTrue(Files.isRegularFile(classes.resolve("sample/Subject.class")));
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    public void testModuleJdkEmitsCandidateTestClassToo() throws Exception {
        Path root = Files.createTempDirectory("unitmind-sandbox-compiler-test-");
        try {
            Path sourceRoot = root.resolve("source");
            Path sourcePackage = sourceRoot.resolve("sample");
            Path classes = root.resolve("classes");
            Files.createDirectories(sourcePackage);
            Files.createDirectories(classes);
            Path subject = sourcePackage.resolve("Subject.java");
            Path test = sourcePackage.resolve("SubjectTest.java");
            Files.writeString(subject, """
                    package sample;
                    public class Subject { public int value() { return 42; } }
                    """, StandardCharsets.UTF_8);
            Files.writeString(test, """
                    package sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class SubjectTest {
                        @Test void returnsValue() { assertEquals(42, new Subject().value()); }
                    }
                    """, StandardCharsets.UTF_8);

            ProjectTestEnvironment environment = environment(sourceRoot);
            environment.classpath.addAll(classpathFiles());
            CompileDiagnostic diagnostic = new TestSandboxCompiler().compileSandboxWithModuleJdk(
                    environment, sourceRoot, classes, subject, test, "sample.Subject", "sample.SubjectTest");

            assertNull(diagnostic == null ? "" : diagnostic.getMessage(), diagnostic);
            assertTrue(Files.isRegularFile(classes.resolve("sample/Subject.class")));
            assertTrue(Files.isRegularFile(classes.resolve("sample/SubjectTest.class")));
        } finally {
            deleteTree(root);
        }
    }

    public void testInspectorDetectsExpectedTopLevelClassAndPackage() {
        JavaTestSourceInspector.Inspection inspection = JavaTestSourceInspector.inspect("""
                package org.jsoup.select;
                class Helper {}
                class AndTest {}
                """);

        assertTrue(inspection.isParsed());
        assertEquals("org.jsoup.select", inspection.getPackageName());
        assertTrue(inspection.declares("AndTest"));
        assertFalse(inspection.declares("OtherTest"));
    }

    public void testModuleJdkMarksTargetSourceFailureAsNonRepairable() throws Exception {
        Path root = Files.createTempDirectory("unitmind-target-diagnostic-test-");
        try {
            Path sourceRoot = root.resolve("source");
            Path sourcePackage = sourceRoot.resolve("sample");
            Path classes = root.resolve("classes");
            Files.createDirectories(sourcePackage);
            Files.createDirectories(classes);
            Path subject = sourcePackage.resolve("Subject.java");
            Path test = sourcePackage.resolve("SubjectTest.java");
            Files.writeString(subject,
                    "package sample; public class Subject { MissingProjectType value; }",
                    StandardCharsets.UTF_8);
            Files.writeString(test,
                    "package sample; class SubjectTest { Subject value = new Subject(); }",
                    StandardCharsets.UTF_8);

            CompileDiagnostic diagnostic = new TestSandboxCompiler().compileSandboxWithModuleJdk(
                    environment(sourceRoot), sourceRoot, classes, subject, test,
                    "sample.Subject", "sample.SubjectTest");

            assertNotNull(diagnostic);
            assertEquals("TARGET_SOURCE", diagnostic.getSourceOrigin());
            assertFalse(diagnostic.isRepairable());
        } finally {
            deleteTree(root);
        }
    }

    public void testModuleJdkKeepsCandidateTestFailureRepairable() throws Exception {
        Path root = Files.createTempDirectory("unitmind-test-diagnostic-test-");
        try {
            Path sourceRoot = root.resolve("source");
            Path sourcePackage = sourceRoot.resolve("sample");
            Path classes = root.resolve("classes");
            Files.createDirectories(sourcePackage);
            Files.createDirectories(classes);
            Path subject = sourcePackage.resolve("Subject.java");
            Path test = sourcePackage.resolve("SubjectTest.java");
            Files.writeString(subject,
                    "package sample; public class Subject { public int value() { return 1; } }",
                    StandardCharsets.UTF_8);
            Files.writeString(test,
                    "package sample; class SubjectTest { int value = new Subject().missing(); }",
                    StandardCharsets.UTF_8);

            CompileDiagnostic diagnostic = new TestSandboxCompiler().compileSandboxWithModuleJdk(
                    environment(sourceRoot), sourceRoot, classes, subject, test,
                    "sample.Subject", "sample.SubjectTest");

            assertNotNull(diagnostic);
            assertEquals("TEST_SOURCE", diagnostic.getSourceOrigin());
            assertTrue(diagnostic.isRepairable());
        } finally {
            deleteTree(root);
        }
    }

    private ProjectTestEnvironment environment(Path sourceRoot) {
        ProjectTestEnvironment environment = new ProjectTestEnvironment();
        environment.javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe" : "java").toString();
        environment.languageFeature = 17;
        environment.sourcePath.add(sourceRoot.toFile());
        return environment;
    }

    private java.util.List<java.io.File> classpathFiles() {
        java.util.List<java.io.File> files = new java.util.ArrayList<>();
        for (String entry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
            if (!entry.isBlank()) files.add(new java.io.File(entry));
        }
        return files;
    }

    private void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        }
    }
}
