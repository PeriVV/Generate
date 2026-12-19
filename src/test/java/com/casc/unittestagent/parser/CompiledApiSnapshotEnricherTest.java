package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.*;
import junit.framework.TestCase;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;

public class CompiledApiSnapshotEnricherTest extends TestCase {
    private Path root, source, classes;
    @Override protected void setUp() throws Exception {
        root = Files.createTempDirectory("compiled-api-"); classes = Files.createDirectories(root.resolve("classes"));
        source = root.resolve("Config.java");
        Files.writeString(source, """
                package sample;
                public class Config extends Base<String> {
                    private String label;
                    private ClassLoader loader;
                    static { if (System.nanoTime() != 0) throw new AssertionError("must never initialize"); }
                    public Config() {}
                    public ClassLoader getLoader() { return loader; }
                    public enum Level { LOW, HIGH; public static final String OTHER = "not a constant"; }
                    public boolean isEnabled() { return true; }
                    public void setEnabled(boolean value) {}
                    public Rsa getRsa() { return null; }
                    public Hidden getHidden() { return null; }
                    public Raw getRaw() { return null; }
                    public String overloaded() { return choose("x"); }
                    public static <T> String choose(T data) { return "data"; }
                    public static String choose(String message) { return "message"; }
                    public String getLabel() { return "prefix-" + label; }
                    public final String getRawLabel() { return label; }
                    public void setLabel(String value) { label = value; }
                    public java.util.List<String> getNames() { return null; }
                    public <T extends Number & Comparable<T>> java.util.List<? extends T[]> echo(T... values) { return null; }
                    private String hidden() { return ""; }
                    public static class Rsa { public String getPublicKey() { return "key"; } }
                    private static class Hidden { public String secret() { return "hidden"; } }
                    public static class Raw extends Base {}
                }
                """);
        Path base = root.resolve("Base.java");
        Files.writeString(base, "package sample; public class Base<T> { private T value; public final T getValue() { return value; } public void setValue(T value) { this.value = value; } }");
        Path javac = Path.of(System.getProperty("unitmind.test.compilerJavaHome", System.getProperty("java.home")), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "javac.exe" : "javac");
        Process process = new ProcessBuilder(javac.toString(), "-encoding", "UTF-8", "-d", classes.toString(), source.toString(), base.toString()).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(new String(process.getInputStream().readAllBytes()), 0, process.exitValue());
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }
    public void testReadsRealGeneratedStyleApisAndNestedReturnsWithoutClassInitialization() {
        var snapshot = snapshot();
        enrich(snapshot, false);
        TypeSymbol config = snapshot.getTypes().get(0);
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("isEnabled") && m.getReturnType().equals("boolean")));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("setEnabled") && m.getParameterTypes().equals(List.of("boolean"))));
        assertTrue(config.getMethods().stream().noneMatch(m -> m.getName().equals("hidden")));
        assertTrue(config.getMethods().stream().allMatch(m -> m.getEvidenceSource().equals("COMPILED_CLASS")));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("getValue") && m.isFinalMethod()
                && m.getOwnerQualifiedName().equals("sample.Base") && m.getReturnType().equals("java.lang.String")));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("getRawLabel") && m.isFinalMethod()));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("getLabel") && !m.isFinalMethod()));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("setValue") && m.getParameterTypes().equals(List.of("java.lang.String"))));
        assertTrue(config.getMethods().stream().filter(m -> m.getName().equals("isEnabled")).allMatch(m -> m.getPropertyReadField().isBlank()));
        assertTrue(config.getMethods().stream().filter(m -> m.getName().equals("getLabel")).allMatch(m -> m.getPropertyReadField().isBlank()));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("getRawLabel") && m.getPropertyReadField().equals("sample.Config#label")));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("setLabel") && m.getPropertyWriteField().equals("sample.Config#label")));
        assertTrue(snapshot.getTypes().stream().anyMatch(t -> t.getQualifiedName().equals("sample.Config.Rsa")
                && t.getMethods().stream().anyMatch(m -> m.getName().equals("getPublicKey"))));
        assertTrue(snapshot.getTypes().stream().anyMatch(t -> t.getQualifiedName().equals("sample.Config.Hidden")
                && t.getMethods().isEmpty() && t.getApiEvidence().stream().anyMatch(s -> s.contains("NOT_PUBLIC"))));
        assertTrue(snapshot.getTypes().stream().anyMatch(t -> t.getQualifiedName().equals("sample.Config.Raw")
                && t.getMethods().stream().anyMatch(m -> m.getName().equals("getValue") && m.getReturnType().equals("java.lang.Object"))));
        assertTrue(config.getMethods().stream().anyMatch(m -> m.getName().equals("getNames") && m.getReturnType().equals("java.util.List<java.lang.String>")));
        var generic = config.getMethods().stream().filter(m -> m.getName().equals("echo")).findFirst().orElseThrow();
        assertEquals(List.of("T extends java.lang.Number & java.lang.Comparable<T>"), generic.getTypeParameters());
        assertEquals("java.util.List<? extends T[]>", generic.getReturnType()); assertTrue(generic.isVarArgs());
    }
    public void testRejectsUnsavedAndStaleClassFiles() throws Exception {
        var unsaved = snapshot(); enrich(unsaved, true); assertTrue(unsaved.getTypes().get(0).getMethods().isEmpty());
        Files.setLastModifiedTime(source, FileTime.fromMillis(Files.getLastModifiedTime(classes.resolve("sample/Config.class")).toMillis() + 5000));
        var stale = snapshot(); enrich(stale, false); assertTrue(stale.getTypes().get(0).getMethods().isEmpty());
        assertTrue(stale.getTypes().get(0).getApiEvidence().get(0).contains("REJECTED"));
    }
    public void testEnumEvidenceDoesNotInitializeTypesOrRetainObsoleteNames() {
        var snapshot = snapshot();
        var level = new TypeSymbol();
        level.setQualifiedName("sample.Config.Level");
        snapshot.getTypes().add(level);
        enrich(snapshot, false);
        assertEquals("enum", level.getKind());
        assertEquals(List.of("LOW", "HIGH"), level.getEnumConstants());
        assertTrue(snapshot.getTypes().get(0).getMethods().stream().anyMatch(m -> m.getName().equals("getLoader")
                && m.getReturnType().equals("java.lang.ClassLoader")));
        enrich(snapshot, true);
        assertTrue(level.getEnumConstants().isEmpty());
    }
    public void testRejectsChangedFieldShapeEvenWhenTimestampIsPreserved() throws Exception {
        var timestamp = Files.getLastModifiedTime(source);
        Files.writeString(source, Files.readString(source).replace("public Config() {}", "private String newlyAdded; public Config() {}"));
        Files.setLastModifiedTime(source, timestamp);
        var snapshot = snapshot(); enrich(snapshot, false);
        assertTrue(snapshot.getTypes().get(0).getMethods().isEmpty());
        assertTrue(snapshot.getTypes().get(0).getApiEvidence().get(0).contains("REJECTED"));
    }
    public void testRejectsChangedMethodShapeEvenWhenFieldsAndTimestampArePreserved() throws Exception {
        var timestamp = Files.getLastModifiedTime(source);
        Files.writeString(source, Files.readString(source).replace("public boolean isEnabled() { return true; }", "public Integer renamedApi() { return 1; }"));
        Files.setLastModifiedTime(source, timestamp);
        var snapshot = snapshot(); enrich(snapshot, false);
        assertTrue(snapshot.getTypes().get(0).getMethods().isEmpty());
    }
    public void testReportsJavacSelectedStringOverloadRatherThanGenericDataOverload() {
        var snapshot = snapshot(); snapshot.getTargetMethod().setName("overloaded"); enrich(snapshot, false);
        assertTrue(snapshot.getResolvedCalls().toString(), snapshot.getResolvedCalls().stream().anyMatch(s -> s.equals(
                "COMPILED_CALL sample.Config#overloaded() -> sample.Config#choose(java.lang.String)")));
        assertFalse(snapshot.getResolvedCalls().stream().anyMatch(s -> s.contains("#choose(java.lang.Object)")));
    }
    public void testRepeatedEnrichmentDoesNotDuplicateEvidenceOrMembers() {
        var snapshot = snapshot(); enrich(snapshot, false); int count = snapshot.getTypes().get(0).getMethods().size();
        int types = snapshot.getTypes().size();
        enrich(snapshot, false); assertEquals(count, snapshot.getTypes().get(0).getMethods().size()); assertEquals(types, snapshot.getTypes().size());
        assertEquals(1, snapshot.getTypes().get(0).getApiEvidence().size());
        enrich(snapshot, true);
        assertTrue("unsaved source must revoke previously compiled members", snapshot.getTypes().get(0).getMethods().isEmpty());
        assertTrue(snapshot.getTypes().get(0).getApiEvidence().get(0).contains("REJECTED"));
    }
    public void testReusedPsiLibraryMemberLosesObsoleteBytecodePropertyProof() {
        var snapshot = snapshot(); var getter = new CallableSymbol(); getter.setName("getLabel");
        getter.setPropertyReadField("sample.Config#label"); snapshot.getTypes().get(0).getMethods().add(getter);
        enrich(snapshot, false);
        assertTrue("computed getter cannot retain a previous straight-field proof", getter.getPropertyReadField().isBlank());
    }
    private ProjectSymbolSnapshot snapshot() {
        var snapshot = new ProjectSymbolSnapshot(); snapshot.setTargetType("sample.Config");
        var target = new CallableSymbol(); target.setName("isEnabled"); target.setId("sample.Config#isEnabled()"); snapshot.setTargetMethod(target);
        var type = new TypeSymbol(); type.setQualifiedName("sample.Config"); snapshot.getTypes().add(type); return snapshot;
    }
    private void enrich(ProjectSymbolSnapshot snapshot, boolean unsaved) {
        CompiledApiSnapshotEnricher.enrich(snapshot, List.of(classes.toFile()), name -> new CompiledApiSnapshotEnricher.SourceState(
                name.equals("sample.Base") ? root.resolve("Base.java") : source, unsaved), () -> false);
    }
    @Override protected void tearDown() throws Exception { try (var files = Files.walk(root)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } }
}
