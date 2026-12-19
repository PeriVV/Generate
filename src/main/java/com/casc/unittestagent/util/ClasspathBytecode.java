package com.casc.unittestagent.util;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

import javax.lang.model.SourceVersion;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/** Bounded reads of classpath metadata. JARs and streams are closed before returning. */
public final class ClasspathBytecode {
    private static final int MAX_CLASS_BYTES = 4_000_000;

    public record Binary(byte[] bytes, long modified, String location) { }

    public static JarFile openJar(File file, int javaFeature) throws IOException {
        var version = Runtime.Version.parse(Integer.toString(Math.max(8, javaFeature)));
        return new JarFile(file, false, ZipFile.OPEN_READ, version);
    }

    public static Binary find(List<File> classpath, String owner, int javaFeature, OperationContext operation) throws IOException {
        if (!SourceVersion.isName(owner)) return null;
        List<String> names = resourceNames(owner);
        for (File entry : classpath) {
            operation.checkCancelled();
            if (entry == null || !entry.exists()) continue;
            Binary binary = entry.isDirectory() ? readDirectory(entry.toPath(), names)
                    : entry.getName().endsWith(".jar") ? readJar(entry, names, javaFeature) : null;
            if (binary != null) return binary;
        }
        return null;
    }

    public static ClassReader platformClass(String owner) throws IOException {
        if (!SourceVersion.isName(owner)) return null;
        for (String resource : resourceNames(owner)) {
            try (InputStream stream = ClassLoader.getPlatformClassLoader().getResourceAsStream(resource)) {
                if (stream == null) continue;
                byte[] bytes = readClass(stream);
                if (bytes != null) return new ClassReader(bytes);
            }
        }
        return null;
    }

    public static boolean isPublic(ClassReader reader, List<File> classpath, int javaFeature,
                                   OperationContext operation) throws IOException {
        if ((reader.getAccess() & Opcodes.ACC_PUBLIC) == 0) return false;
        String name = reader.getClassName();
        boolean[] publicMembers = {true};
        String[] enclosing = {null};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visitInnerClass(String inner, String outer, String simple, int access) {
                if (name.equals(inner)) enclosing[0] = outer;
                if ((name.equals(inner) || name.startsWith(inner + "$")) && (access & Opcodes.ACC_PUBLIC) == 0) {
                    publicMembers[0] = false;
                }
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!publicMembers[0]) return false;
        if (enclosing[0] == null) return true;
        if (!name.startsWith(enclosing[0] + "$")) return false;
        String outerName = enclosing[0].replace('/', '.');
        Binary outer = find(classpath, outerName, javaFeature, operation);
        ClassReader outerClass = outer == null ? platformClass(outerName) : new ClassReader(outer.bytes());
        return outerClass != null && outerClass.getClassName().equals(enclosing[0])
                && isPublic(outerClass, classpath, javaFeature, operation);
    }

    private static List<String> resourceNames(String owner) {
        var names = new ArrayList<String>();
        String binaryName = owner;
        names.add(binaryName.replace('.', '/') + ".class");
        for (int dot = binaryName.lastIndexOf('.'); dot > 0; dot = binaryName.lastIndexOf('.', dot - 1)) {
            binaryName = binaryName.substring(0, dot) + "$" + binaryName.substring(dot + 1);
            names.add(binaryName.replace('.', '/') + ".class");
        }
        return names;
    }

    private static Binary readDirectory(Path directory, List<String> names) throws IOException {
        for (String name : names) {
            Path path = directory.resolve(name);
            if (!Files.isRegularFile(path) || Files.size(path) > MAX_CLASS_BYTES) continue;
            try (var stream = Files.newInputStream(path)) {
                byte[] bytes = readClass(stream);
                if (bytes != null) return new Binary(bytes, Files.getLastModifiedTime(path).toMillis(), path.toString());
            }
        }
        return null;
    }

    private static Binary readJar(File file, List<String> names, int javaFeature) throws IOException {
        try (JarFile jar = openJar(file, javaFeature)) {
            for (String name : names) {
                var entry = jar.getJarEntry(name);
                if (entry == null || entry.getSize() > MAX_CLASS_BYTES) continue;
                try (var stream = jar.getInputStream(entry)) {
                    byte[] bytes = readClass(stream);
                    if (bytes != null) return new Binary(bytes, file.lastModified(), file + "!/" + entry.getRealName());
                }
            }
        }
        return null;
    }

    private static byte[] readClass(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(MAX_CLASS_BYTES + 1);
        return bytes.length <= MAX_CLASS_BYTES ? bytes : null;
    }

    private ClasspathBytecode() { }
}
