package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class OptionalLookupLocalTest extends TestCase {
    private static final String GUARDED = """
            if (null == (id)) { return null; }
            final java.util.Optional<String> found = this.store.find(id);
            return (found).orElseThrow(IllegalArgumentException::new);
            """;

    public void testGuardedLocalUsesActualLookupAndEditedKeys() throws Exception {
        var source = fixture("Long", GUARDED);
        var result = plan(source);
        scenario(result, OptionalLookup.HIT).setInputValues(Map.of("id", "-73L"));
        scenario(result, OptionalLookup.MISS).setInputValues(Map.of("id", "42L"));
        String code = generate(result);
        assertEquals(code, 2, code.split("when\\(store.find\\(id\\)\\)", -1).length - 1);
        assertTrue(code, code.contains("id = -73L;") && code.contains("id = 42L;"));
        assertTrue(code, code.contains("assertSame(") && code.contains("assertThrows(IllegalArgumentException.class"));
        assertTrue(code, code.contains("id = null;") && code.contains("assertNull("));
        run(source, code, 3);
    }

    public void testUnwrappedValueCanBeReturnedThroughALocal() throws Exception {
        String source = fixture("String", """
                String row = store.find(id).orElse(null);
                return (row);
                """);
        String code = generate(plan(source));
        assertTrue(code, code.contains("when(store.find(id))") && code.contains("assertNull("));
        run(source, code, 2);
    }

    public void testBothLocalsCanBeInferredAfterAnEarlyReturn() throws Exception {
        String source = fixture("Integer", """
                if (id == null) return new String();
                var found = store.find(id);
                var row = found.orElse("missing");
                return row;
                """);
        String code = generate(plan(source));
        assertTrue(code, code.contains("assertNotNull(") && code.contains("assertEquals(\"missing\""));
        run(source, code, 3);
    }

    public void testSingleStrategiesRetainOnlyTheirLookupPathsWithoutUnstubbedBranches() throws Exception {
        var expected = Map.of(
                TestStrategy.BRANCH_COVERAGE, List.of(OptionalLookup.HIT, OptionalLookup.MISS, OptionalLookup.BYPASS),
                TestStrategy.EQUIVALENCE_PARTITIONING, List.of(OptionalLookup.HIT, OptionalLookup.MISS),
                TestStrategy.BOUNDARY_VALUE, List.of(OptionalLookup.BYPASS),
                TestStrategy.EXCEPTION_PATHS, List.of(OptionalLookup.MISS));
        String source = fixture("String", GUARDED);
        for (var strategy : TestStrategy.values()) {
            var result = plan(source, new TestStrategySelection(Set.of(strategy)));
            var scenarios = result.getScenarios();
            assertEquals(strategy.name(), expected.get(strategy), scenarios.stream()
                    .map(TestScenario::getOracleEvidence).toList());
            assertTrue(scenarios.stream().allMatch(s -> s.getStrategies().equals(Set.of(strategy))));
            if (strategy == TestStrategy.BRANCH_COVERAGE) {
                scenario(result, OptionalLookup.HIT).setInputValues(Map.of("id", "\"changed\""));
                scenario(result, OptionalLookup.MISS).setInputValues(Map.of("id", "\"\""));
                String code = generate(result);
                assertTrue(code, code.contains("id = \"changed\";") && code.contains("id = \"\";"));
                assertTrue(MockSetupPreview.generationNotes(result).contains("store.find(id)"));
                run(source, code, 3);
            }
        }
    }

    public void testContradictoryInputsOrDisabledMocksDoNotLeakToTestsOrNotes() {
        var result = plan(fixture("Integer", GUARDED));
        var hit = scenario(result, OptionalLookup.HIT);
        var miss = scenario(result, OptionalLookup.MISS);
        var bypass = scenario(result, OptionalLookup.BYPASS);
        hit.setInputValues(Map.of("id", "(null)"));
        miss.setInputValues(Map.of("id", "input()"));
        bypass.setInputValues(Map.of("id", "7"));
        assertFalse(generate(result).contains("@Test"));
        assertFalse(MockSetupPreview.generationNotes(result).contains("store.find(id)"));
        hit.setInputValues(Map.of("id", "73"));
        hit.setEnabled(false);
        assertFalse(generate(result).contains("when("));
        hit.setEnabled(true);
        result.getMockStrategy().getStrategyItems().stream().filter(item -> "store".equals(item.getSource()))
                .findFirst().orElseThrow().setGenerate(false);
        assertFalse(generate(result).contains("when("));
        assertFalse(MockSetupPreview.generationNotes(result).contains("store.find(id)"));
    }

    public void testEditedGuardKeysMustBeConcreteAndMatchTheDeclaredType() {
        for (var entry : Map.of(
                "Integer", List.of("-3", "+12", "(0)", "0x2A", "-2_147_483_648"),
                "Long", List.of("42L", "-17l", "9_000L", "-9_223_372_036_854_775_808l"),
                "String", List.of("\"\"", "\"null\"", "\"value\"")).entrySet()) {
            var result = plan(fixture(entry.getKey(), GUARDED));
            var lookup = OptionalLookup.find(result.getMethodModel(), null).orElseThrow();
            var hit = scenario(result, OptionalLookup.HIT);
            for (String literal : entry.getValue()) {
                hit.setInputValues(Map.of("id", literal));
                assertTrue(literal, lookup.matchesInputs(hit));
            }
            for (String invalid : List.of("null", "id", "value()", "false", "0.5", "99999999999999999999999",
                    "Long".equals(entry.getKey()) ? "17" : "17L")) {
                hit.setInputValues(Map.of("id", invalid));
                assertFalse(invalid, lookup.matchesInputs(hit));
            }
            hit.setInputValues(Map.of());
            assertFalse(lookup.matchesInputs(hit));
        }
    }

    public void testRejectsUnprovenLocalsQueriesAndGuards() {
        String capture = "var found = store.find(id); ";
        String unwrap = "return found.orElse(null);";
        for (String body : List.of(
                capture + "found = store.find(3); " + unwrap,
                capture + "log(found); " + unwrap,
                capture + "return other.orElse(null);",
                capture + "return id == null ? null : found.orElse(null);",
                capture + "if (id == null) return null; " + unwrap,
                capture + "return found.orElseThrow(() -> new IllegalStateException(store.find(1).get()));",
                "String row = store.find(id).orElse(null); return row.trim();",
                "String row = store.find(id).orElse(null), other = row; return row;",
                "if (id != null) return null; " + capture + unwrap,
                "if (id == null) { audit(); return null; } " + capture + unwrap,
                "if (id == null) return fallback(); " + capture + unwrap,
                "var found = store.find(resolve(id)); " + unwrap,
                "java.util.Optional<String> found = store.unknown(id); " + unwrap)) {
            var method = new JavaSourceAnalyzer().analyze(fixture("Integer", body), "lookup");
            assertTrue(body, OptionalLookup.find(method, null).isEmpty());
        }
    }

    public void testLocalTypeAloneCannotProveAJdkOptionalLookup() {
        String source = fixture("Integer", GUARDED).replace("java.util.Optional", "Optional");
        for (String imports : List.of("import java.util.Optional;", "import java.util.*;")) {
            var method = new JavaSourceAnalyzer().analyze(imports + source, "lookup");
            assertTrue(imports, OptionalLookup.find(method, null).isPresent());
        }
        for (String other : List.of("import custom.Optional;" + source,
                source + "interface Optional<T> { T orElseThrow(java.util.function.Supplier<RuntimeException> e); }",
                "import java.util.Optional;" + source.replace("Optional<String> find", "Optional<Long> find"))) {
            var method = new JavaSourceAnalyzer().analyze(other, "lookup");
            assertTrue(other, OptionalLookup.find(method, null).isEmpty());
        }
    }

    public void testMemberExceptionsUseTheSubjectQualifierWithoutAnImport() throws Exception {
        for (var supplier : List.of("Missing::new", "Fixture.Missing::new", "() -> new Missing()")) {
            String source = memberException("Missing::new".equals(supplier) ? "public" : "", supplier);
            var result = plan(source);
            var miss = scenario(result, OptionalLookup.MISS);
            assertTrue(miss.getDescription(), miss.getDescription().contains("Fixture.Missing"));
            String code = generate(result);
            assertTrue(code, code.contains("assertThrows(Fixture.Missing.class"));
            assertFalse(code, code.contains("import Fixture.Missing;"));
            if (!supplier.startsWith("()")) run(source, code, 3);
        }
    }

    public void testPrivateMemberExceptionDropsOnlyTheMissingPath() throws Exception {
        String source = memberException("private", "Missing::new");
        var result = plan(source);
        assertFalse(result.getScenarios().stream().anyMatch(s -> OptionalLookup.MISS.equals(s.getOracleEvidence())));
        assertTrue(result.getScenarios().stream().anyMatch(s -> "EXCEPTION_REASON".equals(s.getType())
                && s.getDescription().contains("私有")));
        String code = generate(result);
        assertFalse(code, code.contains("assertThrows(") || code.contains("Missing.class"));
        assertFalse(MockSetupPreview.describe(result).contains("Optional.empty()"));
        assertFalse(MockSetupPreview.generationNotes(result).contains("Optional.empty()"));
        run(source, code, 2);

        var single = plan(memberException("private", "() -> new Fixture.Missing()"),
                new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertEquals(List.of(OptionalLookup.HIT, OptionalLookup.BYPASS), single.getScenarios().stream()
                .map(TestScenario::getOracleEvidence).toList());
        var previousMiss = scenario(plan(memberException("public", "Missing::new")), OptionalLookup.MISS);
        assertFalse(OptionalLookup.find(single.getMethodModel(), null).orElseThrow().matchesInputs(previousMiss));
    }

    private static String memberException(String modifier, String supplier) {
        return fixture("Long", GUARDED.replace("IllegalArgumentException::new", supplier))
                .replace("class Fixture {", "class Fixture { " + modifier + " static class Missing extends RuntimeException {}");
    }

    private static String fixture(String key, String body) {
        return """
                class Fixture {
                    private Store store;
                    public String lookup(%s id) { %s }
                }
                interface Store { java.util.Optional<String> find(%s id); }
                """.formatted(key, body, key);
    }

    private static GenerationResult plan(String source) {
        return plan(source, TestStrategySelection.defaults());
    }

    private static GenerationResult plan(String source, TestStrategySelection selection) {
        var method = new JavaSourceAnalyzer().analyze(source, "lookup");
        new TestDataGenerator().enrich(method);
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setScenarios(new TestScenarioPlanner().plan(method, selection));
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        return result;
    }

    private static TestScenario scenario(GenerationResult result, String evidence) {
        return result.getScenarios().stream().filter(s -> evidence.equals(s.getOracleEvidence())).findFirst().orElseThrow();
    }

    private static String generate(GenerationResult result) {
        return new JUnitMockitoTestGenerator().generate(result.getMethodModel(), result.getScenarios(),
                result.getMockStrategy()).getContent();
    }

    private static void run(String source, String code, int count) throws Exception {
        var root = Files.createTempDirectory("unitmind-optional-local-");
        try {
            var execution = FixtureExecutor.run(code + "\n" + source, root);
            assertTrue(code + execution.evidence(), execution.green());
            assertEquals(code, count, execution.passed());
        } finally {
            FileUtil.delete(root.toFile());
        }
    }
}
