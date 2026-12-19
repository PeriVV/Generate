package com.casc.unittestagent.coverage;

import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.SimpleName;
import java.util.*;

/** New fixture types may be imported; existing test/Oracle bindings may not be rebound. */
final class SharedFixtureImportGuard {
    private SharedFixtureImportGuard() { }
    static void validate(CompilationUnit before, CompilationUnit after) {
        Set<String> original = new HashSet<>(); before.getImports().forEach(i -> original.add(i.toString()));
        Set<String> proposed = new HashSet<>(); after.getImports().forEach(i -> proposed.add(i.toString()));
        if (!proposed.containsAll(original)) throw rejected();
        Set<String> names = new HashSet<>(); before.findAll(SimpleName.class).forEach(n -> names.add(n.asString()));
        for (var added : after.getImports()) {
            if (original.contains(added.toString())) continue;
            String name = added.getName().getIdentifier();
            if (added.isStatic() || added.isAsterisk() || names.contains(name)) throw rejected();
        }
    }
    private static RepairCandidateRejectedException rejected() {
        return new RepairCandidateRejectedException(RepairCandidateRejectedException.Stage.REPAIR_SCOPE,
                "共享准备修复必须保留已有 import；不得增加 static/wildcard import 或重新绑定原测试使用的名称。");
    }
}
