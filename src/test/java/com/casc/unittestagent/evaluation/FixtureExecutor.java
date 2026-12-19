package com.casc.unittestagent.evaluation;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;

/** Real javac + isolated JUnit execution, with only the pinned testing libraries on the child classpath. */
public final class FixtureExecutor {
    public record Execution(boolean compiled, int found, int passed, int failed, int skipped, String evidence, long millis, Map<String, String> outcomes) {
        public boolean green() { return compiled && found > 0 && passed == found && failed == 0 && skipped == 0; }
    }
    private FixtureExecutor() { }
    public static Execution run(String code, Path directory) throws Exception {
        long start = System.nanoTime(); Files.createDirectories(directory);
        var source = directory.resolve("FixtureTest.java"); Files.writeString(source, code, StandardCharsets.UTF_8);
        var classes = Files.createDirectories(directory.resolve("classes"));
        String classpath = String.join(java.io.File.pathSeparator, libraryFiles());
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        String compilerHome = System.getProperty("unitmind.test.compilerJavaHome", System.getProperty("java.home"));
        var javac = Path.of(compilerHome, "bin", windows ? "javac.exe" : "javac");
        if (!Files.isRegularFile(javac)) throw new IllegalStateException("评测需要 JDK javac，可设置 unitmindTestCompilerHome：" + javac);
        var compileLogPath = directory.resolve("compile.txt");
        var compilation = new ProcessBuilder(javac.toString(), "--release", "17", "-proc:none", "-encoding", "UTF-8", "-classpath", classpath,
                "-d", classes.toString(), source.toString()).redirectErrorStream(true).redirectOutput(compileLogPath.toFile()).start();
        await(compilation, compileLogPath);
        boolean compiled = compilation.exitValue() == 0;
        String compileLog = Files.readString(compileLogPath);
        if (!compiled) return new Execution(false, 0, 0, 0, 0, compileLog, elapsed(start), Map.of());
        var reports = Files.createDirectories(directory.resolve("junit")); var log = directory.resolve("process.log");
        String executable = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        var process = new ProcessBuilder(executable, "-cp", classes + java.io.File.pathSeparator + classpath,
                "org.junit.platform.console.ConsoleLauncher", "execute", "--select-class", "FixtureTest", "--details=none", "--disable-ansi-colors", "--reports-dir", reports.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        await(process, log);
        int found = 0, passed = 0, failed = 0, skipped = 0; var evidence = new StringBuilder(Files.readString(log));
        var outcomes = new LinkedHashMap<String, String>();
        var factory = DocumentBuilderFactory.newInstance(); factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (var stream = Files.list(reports)) {
            for (var xml : stream.filter(p -> p.getFileName().toString().endsWith(".xml")).toList()) {
                evidence.append(Files.readString(xml)); var doc = factory.newDocumentBuilder().parse(xml.toFile());
                var cases = doc.getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    var test = (org.w3c.dom.Element)cases.item(i); found++;
                    String outcome;
                    if (test.getElementsByTagName("skipped").getLength() > 0) { skipped++; outcome = "SKIP"; }
                    else if (test.getElementsByTagName("failure").getLength() > 0 || test.getElementsByTagName("error").getLength() > 0) { failed++; outcome = "FAIL"; }
                    else { passed++; outcome = "PASS"; }
                    outcomes.put(test.getAttribute("classname") + "#" + test.getAttribute("name"), outcome);
                }
            }
        }
        if (found == 0 || process.exitValue() != 0 && failed == 0) throw new IllegalStateException("JUnit 未提供完整执行证据：" + log);
        return new Execution(true, found, passed, failed, skipped, evidence.toString(), elapsed(start), Map.copyOf(outcomes));
    }

    public static List<String> libraryFiles() throws Exception {
        String configured = System.getProperty("unitmind.test.fixtureClasspath", "");
        if (configured.isBlank()) throw new IllegalStateException("请使用 Gradle test/repairEval 提供固定版本的评测依赖。");
        var paths = Arrays.asList(configured.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)));
        if (paths.size() != 6 || paths.stream().anyMatch(path -> !Files.isRegularFile(Path.of(path))))
            throw new IllegalStateException("评测依赖不完整：" + paths);
        return List.copyOf(paths);
    }

    private static void await(Process process, Path log) throws Exception {
        try {
            if (process.waitFor(25, TimeUnit.SECONDS)) return;
            throw new IllegalStateException("评测进程超时：" + log);
        } finally {
            if (process.isAlive()) { process.descendants().forEach(ProcessHandle::destroyForcibly); process.destroyForcibly(); }
        }
    }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
