package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;

public class ExplicitMockConstructionTest extends TestCase {
    private static final String PEERS = """
            class Fixture {
                private final Port primary, secondary;
                Fixture(Port backup, Port active) { primary = active; secondary = backup; }
                Optional<String> lookup(long id) { return primary.find(id); }
            }
            interface Port { Optional<String> find(long id); }
            """;

    public void testSameTypeConstructorUsesAssignedFieldInParameterOrder() throws Exception {
        var model = new JavaSourceAnalyzer().analyze("import java.util.Optional;\n" + PEERS, "lookup");
        var code = generate(model);
        assertTrue(code, code.contains("private Port secondary;"));
        assertTrue(code, code.contains("new Fixture(secondary, primary)"));
        assertTrue(code, code.contains("when(primary.find(id))"));
        assertFalse(code, code.contains("@InjectMocks"));
        assertTrue(code, code.indexOf("MockitoAnnotations.initMocks(this)") < code.indexOf("new Fixture("));
        run(code, PEERS);
    }

    public void testMixedConfigurationDoesNotPassNullToStringOperations() throws Exception {
        String source = """
                class Fixture {
                    private final String left, right;
                    private final int limit;
                    private final Handler handler;
                    Fixture(String begin, String end, Handler worker, int count) {
                        this.right = end;
                        this.left = begin;
                        this.handler = worker;
                        this.limit = count;
                    }
                    String parse(String text) {
                        if (text == null || text.isEmpty()) return "";
                        int start = text.indexOf(left);
                        if (start == -1) return text;
                        return handler.apply(text.substring(start + left.length()), right, limit);
                    }
                }
                interface Handler { String apply(String text, String suffix, int count); }
                """;
        var model = new JavaSourceAnalyzer().analyzeTargetMethod(source, "Fixture#parse(String)");
        var code = generate(model);
        assertTrue(code, code.contains("new Fixture(\"value1\", \"value2\", handler, 1)"));
        assertFalse(code, code.contains("@InjectMocks"));
        run(code, source);
    }

    public void testDisabledAndMissingMocksCannotBeReintroducedByConstructor() {
        var model = new JavaSourceAnalyzer().analyzeClass(PEERS, "Fixture", 1).getMethods().get(0);
        var scenarios = new TestScenarioPlanner().plan(model);
        var strategy = new MockStrategyPlanner().plan(model, scenarios);
        strategy.getStrategyItems().stream().filter(item -> item.getSource().equals("secondary"))
                .findFirst().orElseThrow().setGenerate(false);
        var generator = new JUnitMockitoTestGenerator();
        String code = generator.generate(model, scenarios, strategy).getContent();
        assertFalse(code, code.contains("new Fixture("));
        assertFalse(code, code.contains("private Port secondary;"));
        generator.setMockitoAvailable(false);
        assertFalse(generator.generate(model, scenarios, strategy).getContent().contains("new Fixture(secondary"));
    }

    public void testGenericPeersKeepNestedTypeAndActualArguments() throws Exception {
        String source = """
                class Fixture {
                    interface Port<T> { T read(); }
                    private final Port<String> names;
                    private final Port<Long> ids;
                    Fixture(Port<Long> a, Port<String> b) { names = b; ids = a; }
                    String lookup() { return names.read(); }
                }
                """;
        var model = new JavaSourceAnalyzer().analyze(source, "lookup");
        var code = generate(model);
        assertTrue(code, code.contains("private Fixture.Port<Long> ids;"));
        assertTrue(code, code.contains("new Fixture(ids, names)"));
        run(code, source);
    }

    public void testParameterMockCannotSupplyAnUnrelatedFieldOfTheSameName() {
        String source = """
                class Fixture {
                    UserRepository primary, backup;
                    Fixture(UserRepository a, UserRepository b) { primary = a; backup = b; }
                    void use(UserRepository backup) { primary.read(); backup.read(); }
                }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "use");
        assertTrue(ExplicitMockConstruction.expression(method, d -> true).isEmpty());
    }

    public void testAvoidsUnprovenAndUnnecessaryConstructorCalls() {
        for (String ctor : List.of(
                "private Fixture(Port a, Port b) { left = a; right = b; }",
                "Fixture(Port a, Port b) { left = a; right = b; } Fixture() {}",
                "Fixture(Port a, Port b) throws Exception { left = a; right = b; }",
                "Fixture(Port a, Port b) { left = a; right = a; }",
                "Fixture(Port a, Port b) { left = a; left = b; }",
                "Fixture(Port a, Port b) { left = a; right = wrap(b); }",
                "Fixture(Port a, Port b) { left = a; right = b; a.connect(); }",
                "Fixture(Port left, Port right) { left = left; right = right; }",
                "Fixture(Port left, Port right) { this.left = left; this.right = right; } Extra extra;")) {
            String source = "class Fixture { Port left, right; " + ctor + " void f() { left.connect(); right.connect();"
                    + (ctor.contains("Extra") ? "extra.connect();" : "") + " } }";
            var model = new JavaSourceAnalyzer().analyze(source, "f");
            assertTrue(ctor, ExplicitMockConstruction.expression(model, d -> true).isEmpty());
        }
        var distinct = new JavaSourceAnalyzer().analyze("""
                class Fixture {
                    Port left; Handler right;
                    Fixture(Port a, Handler b) { left = a; right = b; }
                    void f() { left.connect(); right.connect(); }
                }
                """, "f");
        assertTrue(ExplicitMockConstruction.expression(distinct, d -> true).isEmpty());
    }

    private String generate(MethodModel model) {
        new TestDataGenerator().enrich(model);
        var scenarios = new TestScenarioPlanner().plan(model, TestStrategySelection.defaults());
        var strategy = new MockStrategyPlanner().plan(model, scenarios);
        return new JUnitMockitoTestGenerator().generate(model, scenarios, strategy).getContent();
    }

    private void run(String code, String source) throws Exception {
        var root = Files.createTempDirectory("unitmind-ctor-");
        try {
            var execution = FixtureExecutor.run(code + "\n" + source, root);
            assertTrue(code + execution.evidence(), execution.green());
        } finally {
            FileUtil.delete(root.toFile());
        }
    }
}
