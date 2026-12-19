package com.casc.unittestagent.coverage;

import junit.framework.TestCase;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;

public class ModulePathPlannerTest extends TestCase {
    public void testOnlyRequiredModulesMoveAndUnrelatedSplitPackagesStayOnClasspath() throws Exception {
        Path root = Files.createTempDirectory("unitmind-module-policy-");
        try {
            var required = jar(root, "dependency", "dependency.alpha", "alpha/Marker.class");
            var console = jar(root, "console", "junit.platform.console.standalone", "org/hamcrest/Marker.class");
            var hamcrest = jar(root, "hamcrest", "hamcrest.core", "org/hamcrest/Marker.class");
            assertEquals(Set.of(required), ModulePathPlanner.requiredModules(
                    "module app { requires java.logging; requires dependency.alpha; }", List.of(required, console, hamcrest)));
            assertTrue(ModulePathPlanner.requiredModules("module app { requires java.sql; }", List.of(console, hamcrest)).isEmpty());
        } finally { CompiledTestArtifact.deleteRecursively(root); }
    }
    public void testMissingRequiredModuleDoesNotSilentlyTreatAllJarsAsModules() {
        try { ModulePathPlanner.requiredModules("module app { requires missing.dependency; }", List.of()); fail(); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("missing.dependency")); }
    }
    private java.io.File jar(Path root, String name, String module, String entry) throws Exception {
        var manifest = new Manifest(); manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Automatic-Module-Name", module);
        var path = root.resolve(name + ".jar");
        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            out.putNextEntry(new JarEntry(entry)); out.write(new byte[]{0}); out.closeEntry();
        }
        return path.toFile();
    }
}
