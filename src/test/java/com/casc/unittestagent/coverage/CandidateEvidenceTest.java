package com.casc.unittestagent.coverage;

import junit.framework.TestCase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

public class CandidateEvidenceTest extends TestCase {
    public void testConfigurationCreationAndEditingInvalidatePriorEvidence() throws Exception {
        Path root = Files.createTempDirectory("evidence 中文 ");
        try {
            var environment = environment(root);
            var first = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            assertTrue(CandidateEvidenceFactory.isCurrent(null, first));
            var configuration = root.resolve(".unitmind/test-runtime.json");
            Files.createDirectories(configuration.getParent()); Files.writeString(configuration, "{}");
            assertFalse(CandidateEvidenceFactory.isCurrent(null, first));
            var second = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            Files.writeString(configuration, "{\"runtime\":{\"systemProperties\":{\"profile\":\"changed\"}}}");
            assertFalse(CandidateEvidenceFactory.isCurrent(null, second));
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    public void testRuntimeOptionsHaveDifferentIdentitiesWithoutExposingSecrets() throws Exception {
        Path root = Files.createTempDirectory("evidence-runtime-");
        try {
            var environment = environment(root);
            var first = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            environment.runtimeConfiguration = new TestRuntimeConfiguration(List.of("-ea"), Map.of("secret", "private-value"),
                    Map.of(), Set.of(), true, root.toFile(), "", "local");
            var next = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            assertFalse(first.identity().equals(next.identity()));
            assertFalse(next.toString().contains("private-value"));
            assertEquals(first.identity().sourceHash(), next.identity().sourceHash());
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    public void testClasspathOrderIsPartOfTheCandidateIdentity() throws Exception {
        Path root = Files.createTempDirectory("evidence-order-");
        try {
            var environment = environment(root);
            var firstJar = Files.write(root.resolve("a.jar"), new byte[]{1}).toFile();
            var secondJar = Files.write(root.resolve("b.jar"), new byte[]{2}).toFile();
            environment.classpath.add(firstJar); environment.classpath.add(secondJar);
            var first = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            environment.classpath.clear(); environment.classpath.add(secondJar); environment.classpath.add(firstJar);
            assertFalse(first.identity().equals(CandidateEvidenceFactory.capture(environment, "class SubjectTest {}").identity()));
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    public void testNestedClasspathChangesInvalidatePriorEvidence() throws Exception {
        Path root = Files.createTempDirectory("evidence-dependency-");
        try {
            Path classes = Files.createDirectories(root.resolve("classes/pkg"));
            Files.write(classes.resolve("Old.class"), new byte[]{1});
            var environment = environment(root); environment.classpath.add(root.resolve("classes").toFile());
            var first = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            Files.write(classes.resolve("New.class"), new byte[]{2});
            assertFalse(CandidateEvidenceFactory.isCurrent(null, first));
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    public void testImplicitJavacSourceChangesInvalidatePassingProof() throws Exception {
        Path root = Files.createTempDirectory("evidence-implicit-source-");
        try {
            var src = Files.createDirectory(root.resolve("src"));
            var helper = Files.createDirectories(src.resolve("helpers")).resolve("Value.java");
            String first = "package helpers; public class Value { public static int get() { return 1; } }";
            Files.writeString(helper, first);
            var environment = environment(root);
            environment.sourcePackage = "sample";
            environment.sourceFileName = "Subject.java";
            environment.sourceText = "package sample; public class Subject { public int value() { return helpers.Value.get(); } }";
            environment.javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                    com.intellij.openapi.util.SystemInfo.isWindows ? "java.exe" : "java").toString();
            environment.sourcePath.add(src.toFile());
            environment.classpath.add(new java.io.File(com.intellij.util.PathUtil.getJarPathForClass(org.junit.platform.console.ConsoleLauncher.class)));
            String test = "package sample; class SubjectTest { @org.junit.jupiter.api.Test void value() {"
                    + " org.junit.jupiter.api.Assertions.assertEquals(1, new Subject().value()); } }";
            var file = new com.casc.unittestagent.model.GeneratedTestFile();
            file.setPackageName("sample");
            file.setClassName("SubjectTest");
            file.setFileName("SubjectTest.java");
            try (var artifact = new TestSandboxCompiler().compile(environment, file, test, "sample.Subject")) {
                assertTrue(artifact.getDiagnostics().toString(), artifact.isSuccessful());
                assertTrue(Files.isRegularFile(artifact.getClasses().resolve("helpers/Value.class")));
                var execution = new JacocoCoverageExecutor().executeTestsOnly(artifact, new CoverageConfig(), () -> false);
                assertTrue(execution.getSnapshot().getMessage(), execution.getSnapshot().getExecution().isFullySuccessful());
                var proof = artifact.getCandidateEvidence();
                assertTrue(CandidateEvidenceFactory.isCurrent(null, proof));
                var stamp = Files.getLastModifiedTime(helper);
                Files.writeString(helper, first.replace("return 1", "return 2"));
                Files.setLastModifiedTime(helper, stamp);
                assertFalse(CandidateEvidenceFactory.isCurrent(null, proof));
                assertFalse(proof.identity().equals(CandidateEvidenceFactory.capture(environment, test).identity()));
            }
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    public void testValidJarReplacementWithUnchangedSizeAndTimeInvalidatesEvidence() throws Exception {
        Path root = Files.createTempDirectory("evidence-jar-replacement-");
        try {
            Path dependency = root.resolve("dependency.jar");
            writeDependencyJar(dependency, Opcodes.ICONST_1);
            long size = Files.size(dependency);
            var modified = Files.getLastModifiedTime(dependency);
            var environment = environment(root);
            environment.classpath.add(dependency.toFile());
            var before = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            assertTrue(CandidateEvidenceFactory.isCurrent(null, before));

            writeDependencyJar(dependency, Opcodes.ICONST_2);
            Files.setLastModifiedTime(dependency, modified);
            assertEquals(size, Files.size(dependency));
            assertEquals(modified, Files.getLastModifiedTime(dependency));
            assertFalse("Changed dependency bytes must revoke the prior proof",
                    CandidateEvidenceFactory.isCurrent(null, before));
            assertFalse(before.identity().equals(CandidateEvidenceFactory.capture(environment, "class SubjectTest {}").identity()));
        } finally {
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    private static void writeDependencyJar(Path jar, int returnValueInstruction) throws Exception {
        var type = new ClassWriter(0);
        type.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "Dependency", null, "java/lang/Object", null);
        var method = type.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "value", "()I", null, null);
        method.visitCode();
        method.visitInsn(returnValueInstruction);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        type.visitEnd();
        byte[] contents = type.toByteArray();
        var checksum = new CRC32();
        checksum.update(contents);
        var entry = new JarEntry("Dependency.class");
        entry.setMethod(ZipEntry.STORED);
        entry.setTime(0);
        entry.setSize(contents.length);
        entry.setCrc(checksum.getValue());
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(entry);
            out.write(contents);
            out.closeEntry();
        }
    }

    public void testExternalMavenPropertiesChangesInvalidateExportedRuntimeEvidence() throws Exception {
        verifyExternalMavenRuntimeInput("runtime.properties");
    }

    public void testExternalMavenInputWithoutExtensionUsesContentEvenWhenMetadataIsUnchanged() throws Exception {
        verifyExternalMavenRuntimeInput("runtime-settings");
    }

    private void verifyExternalMavenRuntimeInput(String name) throws Exception {
        Path root = Files.createTempDirectory("evidence-maven-input-");
        try {
            Path module = Files.createDirectories(root.resolve("module"));
            Path shared = Files.createDirectories(root.resolve("shared 中文"));
            Path properties = shared.resolve(name);
            Files.writeString(properties, "mode=before\n");
            var modified = Files.getLastModifiedTime(properties);
            long size = Files.size(properties);
            Path exported = Files.createDirectories(root.resolve("export")).resolve("effective-pom.xml");
            Files.writeString(exported, "<project><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>"
                    + "<configuration><systemPropertiesFile>${basedir}/../shared 中文/" + name
                    + "</systemPropertiesFile></configuration></plugin></plugins></build></project>");
            var environment = environment(module);
            environment.runtimeConfiguration = MavenTestRuntimeConfiguration.parse(exported, module, "", Map.of())
                    .withOrigin("IDEA Maven settings").withJvmArguments(List.of("-ea"));
            assertEquals("before", environment.runtimeConfiguration.getSystemProperties().get("mode"));
            var first = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            assertTrue(CandidateEvidenceFactory.isCurrent(null, first));
            Files.writeString(properties, "mode=after!\n");
            Files.setLastModifiedTime(properties, modified);
            assertEquals(size, Files.size(properties));
            assertFalse("External runtime configuration changed after export; old evidence must expire",
                    CandidateEvidenceFactory.isCurrent(null, first));
            environment.runtimeConfiguration = MavenTestRuntimeConfiguration.parse(exported, module, "", Map.of());
            var next = CandidateEvidenceFactory.capture(environment, "class SubjectTest {}");
            assertFalse(first.identity().equals(next.identity()));
            assertFalse(next.toString().contains("after!"));
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }

    private ProjectTestEnvironment environment(Path root) {
        var environment = new ProjectTestEnvironment();
        environment.workingDirectory = root.toFile(); environment.sourceText = "class Subject {}";
        return environment;
    }
}
