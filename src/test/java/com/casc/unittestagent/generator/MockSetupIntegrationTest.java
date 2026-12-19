package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MethodGenerationItem;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class MockSetupIntegrationTest extends TestCase {
    private static final String PEERS = """
            class Fixture {
                private final Store cache, principal;
                Fixture(Store first, Store second) { this.principal = first; this.cache = second; }
                public String cached(Long id) { return cache.find(id).orElse("absent"); }
                public String required(Long id) { return this.principal.find(id).orElseThrow(IllegalStateException::new); }
            }
            interface Store { java.util.Optional<String> find(Long id); }
            """;

    public void testMergedTestsRetainBothConstructorBindingsAndActualFallbacks() throws Exception {
        for (boolean extension : List.of(false, true)) {
            var owner = new JavaSourceAnalyzer().analyzeClass(PEERS, "Fixture", -1);
            assertEquals(2, owner.getMethods().size());
            var items = new ArrayList<MethodGenerationItem>();
            for (var method : owner.getMethods()) {
                var result = plan(method);
                var file = new JUnitMockitoTestGenerator().generate(method, result.getScenarios(), result.getMockStrategy());
                if (extension && items.isEmpty()) file.setContent(file.getContent().replace("class FixtureTest",
                        "@org.junit.jupiter.api.extension.ExtendWith(org.mockito.junit.jupiter.MockitoExtension.class)\nclass FixtureTest"));
                result.setGeneratedTestFile(file);
                var item = new MethodGenerationItem();
                item.setResult(result);
                item.setMethodId(method.getMethodId());
                items.add(item);
            }
            var merged = new ClassTestAssembler().assemble(owner, items);
            assertTrue(merged.getWarnings().toString(), merged.getRejectedMethodIds().isEmpty());
            var code = merged.getGeneratedTestFile().getContent();
            assertTrue(code, code.contains("when(cache.find(id))"));
            assertTrue(code, code.contains("when(principal.find(id))"));
            assertTrue(code, code.contains("assertThrows(IllegalStateException.class"));
            assertTrue(code, code.contains("assertEquals(\"absent\""));
            assertEquals(code, 1, code.split("new Fixture\\(principal, cache\\)", -1).length - 1);
            assertEquals(code, extension ? 0 : 1, code.split("initMocks\\(this\\)", -1).length - 1);
            assertFalse(code, code.contains("@InjectMocks"));
            run(code, PEERS, 4);
        }
    }

    public void testNullKeyDoesNotStubAnUnreachedQuery() throws Exception {
        String source = """
                class Fixture {
                    Store store;
                    public Record lookup(Integer key) {
                        return null != key ? this.store.find(key).orElseThrow(() -> new IllegalStateException("missing " + key)) : new Record();
                    }
                }
                interface Store { java.util.Optional<Record> find(Integer key); }
                class Record {}
                """;
        var result = plan(new JavaSourceAnalyzer().analyze(source, "lookup"));
        var preview = MockSetupPreview.describe(result);
        assertTrue(preview, preview.contains("store.find(key)") && preview.contains("key = null"));
        var code = generate(result);
        assertTrue(code, code.contains("assertSame(") && code.contains("assertThrows(") && code.contains("assertNotNull("));
        assertEquals(code, 2, code.split("when\\(", -1).length - 1);
        run(code, source, 3);
        result.getMockStrategy().getStrategyItems().get(0).setGenerate(false);
        assertTrue(MockSetupPreview.describe(result).contains("未启用"));
        var disabled = generate(result);
        assertFalse(disabled, disabled.contains("when("));
        assertTrue(disabled, disabled.contains("assertNotNull("));
        run(disabled, source, 1);
    }

    public void testNoInferredStubForUnresolvedTypeSideEffectOrUnsupportedFallback() {
        for (var expression : List.of("store.find(helper()).orElse(null)", "store.find(id).orElse(helper())",
                "store.other(id).orElse(null)", "store.find(id).orElseThrow(() -> factory.create())")) {
            String source = "class Fixture { Store store; String lookup(String id) { return " + expression + "; } }"
                    + " interface Store { java.util.Optional<String> find(String id); }";
            var result = plan(new JavaSourceAnalyzer().analyze(source, "lookup"));
            assertFalse(expression, result.getScenarios().stream().anyMatch(OptionalLookup::applies));
            assertFalse(expression, generate(result).contains("when(store."));
        }
    }

    public void testMethodArgumentMockIsNotSubstitutedForExplicitNullOrDisabledInput() throws Exception {
        String source = """
                class Fixture {
                    public String lookup(RemoteClient client) {
                        if (client == null) return "none";
                        return client.load();
                    }
                }
                interface RemoteClient { String load(); }
                """;
        var result = plan(new JavaSourceAnalyzer().analyze(source, "lookup"));
        String code = generate(result);
        assertTrue(code, code.contains("RemoteClient client = null;"));
        assertTrue(code, code.contains("assertEquals(\"none\""));
        result.getMockStrategy().getStrategyItems().get(0).setGenerate(false);
        String disabled = generate(result);
        assertFalse(disabled, disabled.contains("@Mock\n") || disabled.contains("mock(RemoteClient.class)"));
    }

    public void testPreviewMatchesScopedAnswersAndRespondsToDeselection() {
        var result = plan(new JavaSourceAnalyzer().analyze("""
                class Fixture {
                    Gate gate;
                    public int read(long id) {
                        if (!gate.allowed(id)) throw new IllegalStateException();
                        return 1;
                    }
                }
                interface Gate { boolean allowed(long id); }
                """, "read"));
        String preview = MockSetupPreview.describe(result);
        assertTrue(preview, preview.contains("when(gate.allowed(id)).thenReturn(true)"));
        assertTrue(preview, preview.contains("when(gate.allowed(id)).thenReturn(false)"));
        assertTrue(MockSetupPreview.generationNotes(result).contains("when(gate.allowed(id)).thenReturn(false)"));
        result.getMockStrategy().getStrategyItems().get(0).setGenerate(false);
        assertFalse(MockSetupPreview.describe(result).contains("when(gate."));
        assertFalse(MockSetupPreview.generationNotes(result).contains("when(gate."));
        assertFalse(generate(result).contains("when(gate."));
    }

    public void testStaticMethodCalledThroughInstanceDoesNotBecomeAnInstanceStub() {
        var result = plan(new JavaSourceAnalyzer().analyze("""
                class Fixture {
                    Gate gate;
                    public int read(long id) {
                        if (!this.gate.allowed(id)) throw new IllegalStateException();
                        return 1;
                    }
                }
                class Gate { static boolean allowed(long id) { return id > 0; } }
                """, "read"));
        assertTrue(result.getMethodModel().getCallContexts().stream().anyMatch(c -> "STATIC_CALL".equals(c.getKind())));
        assertFalse(MockSetupPreview.describe(result).contains("when(gate."));
        assertFalse(generate(result).contains("when(gate."));
    }

    private GenerationResult plan(MethodModel method) {
        new TestDataGenerator().enrich(method);
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setScenarios(new TestScenarioPlanner().plan(method, TestStrategySelection.defaults()));
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        return result;
    }

    private String generate(GenerationResult result) {
        return new JUnitMockitoTestGenerator().generate(result.getMethodModel(), result.getScenarios(),
                result.getMockStrategy()).getContent();
    }

    private void run(String code, String source, int tests) throws Exception {
        var dir = Files.createTempDirectory("unitmind-lookup-");
        try {
            var execution = FixtureExecutor.run(code + "\n" + source, dir);
            assertTrue(code + execution.evidence(), execution.green());
            assertEquals(code, tests, execution.passed());
        } finally {
            FileUtil.delete(dir.toFile());
        }
    }
}
