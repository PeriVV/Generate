package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

public class ClasspathTypeProbeTest extends TestCase {
    // IDEA 2022.2's compile-time ASM predates the symbolic V21 constant.
    private static final int JAVA_21_CLASS_VERSION = 65;
    public void testClosingProbeReleasesTheActualJarAndCanBeRepeated() throws Exception {
        Path root = Files.createTempDirectory("probe 中文 ");
        try {
            Path jar = fixtureJar(root);
            try (var probe = ClasspathTypeProbe.from(List.of(jar.toFile()))) {
                assertTrue(probe.test("probe.Fixture"));
                probe.close(); probe.close();
                assertTrue(probe.test("Fixture"));
                Files.delete(jar);
            }
            assertFalse(Files.exists(jar));
        } finally { delete(root); }
    }

    public void testGeneratorClosesOwnedProbeBeforeReturningCode() throws Exception {
        Path root = Files.createTempDirectory("probe-generator-");
        try {
            Path jar = fixtureJar(root);
            var generator = new JUnitMockitoTestGenerator();
            var probe = ClasspathTypeProbe.from(List.of(jar.toFile()));
            generator.setTypeInstantiabilityProbe(probe);
            generator.setMockitoAvailable(false);
            assertTrue(probe.test("Fixture"));
            var method = new JavaSourceAnalyzer().analyze(
                    "package sample; import probe.Fixture; public class Subject { public static void accept(Fixture value) {} }", "accept");
            var scenario = new TestScenario(); scenario.setType("NORMAL"); scenario.setMethodNameEn("acceptsFixture");
            generator.generate(method, List.of(scenario), new MockStrategy());
            Files.delete(jar);
        } finally { delete(root); }
    }

    public void testReadsNewerBytecodeAndKeepsQualifiedCandidatesSeparate() throws Exception {
        Path root = Files.createTempDirectory("unitmind-newer-bytecode-");
        try {
            Path fixture = root.resolve("probe/Fixture.class");
            Files.createDirectories(fixture.getParent());
            Files.write(fixture, bytecode("probe/Fixture", JAVA_21_CLASS_VERSION, false));
            Path other = root.resolve("other/Fixture.class");
            Files.createDirectories(other.getParent());
            Files.write(other, bytecode("other/Fixture", JAVA_21_CLASS_VERSION, true));
            try (var probe = ClasspathTypeProbe.from(List.of(root.toFile()), 21, null)) {
                assertTrue(probe.test("probe.Fixture"));
                assertFalse(probe.test("other.Fixture"));
                assertFalse(probe.test("Fixture"));
                assertTrue(probe.test("java.util.ArrayList"));
            }
        } finally { delete(root); }
    }

    public void testMultiReleaseJarFollowsTheProjectJdk() throws Exception {
        Path root = Files.createTempDirectory("unitmind-multi-release-");
        try {
            Path jar = root.resolve("fixture.jar");
            var manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Multi-Release", "true");
            try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                out.putNextEntry(new JarEntry("probe/Fixture.class"));
                out.write(bytecode("probe/Fixture", Opcodes.V17, true));
                out.closeEntry();
                out.putNextEntry(new JarEntry("META-INF/versions/21/probe/Fixture.class"));
                out.write(bytecode("probe/Fixture", JAVA_21_CLASS_VERSION, false));
                out.closeEntry();
            }
            try (var older = ClasspathTypeProbe.from(List.of(jar.toFile()), 17, null);
                 var newer = ClasspathTypeProbe.from(List.of(jar.toFile()), 21, null)) {
                assertFalse(older.test("Fixture"));
                assertTrue(newer.test("Fixture"));
            }
        } finally { delete(root); }
    }

    private static byte[] bytecode(String name, int version, boolean abstractType) {
        var writer = new ClassWriter(0);
        writer.visit(version, Opcodes.ACC_PUBLIC | (abstractType ? Opcodes.ACC_ABSTRACT : 0), name, null, "java/lang/Object", null);
        var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    public void testCancelledProbeAndGeneratorNeverReturnAConservativeFallback() {
        try (var probe = ClasspathTypeProbe.from(List.of(), () -> true)) {
            try { probe.test("Anything"); fail("cancelled probes must stop"); }
            catch (com.intellij.openapi.progress.ProcessCanceledException expected) { }
        }
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        generator.setTypeInstantiabilityProbe(name -> { throw new com.intellij.openapi.progress.ProcessCanceledException(); });
        var method = new JavaSourceAnalyzer().analyze(
                "package sample; public class Subject { public static void accept(Unknown value) {} }", "accept");
        var scenario = new TestScenario(); scenario.setType("NORMAL"); scenario.setMethodNameEn("acceptsFixture");
        try { generator.generate(method, List.of(scenario), new MockStrategy()); fail("generation must preserve cancellation"); }
        catch (com.intellij.openapi.progress.ProcessCanceledException expected) { }
    }

    private Path fixtureJar(Path root) throws Exception {
        Path source = root.resolve("Fixture.java");
        Files.writeString(source, "package probe; public class Fixture { public Fixture() {} }");
        Path classes = Files.createDirectories(root.resolve("classes"));
        Path javac = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "javac.exe" : "javac");
        assertTrue("fixture requires a real JDK compiler", Files.isRegularFile(javac));
        Process compiler = com.casc.unittestagent.coverage.LongCommandLineLauncher.start(
                new ProcessBuilder(javac.toString(), "-encoding", "UTF-8", "-d", classes.toString(), source.toString())
                        .redirectErrorStream(true), root);
        try {
            assertTrue("fixture compilation timed out", compiler.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
            String output = new String(compiler.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(output, 0, compiler.exitValue());
        } finally { if (compiler.isAlive()) compiler.destroyForcibly(); }
        Path jar = root.resolve("fixture.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("probe/Fixture.class"));
            output.write(Files.readAllBytes(classes.resolve("probe/Fixture.class"))); output.closeEntry();
        }
        return jar;
    }

    private void delete(Path root) throws Exception {
        try (var files = Files.walk(root)) {
            for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
