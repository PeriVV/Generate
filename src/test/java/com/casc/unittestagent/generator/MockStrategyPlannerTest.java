package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.MockStrategyItem;
import junit.framework.TestCase;

import java.util.List;

public class MockStrategyPlannerTest extends TestCase {
    public void testOwnedFinalContainerIsNotPlannedAsInjectableMock() {
        String source="""
                class Registry<T> {
                    private final java.util.Map<String,T> peers = new java.util.HashMap<>();
                    private final java.util.function.Function<T,String> nodeIdOf;
                    Registry(java.util.function.Function<T,String> nodeIdOf) { this.nodeIdOf = nodeIdOf; }
                    void update(T value) { peers.put(nodeIdOf.apply(value),value); }
                }
                """;
        MethodModel method=new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(source,"update");
        assertTrue(method.getDependencies().stream().anyMatch(d->d.getFieldName().equals("peers") && d.isInternallyOwned()));
        assertTrue(method.getDependencies().stream().anyMatch(d->d.getFieldName().equals("nodeIdOf") && !d.isInternallyOwned()));
        MockStrategy strategy=new MockStrategyPlanner().plan(method,List.of());
        assertFalse(strategy.getMockFields().stream().anyMatch(field->field.endsWith(" peers")));
        assertTrue(strategy.getMockFields().stream().anyMatch(field->field.endsWith(" nodeIdOf")));
        assertTrue(strategy.getStrategyItems().stream().anyMatch(item->item.getSource().equals("peers") && !item.isGenerate()
                && item.getRemark().contains("内部状态")));
    }
    public void testMutableOwnedCacheRemainsRealButConstructorInjectedMapDoesNot() {
        String source = """
                import java.util.Map;
                import java.util.HashMap;
                class Registry {
                    private Map<String,String> cache = new HashMap<>();
                    private Map<String,String> repository = new HashMap<>();
                    Registry(Map<String,String> repository) { this.repository = repository; }
                    String find(String key) { return cache.get(key) + repository.get(key); }
                    void load(String key, String value) { cache.put(key, value); }
                }
                """;
        var method = new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(source, "find");
        assertTrue(method.getDependencies().stream().anyMatch(d -> d.getFieldName().equals("cache") && d.isInternallyOwned()));
        assertTrue(method.getDependencies().stream().anyMatch(d -> d.getFieldName().equals("repository") && !d.isInternallyOwned()));
        var strategy = new MockStrategyPlanner().plan(method, List.of());
        assertFalse(strategy.getMockFields().stream().anyMatch(f -> f.endsWith(" cache")));
        assertTrue(strategy.getMockFields().stream().anyMatch(f -> f.endsWith(" repository")));
    }
    public void testLifecycleLoadedStatePlansTheLoaderInsteadOfUninjectableConfigMock() {
        String source = """
                class Registry {
                    private final Loader loader;
                    private Config config;
                    Registry(Loader loader) { this.loader = loader; }
                    @jakarta.annotation.PostConstruct public void load() { config = loader.read(); }
                    String value() { return config.getValue(); }
                }
                """;
        var method = new com.casc.unittestagent.parser.JavaSourceAnalyzer().analyze(source, "value");
        assertTrue(method.getDependencies().stream().anyMatch(d -> d.getFieldName().equals("config") && d.isInternallyOwned()));
        assertTrue(method.getDependencies().stream().anyMatch(d -> d.getFieldName().equals("loader") && !d.isInternallyOwned()));
        var strategy = new MockStrategyPlanner().plan(method, List.of());
        assertFalse(strategy.getMockFields().stream().anyMatch(f -> f.endsWith(" config")));
        assertTrue(strategy.getMockFields().stream().anyMatch(f -> f.endsWith(" loader")));
    }
    public void testStaticMockStrategyIsDisabledByDefault() {
        MethodModel method = new MethodModel();
        method.setMethodBodyText("sorted.sort(Comparator.comparingInt(Evaluator::cost));");

        MockStrategy strategy = new MockStrategyPlanner().plan(method, List.of());
        MockStrategyItem item = strategy.getStrategyItems().stream()
                .filter(candidate -> "Comparator".equals(candidate.getObjectName()))
                .findFirst().orElse(null);

        assertNotNull(item);
        assertFalse(item.isGenerate());
        assertTrue(item.getMockitoStrategy().contains("真实调用"));
    }
}
