package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TypeSymbol;

import javax.lang.model.SourceVersion;
import java.util.List;

/** Resolve declared names against the captured project types without loading any project class. */
final class ProjectTypeLookup {
    private ProjectTypeLookup() {}

    static List<TypeSymbol> candidates(MethodModel method, ProjectSymbolSnapshot symbols, String name) {
        if (symbols == null || name == null || !SourceVersion.isName(name)) return List.of();
        if (name.contains(".")) return exact(symbols, name);
        var imports = method.getImports().stream().filter(i -> i.endsWith("." + name)).distinct().toList();
        // An explicit import must never fall back to an unrelated type if the snapshot is incomplete.
        if (!imports.isEmpty()) return imports.size() == 1 ? exact(symbols, imports.get(0)) : List.of();
        String pkg = method.getPackageName();
        var local = exact(symbols, pkg == null || pkg.isEmpty() ? name : pkg + "." + name);
        if (!local.isEmpty()) return local;
        return symbols.getTypes().stream().filter(t -> {
            String q = t.getQualifiedName();
            return q != null && q.endsWith("." + name) && SourceVersion.isName(q)
                    && method.getImports().contains(q.substring(0, q.length() - name.length()) + "*");
        }).toList();
    }

    private static List<TypeSymbol> exact(ProjectSymbolSnapshot symbols, String name) {
        return symbols.getTypes().stream().filter(t -> name.equals(t.getQualifiedName())).toList();
    }
}
