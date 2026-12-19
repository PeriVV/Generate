package com.casc.unittestagent.generator;

import com.casc.unittestagent.util.ClasspathBytecode;
import com.casc.unittestagent.util.OperationContext;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import javax.lang.model.SourceVersion;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Determines whether a type exposes a public no-arg constructor without loading project classes. */
public final class ClasspathTypeProbe implements Predicate<String>, AutoCloseable {
    private enum ConstructorEvidence { AVAILABLE, UNAVAILABLE, UNKNOWN }

    private final List<File> classpath;
    private final int javaFeature;
    private final OperationContext operation;
    private final Map<String, ConstructorEvidence> evidence = new HashMap<>();
    private Map<String, Map<String, File>> simpleNames;

    public static ClasspathTypeProbe from(List<File> classpath) {
        return from(classpath, null);
    }

    public static ClasspathTypeProbe from(List<File> classpath, BooleanSupplier cancelled) {
        return from(classpath, Runtime.version().feature(), cancelled);
    }

    public static ClasspathTypeProbe from(List<File> classpath, int javaFeature, BooleanSupplier cancelled) {
        return new ClasspathTypeProbe(classpath, javaFeature, cancelled);
    }

    private ClasspathTypeProbe(List<File> classpath, int javaFeature, BooleanSupplier cancelled) {
        this.classpath = classpath == null ? List.of() : new ArrayList<>(classpath);
        this.javaFeature = javaFeature;
        this.operation = OperationContext.capture(cancelled);
    }

    @Override
    public synchronized boolean test(String type) {
        operation.checkCancelled();
        if (type == null) return false;
        String name = erasedName(type);
        if (!SourceVersion.isName(name)) return false;
        if (name.indexOf('.') >= 0 || name.indexOf('$') >= 0) {
            return lookup(name, classpath) == ConstructorEvidence.AVAILABLE;
        }

        var candidates = index().getOrDefault(name, Map.of());
        if (candidates.isEmpty()) return lookup("java.lang." + name, classpath) == ConstructorEvidence.AVAILABLE;
        for (var entry : candidates.entrySet()) {
            if (lookup(entry.getKey(), List.of(entry.getValue())) != ConstructorEvidence.AVAILABLE) return false;
        }
        return true;
    }

    private ConstructorEvidence lookup(String name, List<File> locations) {
        operation.checkCancelled();
        return evidence.computeIfAbsent(name, ignored -> inspect(name, locations));
    }

    private ConstructorEvidence inspect(String owner, List<File> locations) {
        try {
            var binary = ClasspathBytecode.find(locations, owner, javaFeature, operation);
            ClassReader reader = binary == null ? ClasspathBytecode.platformClass(owner) : new ClassReader(binary.bytes());
            if (reader == null) return ConstructorEvidence.UNKNOWN;
            String actual = reader.getClassName().replace('/', '.');
            if (!owner.equals(actual) && !owner.equals(actual.replace('$', '.'))) return ConstructorEvidence.UNKNOWN;
            if ((reader.getAccess() & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ENUM)) != 0
                    || !ClasspathBytecode.isPublic(reader, classpath, javaFeature, operation)) {
                return ConstructorEvidence.UNAVAILABLE;
            }
            boolean[] publicConstructor = {false};
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                           String signature, String[] exceptions) {
                    if (name.equals("<init>") && descriptor.equals("()V") && (access & Opcodes.ACC_PUBLIC) != 0) {
                        publicConstructor[0] = true;
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return publicConstructor[0] ? ConstructorEvidence.AVAILABLE : ConstructorEvidence.UNAVAILABLE;
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException unreadable) {
            return ConstructorEvidence.UNKNOWN;
        }
    }

    private Map<String, Map<String, File>> index() {
        if (simpleNames != null) return simpleNames;
        var indexed = new HashMap<String, Map<String, File>>();
        for (File entry : classpath) {
            operation.checkCancelled();
            if (entry == null || !entry.exists()) continue;
            try {
                if (entry.isDirectory()) {
                    var root = entry.toPath();
                    try (var files = Files.walk(root)) {
                        for (var paths = files.iterator(); paths.hasNext(); ) {
                            operation.checkCancelled();
                            var path = paths.next();
                            if (path.getFileName().toString().endsWith(".class") && Files.isRegularFile(path)) {
                                addCandidate(indexed, root.relativize(path).toString().replace(File.separatorChar, '/'), entry);
                            }
                        }
                    }
                } else if (entry.getName().endsWith(".jar")) {
                    try (var jar = ClasspathBytecode.openJar(entry, javaFeature); var classes = jar.versionedStream()) {
                        for (var entries = classes.iterator(); entries.hasNext(); ) {
                            operation.checkCancelled();
                            addCandidate(indexed, entries.next().getName(), entry);
                        }
                    }
                }
            } catch (IOException | UncheckedIOException unreadable) {
                // Missing metadata for one artifact leaves its unresolved types conservative.
            }
        }
        simpleNames = indexed;
        return indexed;
    }

    private static void addCandidate(Map<String, Map<String, File>> index, String resource, File location) {
        if (!resource.endsWith(".class") || resource.startsWith("META-INF/")) return;
        String name = resource.substring(0, resource.length() - ".class".length()).replace('/', '.');
        String simple = name.substring(name.lastIndexOf('.') + 1);
        if (simple.isEmpty() || simple.contains("$") || simple.endsWith("-info")) return;
        index.computeIfAbsent(simple, ignored -> new LinkedHashMap<>()).putIfAbsent(name, location);
    }

    private static String erasedName(String type) {
        var name = new StringBuilder();
        int nesting = 0;
        for (int i = 0; i < type.length(); i++) {
            char character = type.charAt(i);
            if (character == '<') nesting++;
            else if (character == '>') nesting--;
            else if (nesting == 0) name.append(character);
        }
        return nesting == 0 ? name.toString().strip() : "";
    }

    /** All file handles are scoped to a read. Discard cached evidence when this generation ends. */
    @Override
    public synchronized void close() {
        evidence.clear();
        simpleNames = null;
    }
}
