package com.casc.unittestagent.coverage;

import com.casc.unittestagent.util.JavaSourceParsing;
import java.io.File;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.util.*;

/** Only dependencies required by the production module belong on the module path. */
final class ModulePathPlanner {
    static Set<File> requiredModules(String descriptorSource, Collection<File> classpath) {
        var unit = JavaSourceParsing.parse(descriptorSource);
        var module = unit.getModule().orElseThrow(() -> new IllegalArgumentException("无有效模块声明"));
        var pending = new ArrayDeque<String>();
        for (var directive : module.getDirectives())
            if (directive.isModuleRequiresDirective()) pending.add(directive.asModuleRequiresDirective().getNameAsString());
        record Entry(File file, ModuleDescriptor descriptor) { }
        var available = new LinkedHashMap<String, Entry>();
        for (File file : classpath) {
            if (file == null || !file.exists()) continue;
            try {
                for (var ref : ModuleFinder.of(file.toPath()).findAll())
                    available.putIfAbsent(ref.descriptor().name(), new Entry(file, ref.descriptor()));
            } catch (RuntimeException unsupported) { /* Non-modular entries remain on the classpath. */ }
        }
        var selected = new LinkedHashSet<File>(); var seen = new HashSet<String>();
        while (!pending.isEmpty()) {
            String name = pending.removeFirst();
            if (!seen.add(name) || ModuleFinder.ofSystem().find(name).isPresent()) continue;
            var entry = available.get(name);
            if (entry == null) throw new IllegalArgumentException("找不到生产模块依赖：" + name);
            selected.add(entry.file());
            for (var dependency : entry.descriptor().requires()) pending.addLast(dependency.name());
        }
        return selected;
    }
}
