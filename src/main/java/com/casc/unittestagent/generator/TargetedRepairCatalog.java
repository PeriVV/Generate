package com.casc.unittestagent.generator;

import com.casc.unittestagent.coverage.ReflectiveAssertionNormalizer;
import java.util.*;

/** Named entry point for the same deterministic handlers used by generation/runtime preparation. */
public final class TargetedRepairCatalog {
    public record Result(String code, Set<String> rules) { public boolean changed() { return !rules.isEmpty(); } }
    private TargetedRepairCatalog() { }
    public static Set<String> supportedRules() { return Set.of("MOCKITO_ANNOTATION_IMPORT", "MOCKITO_MATCHER_ARGUMENTS", "REFLECTION_ASSERT_THROWS_WRAPS_CAUSE"); }
    public static Result repair(String code, boolean pluginOwned) {
        if (!pluginOwned) return new Result(code, Set.of());
        var normalized = TestCodeNormalizationPipeline.repairFrameworkErrors(code);
        var rules = new LinkedHashSet<String>(); normalized.edits().forEach(edit -> rules.add(edit.rule()));
        var reflection = ReflectiveAssertionNormalizer.normalize(normalized.code());
        if (reflection.isChanged()) rules.add("REFLECTION_ASSERT_THROWS_WRAPS_CAUSE");
        return new Result(reflection.getCode(), Set.copyOf(rules));
    }
}
