package com.casc.unittestagent.service;

import com.casc.unittestagent.model.FixturePlan;
import com.intellij.openapi.project.Project;
import java.util.*;

/** Shares only immutable source/fixture descriptions; each candidate still compiles and runs independently. */
final class FixturePlanCache {
    private static final Map<Project, LinkedHashMap<List<String>, FixturePlan>> CACHE = new WeakHashMap<>();
    private static List<String> key(FixturePlan plan) { return List.of(plan.owner(), plan.sourceHash(), plan.environmentHash(), plan.policyHash()); }
    static synchronized FixturePlan reuse(Project project, FixturePlan plan) {
        var entries=CACHE.get(project); return entries==null ? plan : entries.getOrDefault(key(plan),plan);
    }
    static synchronized void remember(Project project, FixturePlan plan) {
        if (project==null || plan==null || plan.verifiedFixtureHash().isBlank())return;
        var entries=CACHE.computeIfAbsent(project,ignored -> new LinkedHashMap<>());
        entries.put(key(plan),plan); while(entries.size()>64)entries.remove(entries.keySet().iterator().next());
    }
}
