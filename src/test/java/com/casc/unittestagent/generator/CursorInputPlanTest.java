package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class CursorInputPlanTest extends TestCase {
    private static final String ITERATOR = """
            class Fixture {
                public static String read(java.util.Iterator<String> words) {
                    if (!words.hasNext()) throw new IllegalArgumentException("empty");
                    return words.next();
                }
            }
            """;

    private static final String TOKENIZER = """
            class Fixture {
                public static String read(java.util.StringTokenizer cursor) {
                    if (!cursor.hasMoreTokens()) return "none";
                    return cursor.nextToken();
                }
            }
            """;

    private static final String SERVICE = """
            class Fixture {
                private Decoder decoder;
                static class Parts extends java.util.StringTokenizer {
                    Parts(String input) { super(input, ";", true); }
                }
                Class<?> load(String name) { return decoder.lookup(name); }
                public Item read(Parts parts) {
                    if (!parts.hasMoreTokens()) throw new IllegalArgumentException();
                    Class<?> item = load(parts.nextToken());
                    return decoder.create(null, item, Context.none());
                }
            }
            interface Decoder {
                Class<?> lookup(String name);
                Item create(Object prior, Class<?> type, Context context);
            }
            class Context { static Context none() { return new Context(); } }
            class Item {}
            """;

    public void testJdkCursorsUseRealValuesWithoutMockito() throws Exception {
        for (String source : List.of(ITERATOR, TOKENIZER)) {
            var result = plan(source, null);
            String code = render(result, false);
            assertEquals(code, 3, result.getScenarios().size());
            assertFalse(code, code.contains("mock(") || code.contains("org.mockito"));
            assertTrue(code, code.contains("assertEquals(\"alpha\", result)") && code.contains("assertEquals(\"beta\","));
            assertTrue(code, code.contains("assertFalse("));
            run(source, code, 3);
        }
    }

    public void testOneSelectedStrategyAndChangedInputs() {
        var result = plan(ITERATOR, null);
        var method = result.getMethodModel();
        var branches = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        assertEquals(3, branches.size());
        var errors = new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.EXCEPTION_PATHS)));
        assertEquals(1, errors.size());
        assertEquals("EXCEPTION", errors.get(0).getType());
        result.setScenarios(errors);
        errors.get(0).setInputValues(Map.of("words", "null"));
        assertFalse(render(result, false).contains("    @Test"));
        assertTrue(MockSetupPreview.describe(result).contains("输入已变化"));
    }

    public void testOnlyTheRealMethodConsumesTheNextItemWhenDelegating() throws Exception {
        String source = ITERATOR.replace("public static", "private Catalog catalog; public")
                .replace("return words.next();", "return this.catalog.lookup(words.next());")
                + "\ninterface Catalog { String lookup(String item); }";
        var result = plan(source, null);
        String code = render(result, true);
        assertTrue(code, code.contains("when(catalog.lookup(\"alpha\")).thenReturn(\"stubResult\")"));
        assertFalse(code, code.contains("catalog.lookup(words.next())"));
        assertTrue(code, code.contains("assertEquals(\"stubResult\", result)"));
        assertTrue(code, code.contains("assertEquals(\"beta\", words.next())"));
        run(source, code, 3);
    }

    public void testRealNestedCursorAndExactDownstreamAnswers() throws Exception {
        var symbols = symbols();
        var result = plan(SERVICE, symbols);
        String code = render(result, true);
        String preview = MockSetupPreview.describe(result);
        for (var evidence : List.of("new Fixture.Parts(\"java.lang.String\")",
                "doReturn(String.class).when(decoder).lookup(\"java.lang.String\")",
                "when(decoder.create(isNull(), eq(String.class), any()))")) {
            assertTrue(code, code.contains(evidence));
            assertTrue(preview, preview.contains(evidence));
        }
        assertTrue(code, code.contains("assertSame(expectedType, result)"));
        run(SERVICE, code, 2);
        run(SERVICE.replace("return new Context();", "return null;"), code, 2);
        result.getMockStrategy().getStrategyItems().forEach(item -> item.setGenerate(false));
        var disabled = render(result, true);
        assertFalse(disabled, disabled.contains("when(decoder"));
        assertFalse(MockSetupPreview.generationNotes(result).contains("when(decoder"));
        assertTrue(disabled, disabled.contains("assertThrows(IllegalArgumentException.class"));
        run(SERVICE, disabled, 1);
    }

    public void testVisibleAndPrivateEmptyExceptionsKeepRealCursorState() throws Exception {
        String source = ITERATOR.replace("class Fixture {", "class Fixture { static class Missing extends RuntimeException {}")
                .replace("new IllegalArgumentException(\"empty\")", "new Missing()");
        String visible = render(plan(source, null), false);
        assertTrue(visible, visible.contains("assertThrows(Fixture.Missing.class"));
        run(source, visible, 3);
        String hidden = source.replace("static class Missing", "private static class Missing");
        var result = plan(hidden, null);
        assertTrue(result.getScenarios().stream().anyMatch(TestScenario::isRequiresModelPlanning));
        String code = render(result, false);
        assertFalse(code, code.contains("assertThrows(") || code.contains("Missing.class"));
        run(hidden, code, 2);
    }

    public void testProjectWildcardsAndAmbiguousOrMissingTypeEvidence() {
        String source = "package client;\nimport catalog.api.*;\n"
                + SERVICE.substring(0, SERVICE.indexOf("interface Decoder"));
        var symbols = symbols();
        var decoder = symbols.getTypes().get(0);
        decoder.setQualifiedName("catalog.api.Decoder");
        decoder.getMethods().get(1).setReturnType("catalog.api.Item");
        symbols.getTypes().get(1).setQualifiedName("catalog.api.Item");
        var result = plan(source, symbols);
        String code = render(result, true);
        assertTrue(code, code.contains("import catalog.api.Decoder;"));
        assertTrue(code, code.contains("import catalog.api.Item;"));
        assertTrue(code, code.contains("mock(catalog.api.Item.class)"));
        assertTrue(MockSetupPreview.describe(result).contains("new Fixture.Parts("));

        var conflict = new TypeSymbol();
        conflict.setQualifiedName("other.Item");
        symbols.setTypes(List.of(decoder, symbols.getTypes().get(1), conflict));
        String ambiguous = source.replace("import catalog.api.*;", "import catalog.api.*; import other.*;");
        assertTrue(plan(ambiguous, symbols).getScenarios().stream().noneMatch(CursorInputPlan::applies));
        String explicit = ambiguous.replace("class Fixture", "import catalog.api.Item; class Fixture");
        assertTrue(render(plan(explicit, symbols), true).contains("mock(catalog.api.Item.class)"));
        String missing = explicit.replace("import catalog.api.Item;", "import absent.Item;");
        assertTrue(plan(missing, symbols).getScenarios().stream().noneMatch(CursorInputPlan::applies));

        conflict.setQualifiedName("client.Item");
        assertTrue(plan(source, symbols).getScenarios().stream().noneMatch(CursorInputPlan::applies));
    }

    public void testUnverifiedConstructorCallOrAmbiguousFactoryDoesNotSupplyStubs() {
        for (var source : List.of(
                SERVICE.replace("static class Parts", "class Parts"),
                SERVICE.replace("Parts(String", "private Parts(String"),
                SERVICE.replace("\";\"", "\".\""),
                SERVICE.replace("true);", "true); nextToken();"),
                SERVICE.replace("lookup(name)", "lookup(name.trim())"),
                SERVICE.replace("item, Context.none()", "String.class, Context.none()"),
                SERVICE.replace("return decoder.create", "parts.nextToken(); return decoder.create"),
                SERVICE.replace("static class Parts", "private static class Parts"))) {
            var result = plan(source, symbols());
            assertTrue(source, result.getScenarios().stream().noneMatch(CursorInputPlan::applies));
        }
        assertTrue(plan(SERVICE, null).getScenarios().stream().noneMatch(CursorInputPlan::applies));
        var ambiguous = symbols();
        ambiguous.getTypes().get(0).getMethods().add(member("lookup", "Class<?>", "Object"));
        assertTrue(plan(SERVICE, ambiguous).getScenarios().stream().noneMatch(CursorInputPlan::applies));
    }

    private ProjectSymbolSnapshot symbols() {
        var symbols = new ProjectSymbolSnapshot();
        var decoder = new TypeSymbol();
        decoder.setQualifiedName("Decoder");
        decoder.getMethods().add(member("lookup", "Class<?>", "String"));
        decoder.getMethods().add(member("create", "Item", "Object", "Class<?>", "Context"));
        var item = new TypeSymbol();
        item.setQualifiedName("Item");
        symbols.setTypes(List.of(decoder, item));
        return symbols;
    }

    private CallableSymbol member(String name, String type, String... arguments) {
        var symbol = new CallableSymbol();
        symbol.setName(name);
        symbol.setReturnType(type);
        symbol.setParameterTypes(List.of(arguments));
        symbol.setVisibility("public");
        return symbol;
    }

    private GenerationResult plan(String source, ProjectSymbolSnapshot symbols) {
        var method = new JavaSourceAnalyzer().analyze(source, "read");
        new TestDataGenerator().enrich(method);
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setSymbolSnapshot(symbols);
        result.setScenarios(new TestScenarioPlanner().plan(method, TestStrategySelection.defaults(), symbols));
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        return result;
    }

    private String render(GenerationResult result, boolean mockito) {
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(mockito);
        return generator.generate(result.getMethodModel(), result.getScenarios(), result.getMockStrategy(),
                result.getSymbolSnapshot()).getContent();
    }

    private void run(String source, String generated, int expected) throws Exception {
        var dir = Files.createTempDirectory("unitmind-cursor-");
        try {
            var run = FixtureExecutor.run(generated + "\n" + source, dir);
            assertTrue(generated + run.evidence(), run.green());
            assertEquals(generated, expected, run.found());
        } finally {
            FileUtil.delete(dir.toFile());
        }
    }
}
