package com.casc.unittestagent.coverage;

import com.casc.unittestagent.util.WorkflowBudget;
import com.intellij.openapi.progress.ProcessCanceledException;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Real worker/child processes prove cancellation does not leave writers behind in deleted sandboxes. */
public class ProcessCancellationTest extends TestCase {
    public void testInterruptedCompilerCleansUpItsProcessTreeAndPreservesCancellation() throws Exception {
        exercise(true, false, false);
    }

    public void testInterruptedVersionProbeCleansUpAndPropagatesCancellation() throws Exception {
        exercise(true, false, true);
    }

    public void testCancelledJUnitWorkerCleansUpItsProcessTree() throws Exception {
        exercise(false, false, false);
    }

    public void testTimedOutJUnitWorkerCleansUpItsProcessTree() throws Exception {
        exercise(false, true, false);
    }

    public void testCompilerCancellationFlagStopsWorkerWithoutInterruptingItsThread() throws Exception {
        exercise(true, false, false, true);
    }

    public void testRunningJUnitWorkerHonorsShorterWorkflowDeadline() throws Exception {
        try (var artifact = compileWorker("""
                java.nio.file.Files.writeString(java.nio.file.Path.of("worker.pid"),
                        Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(30000);
                """);
             var scope = WorkflowBudget.open(new WorkflowBudget(1, 60))) {
            var config = new CoverageConfig();
            config.setExecutionTimeoutSeconds(10);
            Path marker = artifact.getRoot().resolve("worker.pid");
            var stage = new AtomicReference<WorkflowBudget.Stage>();
            try {
                new JacocoCoverageExecutor().executeTestsOnly(artifact, config, () -> {
                    // Start the short deadline only after the test JVM has actually started.
                    if (stage.get() == null && Files.exists(marker))
                        stage.set(scope.budget().limitStage(1, "测试阶段超时"));
                    return false;
                });
                fail("The workflow deadline must reach the caller before the local JUnit timeout");
            } catch (WorkflowBudget.Exceeded expected) {
                assertEquals("测试阶段超时", expected.reason());
                long pid = Long.parseLong(Files.readString(marker));
                assertFalse("JUnit worker survived the deadline", ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent());
            } finally {
                if (stage.get() != null) stage.get().close();
            }
        }
    }

    public void testNonInteractiveJUnitWorkerReceivesEndOfInput() throws Exception {
        try (var artifact = compileWorker("org.junit.jupiter.api.Assertions.assertEquals(-1, System.in.read());")) {
            var config = new CoverageConfig();
            config.setExecutionTimeoutSeconds(5);
            var run = new JacocoCoverageExecutor().executeTestsOnly(artifact, config, () -> false);
            assertTrue(LocalCoverageClosureSupport.details(run), run.getSnapshot().getExecution().isFullySuccessful());
        }
    }

    private CompiledTestArtifact compileWorker(String body) throws Exception {
        Path root = Files.createTempDirectory("unitmind-junit-worker-");
        try {
            Path classes = Files.createDirectories(root.resolve("classes"));
            Path source = root.resolve("WorkerTest.java");
            Files.writeString(source, "class WorkerTest { @org.junit.jupiter.api.Test void work() throws Exception { "
                    + body + " } }");
            LocalCoverageClosureSupport.compile(source, classes, List.of());
            String java = Path.of(System.getProperty("java.home"), "bin",
                    LocalCoverageClosureSupport.isWindows() ? "java.exe" : "java").toString();
            return new CompiledTestArtifact(root, classes, "WorkerTest", "Subject", java, List.of(), List.of());
        } catch (Exception | Error ex) {
            CompiledTestArtifact.deleteRecursively(root);
            throw ex;
        }
    }

    private void exercise(boolean compiler, boolean timeout, boolean versionProbe) throws Exception {
        exercise(compiler, timeout, versionProbe, false);
    }

    private void exercise(boolean compiler, boolean timeout, boolean versionProbe, boolean tokenOnly) throws Exception {
        Path root = Files.createTempDirectory("unitmind-process-cleanup-");
        ProcessHandle parent = null;
        ProcessHandle child = null;
        Thread task = null;
        try {
            Path bin = Files.createDirectories(root.resolve("jdk/bin"));
            boolean windows = LocalCoverageClosureSupport.isWindows();
            Path java = bin.resolve(windows ? "java.exe" : "java");
            Path javac = bin.resolve(windows ? "javac.exe" : "javac");
            if (windows) {
                createWindowsWorker(root, java, javac);
            } else {
                String script = "#!/bin/sh\n"
                    + "printf '%s\\n' $$ > " + quote(root.resolve("parent.pid")) + "\n"
                    + "sleep 30 &\n"
                    + "printf '%s\\n' $! > " + quote(root.resolve("child.pid")) + "\nwait\n";
                Files.writeString(java, script);
                Files.writeString(javac, script);
                assertTrue(java.toFile().setExecutable(true));
                assertTrue(javac.toFile().setExecutable(true));
            }
            Path sources = Files.createDirectories(root.resolve("source"));
            Path classes = Files.createDirectories(root.resolve("classes"));
            Path source = sources.resolve("Subject.java");
            Files.writeString(source, "class Subject {}");
            var cancelled = new AtomicBoolean();
            var cancellationPreserved = new AtomicBoolean();
            var failure = new AtomicReference<Throwable>();
            var execution = new AtomicReference<CoverageRunResult>();
            var environment = new ProjectTestEnvironment();
            environment.javaExecutable = java.toString();
            var artifact = new CompiledTestArtifact(root, classes, "SubjectTest", "Subject",
                    java.toString(), List.of(), List.of());
            task = new Thread(() -> {
                try {
                    if (compiler) {
                        if (versionProbe) TestSandboxCompiler.detectJavacMajorVersion(javac.toString());
                        else new TestSandboxCompiler(cancelled::get).compileTargetWithModuleJdk(environment, sources, classes, source, "Subject");
                        failure.set(new AssertionError("compiler interruption must propagate cancellation"));
                    } else {
                        var config = new CoverageConfig();
                        config.setExecutionTimeoutSeconds(timeout ? 1 : 30);
                        execution.set(new JacocoCoverageExecutor().executeTestsOnly(artifact, config, cancelled::get));
                    }
                } catch (ProcessCanceledException expected) {
                    cancellationPreserved.set(tokenOnly ? cancelled.get() : Thread.currentThread().isInterrupted());
                } catch (Throwable error) {
                    failure.set(error);
                }
            }, "unitmind-cancellation-regression");
            task.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((!Files.exists(root.resolve("child.pid")) || Files.size(root.resolve("child.pid")) == 0)
                    && System.nanoTime() < deadline) Thread.sleep(20);
            parent = ProcessHandle.of(Long.parseLong(Files.readString(root.resolve("parent.pid")).trim())).orElseThrow();
            child = ProcessHandle.of(Long.parseLong(Files.readString(root.resolve("child.pid")).trim())).orElseThrow();
            if (compiler && !tokenOnly) task.interrupt();
            else if (compiler) cancelled.set(true);
            else if (!timeout) cancelled.set(true);
            else {
                // Simulate a JVM killed in the middle of writing the JUnit report.
                try (var paths = Files.list(root)) {
                    Path reports = paths.filter(path -> path.getFileName().toString().startsWith("junit-only-reports-"))
                            .findFirst().orElseThrow();
                    Files.writeString(reports.resolve("TEST-worker.xml"), "<testsuite tests=\"1\">");
                }
            }
            task.join(10000);
            assertFalse("cancelled worker must finish promptly", task.isAlive());
            if (failure.get() != null) throw new AssertionError("worker failed", failure.get());
            if (compiler) assertTrue("interrupted compilation must retain cancellation semantics", cancellationPreserved.get());
            else if (timeout) {
                var summary = execution.get().getSnapshot().getExecution();
                assertTrue(summary.isTimedOut());
                assertTrue(summary.getEvidenceFailures().isEmpty());
                assertEquals("java.util.concurrent.TimeoutException", summary.getDiagnostics().get(0).getExceptionType());
            } else assertTrue(execution.get().isCancelled());
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((parent.isAlive() || child.isAlive()) && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse("worker process survived cancellation", parent.isAlive());
            assertFalse("child process survived cancellation", child.isAlive());
        } finally {
            if (parent != null && parent.isAlive()) parent.destroyForcibly();
            if (child != null && child.isAlive()) child.destroyForcibly();
            if (task != null && task.isAlive()) { task.interrupt(); task.join(3000); }
            CompiledTestArtifact.deleteRecursively(root);
        }
    }

    /** A real native entry point lets the Windows compiler/JVM launch paths be cancelled too. */
    private void createWindowsWorker(Path root, Path java, Path javac) throws Exception {
        Path source = root.resolve("FakeJdk.cs");
        Files.writeString(source, """
                using System;
                using System.IO;
                using System.Diagnostics;
                using System.Threading;
                class FakeJdk {
                    static void Main(string[] args) {
                        if (args.Length > 0 && args[0] == "child") { Thread.Sleep(30000); return; }
                        string executable = typeof(FakeJdk).Assembly.Location;
                        string root = Path.GetFullPath(Path.Combine(Path.GetDirectoryName(executable), "..", ".."));
                        var child = Process.Start(new ProcessStartInfo(executable, "child") { UseShellExecute = false });
                        File.WriteAllText(Path.Combine(root, "parent.pid"), Process.GetCurrentProcess().Id.ToString());
                        File.WriteAllText(Path.Combine(root, "child.pid"), child.Id.ToString());
                        child.WaitForExit();
                    }
                }
                """);
        Path compiler = Path.of(System.getenv("SystemRoot"), "Microsoft.NET", "Framework64", "v4.0.30319", "csc.exe");
        assertTrue("Windows .NET Framework compiler is required for native cancellation acceptance", Files.isRegularFile(compiler));
        Process process = new ProcessBuilder(compiler.toString(), "/nologo", "/target:exe", "/out:" + java, source.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue("Native fixture compilation timed out", process.waitFor(30, TimeUnit.SECONDS));
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(output, 0, process.exitValue());
            Files.copy(java, javac);
        } finally { ProcessCleanup.terminate(process); }
    }

    private static String quote(Path path) {
        return "'" + path.toString().replace("'", "'\"'\"'") + "'";
    }
}
