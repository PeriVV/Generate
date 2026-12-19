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

public class VoidDelegationPlanTest extends TestCase {
    private static final String GUARDED = """
            class Fixture {
                private final Access access;
                Fixture(Access access) { this.access = access; }
                void send(NotificationClient notifications, String tenant, String id) {
                    if (id == null) return;
                    if (!this.access.allowed(id)) throw new SecurityException("denied");
                    notifications.push(tenant, id);
                }
            }
            interface Access { boolean allowed(String id); }
            interface NotificationClient { void push(String tenant, String id); }
            """;
    private static final String DIRECT = """
            class Fixture {
                private Sink sink;
                void send(String id) { this.sink.push(id); }
            }
            """;

    public void testEachPathOnlyStubsReachedGuardsAndVerifiesItsOwnCommand() {
        var method = analyze(GUARDED);
        var plan = VoidDelegationPlan.find(method, null).orElseThrow();
        var cases = plan.scenarios(method, TestStrategySelection.defaults());
        assertEquals(3, cases.size());
        for (var scenario : cases) {
            var example = plan.match(scenario, d -> true).orElseThrow();
            boolean forward = "NORMAL".equals(scenario.getType());
            boolean missing = "BOUNDARY".equals(scenario.getType());
            assertFalse(scenario.getInputValues().containsKey("notifications"));
            assertFalse(scenario.getInputValues().get("tenant").equals(scenario.getInputValues().get("id")));
            assertEquals(missing, "null".equals(scenario.getInputValues().get("id")));
            assertEquals(missing ? List.of() : List.of("when(access.allowed(id)).thenReturn(" + forward + ");"), example.stubs());
            assertEquals(forward ? List.of("verify(notifications).push(tenant, id);")
                    : List.of("verify(notifications, never()).push(tenant, id);", "verifyNoMoreInteractions(notifications);"),
                    example.checks());
            assertEquals("EXCEPTION".equals(scenario.getType()) ? "SecurityException" : "", example.exceptionType());
            assertTrue(plan.match(scenario, d -> !d.isMethodParameter()).isEmpty());
            assertEquals(missing, plan.match(scenario, DependencyModel::isMethodParameter).isPresent());
            scenario.setEnabled(false);
            assertTrue(plan.match(scenario, d -> true).isEmpty());
            scenario.setEnabled(true);
            scenario.setInputValues(Map.of("id", "unknown()", "tenant", "null"));
            assertTrue(plan.match(scenario, d -> true).isEmpty());
        }
        for (var strategy : List.of(TestStrategy.BOUNDARY_VALUE, TestStrategy.EXCEPTION_PATHS)) {
            var selection = plan.scenarios(method, new TestStrategySelection(Set.of(strategy)));
            assertEquals(1, selection.size());
            assertEquals(Set.of(strategy), selection.get(0).getStrategies());
        }
    }

    public void testGuardOnlyArgumentAndSharedReceiverDoNotRequireSilenceOnOtherCalls() {
        var method = analyze("""
                class Fixture {
                    static void send(NoticeClient client, String actorId, String message) {
                        if (!client.allowed(actorId)) return;
                        client.push(message);
                    }
                }
                interface NoticeClient { boolean allowed(String id); void push(String message); }
                """);
        var plan = VoidDelegationPlan.find(method, null).orElseThrow();
        var cases = plan.scenarios(method, TestStrategySelection.defaults());
        var rejected = plan.match(cases.get(1), d -> true).orElseThrow();
        assertEquals(List.of("when(client.allowed(actorId)).thenReturn(false);"), rejected.stubs());
        assertEquals(List.of("verify(client, never()).push(message);"), rejected.checks());
        var field = analyze(DIRECT.replace("this.sink.push(id);", "if (id == null) return; this.sink.push(id);")
                + "interface Sink { void push(String id); }");
        var fieldPlan = VoidDelegationPlan.find(field, null).orElseThrow();
        var bypass = fieldPlan.scenarios(field, TestStrategySelection.defaults()).get(1);
        assertEquals(List.of("verify(sink, never()).push(id);"), fieldPlan.match(bypass, d -> true).orElseThrow().checks());
    }

    public void testDirectAndEarlyReturnForwarders() {
        var method = analyze(DIRECT + "interface Sink { void push(String id); }");
        var direct = VoidDelegationPlan.find(method, null).orElseThrow();
        var scenario = direct.scenarios(method, TestStrategySelection.defaults()).get(0);
        var example = direct.match(scenario, d -> true).orElseThrow();
        assertTrue(example.stubs().isEmpty());
        assertEquals(List.of("verify(sink).push(id);"), example.checks());
        var guarded = analyze(GUARDED.replace("if (id == null) return;", "")
                .replace("throw new SecurityException(\"denied\");", "return;"));
        var plan = VoidDelegationPlan.find(guarded, null).orElseThrow();
        var cases = plan.scenarios(guarded, TestStrategySelection.defaults());
        assertEquals(2, cases.size());
        assertTrue(cases.stream().allMatch(s -> "INTERACTION".equals(s.getOracleKind())));
        assertTrue(plan.match(cases.get(1), d -> true).orElseThrow().checks().get(0).contains("never()"));
    }

    public void testUnknownStaticFinalAndAmbiguousCommandsAreNotEvidence() {
        for (String type : List.of(
                "", "interface Sink { String push(String id); }",
                "class Sink { static void push(String id) {} }",
                "class Sink { static void push(String id) {} void push(Object id) {} }",
                "class Sink { final void push(String id) {} }",
                "class Sink { final void push(String id) {} void push(Object id) {} }",
                "class Sink { void push(String id) {} int push(int id) { return id; } }")) {
            var method = analyze(DIRECT + type);
            assertTrue(type, VoidDelegationPlan.find(method, null).isEmpty());
            if (type.contains("static") && !type.contains("Object"))
                assertEquals("STATIC_CALL", method.getCallContexts().get(0).getKind());
            if (type.contains("final") || type.contains("Object")) {
                assertEquals("UNMOCKABLE_CALL", method.getCallContexts().get(0).getKind());
                assertTrue(method.getCallContexts().get(0).getReturnType().isEmpty());
            }
        }
        var command = new CallableSymbol();
        command.setName("push");
        command.setParameterTypes(List.of("java.lang.String"));
        command.setReturnType("void");
        var sink = new TypeSymbol();
        sink.setQualifiedName("Sink");
        sink.setMethods(List.of(command));
        var symbols = new ProjectSymbolSnapshot();
        symbols.setTypes(List.of(sink));
        var method = analyze(DIRECT);
        assertTrue(VoidDelegationPlan.find(method, symbols).isPresent());
        command.setFinalMethod(true);
        assertTrue(VoidDelegationPlan.find(method, symbols).isEmpty());
        command.setFinalMethod(false);
        command.setStaticMethod(true);
        assertTrue(VoidDelegationPlan.find(method, symbols).isEmpty());
    }

    public void testNoVerificationForIncidentalCallsOrUnprovedGuards() {
        for (var source : List.of(
                GUARDED.replace("push(tenant, id)", "push(tenant, id.trim())"),
                GUARDED.replace("notifications.push", "audit(); notifications.push"),
                GUARDED.replace("notifications.push(tenant, id);", "notifications.push(tenant, id); notifications.push(tenant, id);"),
                GUARDED.replace("notifications.push", "if (enabled()) notifications.push"),
                GUARDED.replace("if (id == null) return;", "if (notifications == null) return;"),
                GUARDED.replace("boolean allowed(String id);", ""),
                GUARDED.replace("class Fixture {", "class Fixture { static class SecurityException extends RuntimeException {}"),
                GUARDED.replace("this.access.allowed(id)", "this.access.equals(id)"),
                GUARDED.replace("String id", "Integer id"),
                GUARDED.replace("!this.access.allowed(id)", "id.isEmpty() || !this.access.allowed(id)"),
                GUARDED.replace("\"denied\"", "reason()"))) {
            assertTrue(source, VoidDelegationPlan.find(analyze(source), null).isEmpty());
        }
    }

    public void testGeneratedChecksDetectRemovedNotificationAndNotificationBeforeDenial() throws Exception {
        var method = analyze(GUARDED);
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var mocks = new MockStrategyPlanner().plan(method, scenarios);
        var generator = new JUnitMockitoTestGenerator();
        String code = generator.generate(method, scenarios, mocks).getContent();
        assertTrue(code, code.contains("verify(notifications).push(tenant, id);"));
        assertEquals(code, 2, code.split("when\\(access.allowed", -1).length - 1);
        assertFalse(code, code.contains("verifyNoMoreInteractions(access") || code.contains("verify(access"));
        var original = execute(code, GUARDED);
        assertTrue(code + original.evidence(), original.green());
        assertEquals(3, original.passed());
        var removed = execute(code, GUARDED.replace("notifications.push(tenant, id);", ""));
        assertEquals(removed.evidence(), 1, removed.failed());
        assertEquals(removed.evidence(), 2, removed.passed());
        var wronglySent = execute(code, GUARDED.replace("throw new SecurityException(\"denied\");",
                "{ notifications.push(id, tenant); throw new SecurityException(\"denied\"); }"));
        assertEquals(wronglySent.evidence(), 1, wronglySent.failed());
        assertEquals(wronglySent.evidence(), 2, wronglySent.passed());
        mocks.getStrategyItems().stream().filter(i -> "notifications".equals(i.getSource())).findFirst().orElseThrow().setGenerate(false);
        String disabled = generator.generate(method, scenarios, mocks).getContent();
        assertFalse(disabled, disabled.contains("@Test") || disabled.contains("verify("));
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "send");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static FixtureExecutor.Execution execute(String code, String source) throws Exception {
        var dir = Files.createTempDirectory("unitmind-forward-");
        try {
            return FixtureExecutor.run(code + "\n" + source, dir);
        } finally {
            FileUtil.delete(dir.toFile());
        }
    }
}
