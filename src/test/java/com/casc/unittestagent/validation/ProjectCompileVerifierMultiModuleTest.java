package com.casc.unittestagent.validation;

import com.casc.unittestagent.coverage.ProjectTestEnvironment;
import com.casc.unittestagent.coverage.ProjectTestEnvironmentResolver;
import com.casc.unittestagent.coverage.CompiledTestArtifact;
import com.casc.unittestagent.coverage.TestSandboxCompiler;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.util.ProjectTestSourceLayout;
import com.intellij.compiler.CompilerConfiguration;
import com.intellij.compiler.CompilerConfigurationImpl;
import com.intellij.openapi.module.JavaModuleType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.builders.JavaModuleFixtureBuilder;
import com.intellij.testFramework.fixtures.JavaCodeInsightFixtureTestCase;
import com.intellij.util.PathUtil;
import org.jetbrains.jps.model.java.impl.compiler.ProcessorConfigProfileImpl;

import java.nio.file.Files;
import java.nio.file.Path;

/** Verifies clean-checkout compilation when project classes live in another source module. */
public class ProjectCompileVerifierMultiModuleTest extends JavaCodeInsightFixtureTestCase {
    @Override
    protected void tuneFixture(JavaModuleFixtureBuilder<?> moduleBuilder) throws Exception {
        super.tuneFixture(moduleBuilder);
        moduleBuilder.setLanguageLevel(LanguageLevel.JDK_17);
        moduleBuilder.addJdk(System.getProperty("java.home"));
    }

    public void testHigherModuleJdkEnforcesTheImportedRelease() throws Exception {
        addFrameworkStubs();
        CompilerConfiguration configuration = CompilerConfiguration.getInstance(getProject());
        configuration.setUseReleaseOption(true);
        configuration.setBytecodeTargetLevel(getModule(), "11");
        PsiFile source = myFixture.configureByText("Subject.java",
                "package sample; public class Subject { public String value() { return \"x\"; } }");
        var environment = new ProjectTestEnvironmentResolver().resolve(getProject(), source);
        assertEquals(java.util.List.of("--release", "11"), environment.getCompilerLevelOptions());
        String candidate = "package sample; class SubjectTest { String value() { return new Subject().value().stripIndent(); } }";
        try (var failed = new TestSandboxCompiler().compile(environment, generatedFile(), candidate, "sample.Subject")) {
            assertFalse(failed.isSuccessful());
            assertTrue(failed.getDiagnostics().stream().anyMatch(d -> d.getMessage().contains("stripIndent")));
        }
        try (var passed = new TestSandboxCompiler().compile(environment, generatedFile(),
                candidate.replace(".stripIndent()", ""), "sample.Subject")) {
            assertTrue(passed.getDiagnostics().toString(), passed.isSuccessful());
            try (var bytes = new java.io.DataInputStream(Files.newInputStream(passed.getClasses().resolve("sample/SubjectTest.class")))) {
                bytes.readInt();
                bytes.readUnsignedShort();
                assertEquals(55, bytes.readUnsignedShort());
            }
        }
        configuration.setAdditionalOptions(getModule(), java.util.List.of("--release=8"));
        assertEquals(java.util.List.of("--release=8"),
                new ProjectTestEnvironmentResolver().resolve(getProject(), source).getCompilerLevelOptions());
    }

    public void testTargetModuleCannotUseItsDownstreamConsumersTestFixture() throws Exception {
        addFrameworkStubs();
        Path downstreamPath = Files.createTempDirectory("unitmind-consumer-module-").toRealPath();
        try {
            Path tests = Files.createDirectories(downstreamPath.resolve("src/test/java"));
            Path fixture = Files.createDirectories(tests.resolve("consumer")).resolve("TestHelper.java");
            Files.writeString(fixture, "package consumer; public class TestHelper {}");
            var vfs = LocalFileSystem.getInstance();
            Module downstream = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "consumer",
                    java.util.Objects.requireNonNull(vfs.refreshAndFindFileByNioFile(downstreamPath)));
            PsiTestUtil.addSourceContentToRoots(downstream, java.util.Objects.requireNonNull(vfs.refreshAndFindFileByNioFile(tests)), true);
            ModuleRootModificationUtil.addDependency(downstream, getModule());
            PsiFile source = myFixture.configureByText("Subject.java", "package sample; public class Subject {}");
            var environment = new ProjectTestEnvironmentResolver().resolve(getProject(), source);
            assertFalse(environment.getSourcePath().contains(tests.toFile()));
            String code = "package sample; import consumer.TestHelper; class SubjectTest { TestHelper helper; }";
            try (var artifact = new TestSandboxCompiler().compile(environment, generatedFile(), code, "sample.Subject")) {
                assertFalse(artifact.isSuccessful());
                assertTrue(artifact.getDiagnostics().stream().anyMatch(d -> d.getMessage().contains("consumer")));
            }
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(downstreamPath.toFile());
        }
    }

    public void testGradleSplitModuleRequiresOwnershipOrDependency() throws Exception {
        Path directory = Files.createTempDirectory("unitmind-split-modules-").toRealPath();
        try {
            Module main = addModule(directory, "billing.main");
            Module tests = addModule(directory, "billing.test");
            assertSame(main, ProjectTestSourceLayout.testModule(main));
            Module shared = addModule(directory, "sharedFixtures");
            ModuleRootModificationUtil.addDependency(tests, shared);
            ModuleRootModificationUtil.addDependency(shared, main);
            assertSame(tests, ProjectTestSourceLayout.testModule(main));
            var properties = com.intellij.openapi.roots.TestModuleProperties.getInstance(tests);
            com.intellij.openapi.application.WriteAction.run(() -> properties.setProductionModuleName(shared.getName()));
            assertSame(main, ProjectTestSourceLayout.testModule(main));
            com.intellij.openapi.application.WriteAction.run(() -> properties.setProductionModuleName(main.getName()));
            assertSame(tests, ProjectTestSourceLayout.testModule(main));
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(directory.toFile());
        }
    }

    private Module addModule(Path directory, String name) throws Exception {
        Path root = Files.createDirectory(directory.resolve(name));
        VirtualFile file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root);
        assertNotNull(file);
        return PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), name, file);
    }

    public void testGradleSourceSetsCompileAtTheirOwnReleases() throws Exception {
        Path directory = Files.createTempDirectory("unitmind-split-release-").toRealPath();
        try {
            Module main = addModule(directory, "pricing.main");
            Module tests = addModule(directory, "pricing.test");
            var vfs = LocalFileSystem.getInstance();
            Path mainPath = Files.createDirectories(directory.resolve("pricing.main/java/sample"));
            String production = "package sample; public class Subject { public String value() { return \"x\"; } }";
            Path sourcePath = Files.writeString(mainPath.resolve("Subject.java"), production);
            Files.writeString(mainPath.resolve("Extra.java"), "package sample; public class Extra { public String text() { return \"x\"; } }");
            PsiTestUtil.addSourceRoot(main, vfs.refreshAndFindFileByNioFile(mainPath.getParent()), false);
            PsiTestUtil.addSourceRoot(tests, vfs.refreshAndFindFileByNioFile(Files.createDirectories(directory.resolve("pricing.test/java"))), true);
            ModuleRootModificationUtil.addDependency(tests, main);
            var sdk = com.intellij.openapi.roots.ModuleRootManager.getInstance(getModule()).getSdk();
            ModuleRootModificationUtil.updateModel(main, model -> {
                model.setSdk(sdk);
                model.getModuleExtension(com.intellij.openapi.roots.LanguageLevelModuleExtension.class).setLanguageLevel(LanguageLevel.JDK_11);
            });
            ModuleRootModificationUtil.updateModel(tests, model -> {
                model.setSdk(sdk);
                model.getModuleExtension(com.intellij.openapi.roots.LanguageLevelModuleExtension.class).setLanguageLevel(LanguageLevel.JDK_17);
            });
            CompilerConfiguration.getInstance(getProject()).setUseReleaseOption(true);
            var psi = com.intellij.psi.PsiManager.getInstance(getProject()).findFile(vfs.refreshAndFindFileByNioFile(sourcePath));
            var resolver = new ProjectTestEnvironmentResolver();
            var environment = resolver.resolve(getProject(), psi);
            String code = "package sample; class SubjectTest { String read() { return (new Subject().value() + new Extra().text()).stripIndent(); } }";
            try (var artifact = new TestSandboxCompiler().compile(environment, generatedFile(), code, "sample.Subject")) {
                assertTrue(artifact.getDiagnostics().toString(), artifact.isSuccessful());
                assertEquals(55, classVersion(artifact, "Subject"));
                assertEquals(55, classVersion(artifact, "Extra"));
                assertEquals(61, classVersion(artifact, "SubjectTest"));
            }
            try (var conflict = new TestSandboxCompiler().compile(environment, generatedFile(), code + " class Extra { String text() {return \"\";} }", "sample.Subject")) {
                assertTrue(conflict.getDiagnostics().toString(), conflict.getDiagnostics().stream()
                        .anyMatch(diagnostic -> diagnostic.getCode().equals("TEST_SHADOWS_PRODUCTION_OUTPUT")));
            }
            var documents = com.intellij.psi.PsiDocumentManager.getInstance(getProject());
            var editor = documents.getDocument(psi);
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(),
                    () -> editor.setText(production.replace("\"x\"", "\"x\".stripIndent()")));
            documents.commitDocument(editor);
            assertTrue(psi.getText().contains("stripIndent"));
            try (var failed = new TestSandboxCompiler().compile(resolver.resolve(getProject(), psi), generatedFile(), code, "sample.Subject")) {
                assertTrue(failed.getDiagnostics().toString(), failed.getDiagnostics().stream().anyMatch(diagnostic ->
                        diagnostic.getMessage().contains("stripIndent") && "TARGET_SOURCE".equals(diagnostic.getSourceOrigin())));
            }
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(directory.toFile());
        }
    }

    private int classVersion(CompiledTestArtifact artifact, String type) throws Exception {
        try (var bytes = new java.io.DataInputStream(Files.newInputStream(artifact.getClasses().resolve("sample/" + type + ".class")))) {
            bytes.readInt();
            bytes.readUnsignedShort();
            return bytes.readUnsignedShort();
        }
    }

    public void testCompilesAgainstUnbuiltTransitiveModuleSources() throws Exception {
        addFrameworkStubs();
        Path moduleRootPath = Files.createTempDirectory("unitmind-common-module-");
        Path sourceRootPath = moduleRootPath.resolve("src/main/java");
        Path dtoPath = sourceRootPath.resolve("com/casc/platform/common/model/dto/ResultDto.java");
        Files.createDirectories(dtoPath.getParent());
        Files.writeString(dtoPath, """
                package com.casc.platform.common.model.dto;
                import lombok.Data;
                @Data
                public class ResultDto {
                    private String value;
                }
                """);
        Path responsePath = sourceRootPath.resolve("com/casc/platform/common/model/ResponseModel.java");
        Files.createDirectories(responsePath.getParent());
        Files.writeString(responsePath, """
                package com.casc.platform.common.model;
                import lombok.Builder;
                import lombok.Data;
                @Data
                @Builder
                public class ResponseModel<T> {
                    private T data;
                    public static <T> ResponseModel<T> success(T data) {
                        return ResponseModel.<T>builder().data(data).build();
                    }
                }
                """);
        Path errorCodePath = sourceRootPath.resolve("com/casc/platform/common/constant/ErrorCode.java");
        Files.createDirectories(errorCodePath.getParent());
        Files.writeString(errorCodePath, """
                package com.casc.platform.common.constant;
                import com.casc.platform.common.model.ResponseModel;
                public enum ErrorCode {
                    SAMPLE;
                    public ResponseModel<String> response() { return ResponseModel.success("ok"); }
                }
                """);
        VirtualFile moduleRoot = LocalFileSystem.getInstance()
                .refreshAndFindFileByNioFile(moduleRootPath.toRealPath());
        VirtualFile sourceRoot = LocalFileSystem.getInstance()
                .refreshAndFindFileByNioFile(sourceRootPath.toRealPath());
        assertNotNull(moduleRoot);
        assertNotNull(sourceRoot);
        Module commonModule = PsiTestUtil.addModule(
                getProject(), JavaModuleType.getModuleType(), "platform-common", moduleRoot);
        PsiTestUtil.addSourceContentToRoots(commonModule, sourceRoot);
        ModuleRootModificationUtil.addDependency(getModule(), commonModule);
        configureLombok(commonModule);
        myFixture.addClass("package sample; public class SubjectTest {}");

        PsiFile source = myFixture.configureByText("Subject.java", """
                package sample;
                import com.casc.platform.common.constant.ErrorCode;
                import com.casc.platform.common.model.dto.ResultDto;
                public class Subject {
                    public String read(ResultDto dto) { return dto.getValue(); }
                    public Object response() { return ErrorCode.SAMPLE.response(); }
                }
                """);
        String code = """
                package sample;
                import com.casc.platform.common.model.dto.ResultDto;
                class SubjectTest {
                    void readsValue() { new Subject().read(new ResultDto()); }
                }
                """;

        ProjectTestEnvironment environment = new ProjectTestEnvironmentResolver().resolve(getProject(), source);
        assertFalse("processor path: " + environment.getAnnotationProcessorPath()
                        + "; diagnostics: " + environment.getDiagnostics(),
                environment.getAnnotationProcessorPath().isEmpty());

        ValidationResult result = new ProjectCompileVerifier().validate(
                getProject(), source, generatedFile(), code);

        assertEquals(result.getDiagnostics().toString(), ValidationStatus.PASSED, result.getStatus());
        try (CompiledTestArtifact artifact = new TestSandboxCompiler().compile(
                environment, generatedFile(), code, "sample.Subject")) {
            assertTrue(artifact.getDiagnostics().toString(), artifact.isSuccessful());
        }
    }

    private void addFrameworkStubs() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package org.mockito; public final class Mockito {}");
    }

    private void configureLombok(Module commonModule) {
        String lombokPath = PathUtil.getJarPathForClass(lombok.Data.class);
        assertNotNull(lombokPath);
        java.io.File lombokJar = new java.io.File(lombokPath);
        PsiTestUtil.addLibrary(getTestRootDisposable(), commonModule, "lombok-test-classpath",
                lombokJar.getParent(), lombokJar.getName());
        ProcessorConfigProfileImpl profile = new ProcessorConfigProfileImpl("lombok-test");
        profile.setEnabled(true);
        profile.setObtainProcessorsFromClasspath(false);
        profile.setProcessorPath(lombokPath);
        profile.addModuleName(commonModule.getName());
        ((CompilerConfigurationImpl) CompilerConfiguration.getInstance(getProject()))
                .addModuleProcessorProfile(profile);
    }

    private GeneratedTestFile generatedFile() {
        GeneratedTestFile file = new GeneratedTestFile();
        file.setClassName("SubjectTest");
        file.setFileName("SubjectTest.java");
        file.setPackageName("sample");
        return file;
    }
}
