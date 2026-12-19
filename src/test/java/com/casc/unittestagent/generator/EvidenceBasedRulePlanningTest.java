package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.CallContextModel;
import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.evaluation.FixtureExecutor;
import junit.framework.TestCase;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class EvidenceBasedRulePlanningTest extends TestCase {
    public void testExplicitFieldDelegationGeneratesRunnablePresentAndEmptyAssertions() throws Exception {
        String source = """
                class Fixture {
                    private OrderRepository records;
                    Optional<String> lookup(long id) { return (this.records.findById(id)); }
                }
                interface OrderRepository { Optional<String> findById(long id); }
                """;
        var method = new JavaSourceAnalyzer().analyze("import java.util.Optional;\n" + source, "lookup");
        var scenarios = new TestScenarioPlanner().plan(method);
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        assertEquals(List.of("when(records.findById(id)).thenReturn(Optional.empty())"), strategy.getWhenRules());
        var generator = new JUnitMockitoTestGenerator();
        String code = generator.generate(method, scenarios, strategy).getContent();
        assertTrue(code, code.contains("assertSame(expectedValue, result.get())"));
        assertTrue(code, code.contains("assertFalse(result.isPresent())"));
        var root = java.nio.file.Files.createTempDirectory("unitmind-optional-delegation-");
        try {
            var run = FixtureExecutor.run(code + "\n" + source, root);
            assertTrue(code + run.evidence(), run.green());
            assertEquals(2, run.passed());
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(root.toFile());
        }

        generator.setMockitoAvailable(false);
        String unavailable = generator.generate(method, scenarios, strategy).getContent();
        assertFalse(unavailable, unavailable.contains("mock("));
        assertFalse(unavailable, unavailable.contains("assertSame(expectedValue"));
        assertTrue(unavailable, unavailable.contains("无法验证 Optional"));
    }

    public void testOptionalArraysAndGenericCollectionsUseRealPayloadsAndAvoidNameCollisions() throws Exception {
        for (String type : List.of("byte[]", "List<Integer>")) {
            String source = """
                    class Fixture {
                        private Repository repo;
                        Optional<Payload> lookup(long expectedValue, long result, long fixture) {
                            return this.repo.find(expectedValue, result, fixture);
                        }
                    }
                    interface Repository { Optional<Payload> find(long first, long second, long third); }
                    """.replace("Payload", type);
            var method = new JavaSourceAnalyzer().analyze("import java.util.*;\n" + source, "lookup");
            var scenarios = new TestScenarioPlanner().plan(method);
            var strategy = new MockStrategyPlanner().plan(method, scenarios);
            String code = new JUnitMockitoTestGenerator().generate(method, scenarios, strategy).getContent();
            assertTrue(code, code.contains("assertSame(expectedValue2, result2.get())"));
            assertFalse(code, code.contains("mock(byte[].class)"));
            var root = java.nio.file.Files.createTempDirectory("unitmind-optional-values-");
            try {
                var run = FixtureExecutor.run(code + "\n" + source, root);
                assertTrue(code + run.evidence(), run.green());
                assertEquals(2, run.passed());
            } finally {
                com.intellij.openapi.util.io.FileUtil.delete(root.toFile());
            }
        }
    }

    public void testNestedConditionalAndSideEffectingCallsCannotProveOptionalDelegation() {
        for (String body : List.of(
                "if (id > 0) return repo.find(id); return Optional.empty();",
                "Runnable task = () -> { repo.find(id); }; return Optional.empty();",
                "Supplier<Optional<String>> task = () -> { return repo.find(id); }; return Optional.empty();",
                "return repo.find(nextId());",
                "long local = id + 1; return repo.find(local);")) {
            var method = new JavaSourceAnalyzer().analyze("class Subject { Repo repo; Optional<String> get(long id) {"
                    + body + "} }", "get");
            var scenarios = new TestScenarioPlanner().plan(method);
            assertFalse(body, scenarios.stream().anyMatch(s -> "SOURCE_DIRECT_RETURN".equals(s.getOracleEvidence())));
            assertTrue(body, new MockStrategyPlanner().plan(method, scenarios).getWhenRules().isEmpty());
        }
    }

    public void testAmbiguousDependencyOverloadDoesNotInventOptionalStub() {
        var method = new JavaSourceAnalyzer().analyze("""
                class Subject { Repo repo; String get(long id) { return this.repo.find(id); } }
                interface Repo { Optional<String> find(String key); String find(long id); }
                """, "get");
        assertEquals("", method.getCallContexts().get(0).getReturnType());
        var empty = new TestScenario();
        empty.getExpectedAssertions().add("returned value equals Optional.empty()");
        assertTrue(new MockStrategyPlanner().plan(method, List.of(empty)).getWhenRules().isEmpty());
    }

    public void testReferenceParameterWithoutEvidenceDoesNotCreateNullIntent() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    String normalize(String input) { return input.trim(); }
                }
                """, "normalize");

        assertFalse(method.getParameters().get(0).isNullable());
        List<TestScenario> scenarios = new TestScenarioPlanner().plan(method);
        assertFalse(scenarios.stream().anyMatch(scenario -> scenario.getMethodNameEn().contains("Null")));
    }

    public void testThrowingNullGuardCreatesExceptionButNotNullableBoundary() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    String normalize(String input) {
                        if (null == input) throw new IllegalArgumentException();
                        return input.trim();
                    }
                }
                """, "normalize");

        assertFalse(method.getParameters().get(0).isNullable());
        assertEquals("input == null", method.getConstraints().get(0).getExpression());
        assertEquals("input != null", method.getConstraints().get(0).getSafeExpression());
        List<TestScenario> scenarios = new TestScenarioPlanner().plan(method);
        assertEquals(1, scenarios.stream().filter(scenario -> "EXCEPTION".equals(scenario.getType())).count());
        assertFalse(scenarios.stream().anyMatch(scenario -> scenario.getMethodNameEn().contains("HandleNull")));
    }

    public void testHandledNullPathCreatesBoundaryIntent() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    String normalize(String input) {
                        if (input == null) return "";
                        return input.trim();
                    }
                }
                """, "normalize");

        assertTrue(method.getParameters().get(0).isNullable());
        assertTrue(new TestScenarioPlanner().plan(method).stream()
                .anyMatch(scenario -> scenario.getMethodNameEn().contains("HandleNullInput")));
    }

    public void testOptionalIntentRequiresDirectSourceDelegationAndUsesBusinessNeutralNames() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                import java.util.Optional;
                class Subject {
                    private OrderRepository orderRepository;
                    Optional<Order> findOrder(long orderId) { return orderRepository.findById(orderId); }
                }
                interface OrderRepository { Optional<Order> findById(long orderId); }
                class Order { }
                """, "findOrder");

        List<TestScenario> scenarios = new TestScenarioPlanner().plan(method);
        assertTrue(scenarios.stream().anyMatch(scenario ->
                "shouldReturnPresentValueWhenFindOrderDependencyFindsValue".equals(scenario.getMethodNameEn())));
        assertTrue(scenarios.stream().anyMatch(scenario ->
                "shouldReturnEmptyWhenFindOrderDependencyFindsNoValue".equals(scenario.getMethodNameEn())));
        assertFalse(scenarios.stream().anyMatch(scenario -> scenario.getMethodNameEn().contains("Connection")));
        assertFalse(scenarios.stream().anyMatch(scenario -> scenario.getMethodNameEn().contains("OwnerId")));

        MockStrategy strategy = new MockStrategyPlanner().plan(method, scenarios);
        assertTrue(strategy.getVerifyRules().isEmpty());
        assertEquals(List.of("when(orderRepository.findById(orderId)).thenReturn(Optional.empty())"),
                strategy.getWhenRules());
    }

    public void testOptionalReturnAloneDoesNotInventPresentAndEmptyContracts() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                import java.util.Optional;
                class Subject {
                    private OrderRepository orderRepository;
                    Optional<Order> findOrder(long orderId) {
                        return orderRepository.findById(orderId).filter(Order::isActive);
                    }
                }
                interface OrderRepository { Optional<Order> findById(long orderId); }
                class Order { boolean isActive() { return true; } }
                """, "findOrder");

        List<TestScenario> scenarios = new TestScenarioPlanner().plan(method);
        assertTrue(scenarios.stream().anyMatch(scenario -> "NORMAL".equals(scenario.getType())));
        assertFalse(scenarios.stream().anyMatch(scenario -> "SOURCE_DIRECT_RETURN".equals(scenario.getOracleEvidence())));
        assertTrue(new MockStrategyPlanner().plan(method, scenarios).getWhenRules().isEmpty());
    }

    public void testMockReturnTypeComesFromDependencyCallContext() {
        MethodModel method = new MethodModel();
        method.setMethodName("displayName");
        method.setReturnType("String");
        method.setMethodBodyText("{ return repository.findById(id).map(Order::name).orElse(\"\"); }");
        DependencyModel dependency = new DependencyModel();
        dependency.setFieldName("repository");
        dependency.setFieldType("OrderRepository");
        dependency.setCallExpressions(List.of("findById(id)"));
        method.setDependencies(List.of(dependency));
        CallContextModel context = new CallContextModel();
        context.setOwner("repository:OrderRepository");
        context.setMethodName("findById");
        context.setExpression("repository.findById(id)");
        context.setReturnType("Optional<Order>");
        method.setCallContexts(List.of(context));
        TestScenario empty = new TestScenario();
        empty.getExpectedAssertions().add("returned value equals Optional.empty()");

        MockStrategy strategy = new MockStrategyPlanner().plan(method, List.of(empty));
        assertEquals(List.of("when(repository.findById(id)).thenReturn(Optional.empty())"), strategy.getWhenRules());
        assertFalse(strategy.getWhenRules().get(0).contains("connection"));
    }

    public void testMultipleExceptionBranchesReceiveUniqueMethodNames() {
        MethodModel method = new JavaSourceAnalyzer().analyze("""
                class Subject {
                    int divide(int value, int divisor) {
                        if (value < 0) throw new IllegalArgumentException();
                        if (divisor == 0) throw new ArithmeticException();
                        return value / divisor;
                    }
                }
                """, "divide");

        List<TestScenario> exceptions = new TestScenarioPlanner().plan(method).stream()
                .filter(scenario -> "EXCEPTION".equals(scenario.getType()))
                .toList();
        Set<String> names = new HashSet<>();
        exceptions.forEach(scenario -> names.add(scenario.getMethodNameEn()));
        assertEquals(2, exceptions.size());
        assertEquals(2, names.size());
    }
}
