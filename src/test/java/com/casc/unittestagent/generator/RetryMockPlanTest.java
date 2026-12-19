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

public class RetryMockPlanTest extends TestCase {
    private static final String SERVICE = """
            class Fixture {
                private final Client client;
                Fixture(Client client) { this.client = client; }
                String fetch(String key) throws java.io.IOException {
                    try { return this.client.load(key); }
                    catch (java.io.IOException first) { return client.load(key); }
                }
            }
            """;
    private static final String CLIENT = "interface Client { String load(String key) throws java.io.IOException; }";
    private static final String SOURCE = SERVICE + CLIENT;
    private static final String LOOP = """
            class Fixture {
                static void fetch(MessageClient queue, String key) {
                    for (int i = 0; i < 3; i++) {
                        try { queue.send(key); return; }
                        catch (IllegalStateException failure) { if (i == 2) throw failure; }
                    }
                }
            }
            interface MessageClient { void send(String key); }
            """;
    private static final String PEERS = """
            class Fixture {
                private final Client primary;
                private final Client backup;
                Fixture(Client primary, Client backup) { this.primary = primary; this.backup = backup; }
                String fetch(String key) throws java.io.IOException {
                    try { return primary.load(key); }
                    catch (java.io.IOException first) { return backup.load(key); }
                }
            }
            """ + CLIENT;

    public void testImmediateSuccessRecoveryAndLastFailureAreIndependentAndExecutable() throws Exception {
        var result = plan(SOURCE);
        var cases = result.getScenarios();
        assertEquals(3, cases.size());
        String code = generate(result);
        code = new GeneratedTestCodePostProcessor().process(code, result.getMethodModel()).getCode();
        String preview = MockSetupPreview.describe(result);
        for (String fragment : List.of("when(client.load(key)).thenReturn(\"stubResult\");",
                "when(client.load(key)).thenThrow(attempt1Failure).thenReturn(\"stubResult\");",
                "when(client.load(key)).thenThrow(attempt1Failure).thenThrow(attempt2Failure);",
                "verify(client, times(1)).load(key);", "verify(client, times(2)).load(key);")) {
            assertTrue(preview, preview.contains(fragment));
            assertTrue(code, code.contains(fragment));
        }
        assertTrue(code, code.contains("assertSame(attempt2Failure, assertThrows(java.io.IOException.class, () -> fixture.fetch(key)))"));
        assertTrue(code, code.contains("assertEquals(\"stubResult\", fixture.fetch(key))"));
        check(code, SOURCE, 3, 0);
        check(code, SOURCE.replace("return client.load(key);", "throw first;"), 1, 2);
        check(code, SOURCE.replace("return client.load(key);",
                "try { return client.load(key); } catch (java.io.IOException last) { throw first; }"), 2, 1);
        check(code, SOURCE.replace("return this.client.load(key);", "client.load(key); return this.client.load(key);"), 2, 1);
    }

    public void testBoundedVoidRetryMustStopAsSoonAsItSucceeds() throws Exception {
        var result = plan(LOOP);
        assertEquals(4, result.getScenarios().size());
        String code = generate(result);
        assertTrue(code, code.contains("doThrow(attempt1Failure).doThrow(attempt2Failure).doNothing().when(queue).send(key);"));
        assertTrue(code, code.contains("verify(queue, times(3)).send(key);"));
        check(code, LOOP, 4, 0);
        check(code, LOOP.replace("send(key); return;", "send(key);"), 2, 2);
        var method = result.getMethodModel();
        assertEquals(2, new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE))).size());
        var oneBased = analyze(LOOP.replace("i = 0; i < 3; i++", "i = 1; i <= 3; ++i").replace("i == 2", "i == 3"));
        assertEquals(4, new TestScenarioPlanner().plan(oneBased).size());
    }

    public void testBackupIsOnlyStubbedWhenReachedAndSameTypeClientsStayDistinct() throws Exception {
        var result = plan(PEERS);
        String code = generate(result);
        assertEquals(3, result.getScenarios().size());
        assertTrue(code, code.contains("new Fixture(primary, backup)"));
        assertTrue(code, code.contains("verify(backup, never()).load(key);"));
        assertEquals(code, 2, code.split("when\\(backup.load", -1).length - 1);
        check(code, PEERS, 3, 0);
        check(code, PEERS.replace("return backup.load(key);", "return primary.load(key);"), 1, 2);
        result.getMockStrategy().getStrategyItems().stream().filter(i -> "backup".equals(i.getSource()))
                .findFirst().orElseThrow().setGenerate(false);
        assertFalse(generate(result).contains("@Test"));
        assertFalse(MockSetupPreview.generationNotes(result).contains("thenThrow("));
    }

    public void testMethodArgumentCannotBeInjectedIntoThePrimaryConstructorSlot() throws Exception {
        String source = """
                class Fixture {
                    private final TokenClient primary;
                    Fixture(TokenClient primary) { this.primary = primary; }
                    String fetch(TokenClient backup, String key) {
                        try { return primary.load(key); }
                        catch (IllegalStateException first) { return backup.load(key); }
                    }
                }
                interface TokenClient { String load(String key); }
                """;
        for (String type : List.of("TokenClient", "BackupClient")) {
            String fixture = source.replace("TokenClient backup", type + " backup")
                    + "interface BackupClient extends TokenClient { String load(String key); }";
            var result = plan(fixture);
            String code = generate(result);
            assertTrue(code, code.contains("private TokenClient primary;"));
            assertFalse(code, code.contains("private " + type + " backup;"));
            String local = type + " backup = mock(" + type + ".class);";
            assertEquals(code, 3, code.split(java.util.regex.Pattern.quote(local), -1).length - 1);
            assertEquals(List.of("TokenClient primary"), result.getMockStrategy().getMockFields());
            check(code, fixture, 3, 0);
        }
    }

    public void testRequireVerifiedCheckedExceptionsAndDoNotReuseEditedInputs() {
        var method = analyze(SERVICE);
        assertTrue(RetryMockPlan.find(method, null).isEmpty());
        var member = new CallableSymbol();
        member.setName("load");
        member.setReturnType("java.lang.String");
        member.setParameterTypes(List.of("java.lang.String"));
        var owner = new TypeSymbol();
        owner.setQualifiedName("Client");
        owner.setMethods(List.of(member));
        var symbols = new ProjectSymbolSnapshot();
        symbols.setTypes(List.of(owner));
        assertTrue(RetryMockPlan.find(method, symbols).isEmpty());
        member.setThrownTypes(List.of("java.io.FileNotFoundException"));
        assertTrue(RetryMockPlan.find(method, symbols).isEmpty());
        member.setThrownTypes(List.of("java.io.IOException"));
        var plan = RetryMockPlan.find(method, symbols).orElseThrow();
        var scenario = plan.scenarios(method, TestStrategySelection.defaults()).get(1);
        assertTrue(plan.match(scenario, d -> true).isPresent());
        assertTrue(plan.match(scenario, d -> false).isEmpty());
        scenario.setEnabled(false);
        assertTrue(plan.match(scenario, d -> true).isEmpty());
        scenario.setEnabled(true);
        scenario.setInputExpressions(List.of("user override"));
        assertTrue(plan.match(scenario, d -> true).isEmpty());
        scenario.setInputExpressions(List.of());
        scenario.setInputValues(Map.of("key", "changed()"));
        assertTrue(plan.match(scenario, d -> true).isEmpty());
        member.setFinalMethod(true);
        assertTrue(RetryMockPlan.find(method, symbols).isEmpty());
        var result = plan(SOURCE);
        var generator = new JUnitMockitoTestGenerator();
        generator.setMockitoAvailable(false);
        String code = generator.generate(result.getMethodModel(), result.getScenarios(), result.getMockStrategy()).getContent();
        assertFalse(code, code.contains("@Test") || code.contains("thenThrow") || code.contains("org.mockito"));
        result.setMethodModel(analyze(SOURCE.replace("first", "renamed")));
        assertFalse(generate(result).contains("@Test"));
    }

    public void testConstructorBindsSupertypeAndSubtypeByPosition() throws Exception {
        String source = PEERS.replace("Client backup", "BackupClient backup")
                + "interface BackupClient extends Client { String load(String key) throws java.io.IOException; }";
        String code = generate(plan(source));
        assertTrue(code, code.contains("new Fixture(primary, backup)"));
        check(code, source, 3, 0);
    }

    public void testGenericTypeParametersStayInsideTheSubjectAndPrivateTypesAreExplained() throws Exception {
        String source = SOURCE.replace("class Fixture {", "class Fixture<Product> {")
                .replace("Client client", "Client<Product> client").replace("interface Client {", "interface Client<T> {");
        var result = plan(source);
        String code = generate(result);
        assertTrue(code, code.contains("private Client client;"));
        assertFalse(code, code.contains("<Product>"));
        check(code, source, 3, 0);
        var privateClient = plan(SERVICE.replace("class Fixture {", "class Fixture { private " + CLIENT));
        var problem = privateClient.getScenarios().get(0);
        assertTrue(problem.isRequiresModelPlanning());
        assertEquals("INACCESSIBLE_DEPENDENCY", problem.getOracleEvidence());
        assertTrue(MockSetupPreview.describe(privateClient).contains("私有成员"));
        assertTrue(MockSetupPreview.generationNotes(privateClient).isEmpty());
        String withheld = generate(privateClient);
        assertFalse(withheld, withheld.contains("Fixture.Client") || withheld.contains("@Mock") || withheld.contains("@Test"));
        assertTrue(withheld, withheld.contains("公开入口"));
    }

    public void testConservativeControlFlowAndTypeChecks() {
        for (String invalid : List.of(SERVICE, SERVICE + CLIENT.replace("throws java.io.IOException", ""),
                SERVICE + CLIENT.replace("IOException", "FileNotFoundException"),
                SERVICE + CLIENT.replace(";", "; String load(Object key);"),
                SOURCE.replace("java.io.IOException", "custom.IOException"),
                LOOP + "class IllegalStateException extends RuntimeException {}",
                SOURCE.replace("return client.load(key);", "return client.load(key.trim());"),
                SOURCE.replace("return client.load(key);", "return client.load(key); } finally { audit();"),
                SOURCE.replace("return this.client", "audit(); return this.client"),
                LOOP.replace("i < 3", "i < 99"), LOOP.replace("i < 3", "i <= 3"),
                LOOP.replace("i++", "i--"), LOOP.replace("throw failure", "throw new IllegalStateException()"),
                LOOP.replace("send(key); return;", "send(key);"), LOOP.replace("i == 2", "i != 2"))) {
            assertTrue(invalid, RetryMockPlan.find(analyze(invalid), null).isEmpty());
        }
        String after = SOURCE.replace("{ return client.load(key); }", "{} return client.load(key);");
        assertTrue(RetryMockPlan.find(analyze(after), null).isPresent());
        String imported = "import java.io.IOException;\n" + SOURCE.replace("java.io.IOException", "IOException");
        assertTrue(RetryMockPlan.find(analyze(imported), null).isPresent());
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "fetch");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static GenerationResult plan(String source) {
        var result = new GenerationResult();
        var method = analyze(source);
        var cases = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        result.setMethodModel(method);
        result.setScenarios(cases);
        result.setMockStrategy(new MockStrategyPlanner().plan(method, cases));
        return result;
    }

    private static String generate(GenerationResult result) {
        return new JUnitMockitoTestGenerator().generate(result.getMethodModel(), result.getScenarios(),
                result.getMockStrategy()).getContent();
    }

    private static void check(String code, String source, int passed, int failed) throws Exception {
        var dir = Files.createTempDirectory("unitmind-retry-");
        try {
            var run = FixtureExecutor.run(code + "\n" + source, dir);
            assertEquals(code + run.evidence(), passed, run.passed());
            assertEquals(run.evidence(), failed, run.failed());
        } finally {
            FileUtil.delete(dir.toFile());
        }
    }
}
