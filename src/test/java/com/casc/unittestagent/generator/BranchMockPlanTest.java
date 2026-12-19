package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class BranchMockPlanTest extends TestCase {
    private static final String ACCESS = """
            class Access {
                PermissionService permissions;
                Repo repo;
                int check(String userId) {
                    if (!this.permissions.allowed(userId)) throw new IllegalStateException();
                    if (repo.find(userId) == null) return -1;
                    return 2;
                }
            }
            interface PermissionService { boolean allowed(String userId); }
            interface Repo { String find(String userId); }
            """;
    private static final String ORDER = """
            class Access {
                Repo repo;
                int check(String branchValue1) {
                    if (null == repo.find(branchValue1)) throw new IllegalArgumentException();
                    return 9;
                }
            }
            """;

    private List<TestScenario> branches(MethodModel method) {
        return new TestScenarioPlanner().plan(method, new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
    }

    public void testOnlyReachedCallsAreStubbedAndAllThreeOutcomesReallyRun() throws Exception {
        var method = new JavaSourceAnalyzer().analyze(ACCESS, "check");
        var scenarios = branches(method);
        assertEquals(List.of("EXCEPTION", "NORMAL", "NORMAL"), scenarios.stream().map(TestScenario::getType).toList());
        var planner = BranchMockPlan.prepare(method);
        var plans = scenarios.stream().map(s -> planner.plan(s, Map.of(), d -> true, null)).toList();
        assertEquals(List.of("when(permissions.allowed(userId)).thenReturn(false);"), plans.get(0).stubs());
        assertEquals(List.of("when(permissions.allowed(userId)).thenReturn(true);",
                "when(repo.find(userId)).thenReturn(null);"), plans.get(1).stubs());
        assertEquals(List.of("when(permissions.allowed(userId)).thenReturn(true);",
                "when(repo.find(userId)).thenReturn(\"value\");"), plans.get(2).stubs());
        assertEquals(Optional.of("(int) (-1)"), plans.get(1).expected());
        assertEquals(Optional.of("(int) (2)"), plans.get(2).expected());
        String code = generateAndRun(method, scenarios, ACCESS, null);
        assertTrue(code, code.contains("assertThrows(IllegalStateException.class"));
        assertTrue(code, code.contains("assertEquals((int) (-1), result)"));
        assertTrue(code, code.contains("assertEquals((int) (2), result)"));
        assertFalse(code, code.contains("verify(") || code.contains("lenient(") || code.contains("any("));
    }

    public void testDomainResultCreatedBeforeStubbingDoesNotShadowParameter() throws Exception {
        var method = new JavaSourceAnalyzer().analyze(ORDER, "check");
        var symbols = repoReturning("Order");
        var order = new TypeSymbol();
        order.setQualifiedName("Order");
        symbols.getTypes().add(order);
        var scenarios = branches(method);
        String code = generateAndRun(method, scenarios, ORDER + """
                interface Repo { Order find(String id); }
                class Order {}
                """, symbols);
        assertTrue(code, code.contains("Order branchValue2 = mock(Order.class);"));
        assertTrue(code, code.contains("when(repo.find(branchValue1)).thenReturn(branchValue2);"));
        assertFalse(code, code.contains("thenReturn(mock("));
        var planner = BranchMockPlan.prepare(method);
        order.setFinalType(true);
        assertTrue(planner.plan(scenarios.get(1), Map.of(), d -> true, symbols).stubs().isEmpty());
        order.setFinalType(false);
        order.setSealedType(true);
        assertTrue(planner.plan(scenarios.get(1), Map.of(), d -> true, symbols).stubs().isEmpty());
        assertTrue(planner.plan(scenarios.get(1), Map.of(), d -> true, null).stubs().isEmpty());
    }

    public void testLocalDomainLookupPreservesIdentityAndOnlyRunsAfterPermissionGuard() throws Exception {
        String source = """
                class Access {
                    PermissionService permissions;
                    Repo repo;
                    Order check(String id) {
                        if (!permissions.allowed(id)) throw new IllegalStateException();
                        final Order row = this.repo.find(id);
                        if (row == null) { throw new IllegalArgumentException(id); }
                        return (row);
                    }
                }
                interface PermissionService { boolean allowed(String id); }
                interface Repo { Order find(String id); }
                class Order {}
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var symbols = repoReturning("Order");
        var order = new TypeSymbol();
        order.setQualifiedName("Order");
        symbols.getTypes().add(order);
        var scenarios = branches(method);
        assertEquals(List.of("EXCEPTION", "EXCEPTION", "NORMAL"), scenarios.stream().map(TestScenario::getType).toList());
        var planner = BranchMockPlan.prepare(method);
        var denied = planner.plan(scenarios.get(0), Map.of(), d -> true, symbols);
        assertEquals(List.of("when(permissions.allowed(id)).thenReturn(false);"), denied.stubs());
        var missing = planner.plan(scenarios.get(1), Map.of(), d -> true, symbols);
        assertEquals(List.of("when(permissions.allowed(id)).thenReturn(true);",
                "when(repo.find(id)).thenReturn(null);"), missing.stubs());
        var found = planner.plan(scenarios.get(2), Map.of(), d -> true, symbols);
        assertTrue(found.expectSame());
        assertEquals(Optional.of("branchValue1"), found.expected());
        assertTrue(planner.plan(scenarios.get(2), Map.of(), d -> !"repo".equals(d.getFieldName()), symbols).stubs().isEmpty());
        String code = generateAndRun(method, scenarios, source, symbols);
        assertTrue(code, code.contains("assertSame(branchValue1, result)"));
        assertFalse(code, code.contains("return row") || code.contains("when(row"));
    }

    public void testLocalTextLookupUsesTheSameSingleQueryForHitAndMiss() throws Exception {
        String source = """
                class Access {
                    Repo repo;
                    String check(String id) {
                        String row = repo.find(id);
                        if (null != row) return row;
                        return "missing";
                    }
                }
                interface Repo { String find(String id); }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var scenarios = branches(method);
        assertEquals(2, scenarios.size());
        String code = generateAndRun(method, scenarios, source, null);
        assertTrue(code, code.contains("when(repo.find(id)).thenReturn(\"value\");"));
        assertTrue(code, code.contains("when(repo.find(id)).thenReturn(null);"));
        assertTrue(code, code.contains("assertEquals(\"value\", result)"));
        assertTrue(code, code.contains("assertEquals(\"missing\", result)"));
    }

    public void testLocalBooleanGuardUsesActualParametersAndRespectsDisabledMock() throws Exception {
        String source = """
                class Access {
                    PermissionService policy;
                    boolean check(String id) {
                        boolean allowed = policy.allowed(id, "read");
                        if (!allowed) throw new IllegalArgumentException();
                        return allowed;
                    }
                }
                interface PermissionService { boolean allowed(String id, String operation); }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults()).stream()
                .filter(s -> !s.getType().endsWith("_REASON")).toList();
        assertEquals(2, scenarios.size());
        String code = generateAndRun(method, scenarios, source, null);
        assertTrue(code, code.contains("when(policy.allowed(id, \"read\")).thenReturn(true);"));
        assertTrue(code, code.contains("when(policy.allowed(id, \"read\")).thenReturn(false);"));
        assertTrue(code, code.contains("assertEquals(true, result)"));
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        strategy.getStrategyItems().forEach(item -> item.setGenerate(false));
        String disabled = new JUnitMockitoTestGenerator().generate(method, scenarios, strategy).getContent();
        assertFalse(disabled, disabled.contains("when(") || disabled.contains("assertThrows(") || disabled.contains("assertDoesNotThrow("));
    }

    public void testLocalQueryRequiresExactTypeWhenOverloadedOrWidened() {
        String source = """
                class Access {
                    Repo repo;
                    String check(String id) {
                        String row = repo.find(id);
                        if (row == null) return "missing";
                        return row;
                    }
                }
                interface Repo { String find(String id); Long find(int id); }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var scenarios = branches(method);
        var planner = BranchMockPlan.prepare(method);
        for (var scenario : scenarios) assertTrue(planner.plan(scenario, Map.of(), d -> true, null).stubs().isEmpty());
        var symbols = repoReturning("String");
        var extra = new CallableSymbol();
        extra.setName("find");
        extra.setParameterTypes(List.of("int"));
        extra.setId("Repo#find(int)");
        extra.setReturnType("java.lang.Long");
        symbols.getTypes().get(0).getMethods().add(extra);
        assertTrue(planner.plan(scenarios.get(1), Map.of(), d -> true, symbols).stubs().isEmpty());
        symbols.getResolvedCalls().add("repo.find(id) -> Repo#find(java.lang.String)");
        assertEquals(List.of("when(repo.find(id)).thenReturn(\"value\");"),
                planner.plan(scenarios.get(1), Map.of(), d -> true, symbols).stubs());
        var widened = new JavaSourceAnalyzer().analyze(source.replace("String row", "Object row")
                .replace("String check", "Object check"), "check");
        assertTrue(BranchMockPlan.plan(widened, branches(widened).get(1), Map.of(), d -> true, symbols).stubs().isEmpty());
    }

    public void testLocalQueryRejectsShadowingEscapesMutationAndNestedQueries() {
        for (String body : List.of(
                "String row = repo.find(id); if (this.row == null) return null; return row;",
                "String row = repo.find(id); if (row == null) return null; return this.row;",
                "String row = repo.find(id); if (row == null) return null; return convert(row);",
                "String row = repo.find(id); if (row == null) throw new IllegalStateException(row); return row;",
                "String row = repo.find(id); row = id; if (row == null) return null; return row;",
                "String row = repo.find(id); if (row == null) return null; store(row); return row;",
                "String row = repo.find(id); if (row == null) return null; return repo.find(id);",
                "String row = repo.find(id.trim()); if (row == null) return null; return row;",
                "String row = repo.find(id); if (id == null) return null; return row;",
                "java.util.Optional<String> row = other.lookup(id); if (row == null) return null; return row;")) {
            var method = new JavaSourceAnalyzer().analyze("class Access { Repo repo; Other other; String row; "
                    + "Object check(String id) {" + body + "} }", "check");
            assertTrue(body, BranchMockPlan.guards(method).isEmpty());
        }
    }

    public void testOverloadsRequireConsistentEvidenceOrAnExactResolvedCall() {
        var method = new JavaSourceAnalyzer().analyze(ORDER, "check");
        var symbols = repoReturning("java.lang.String");
        var extra = new CallableSymbol();
        extra.setName("find");
        extra.setParameterTypes(List.of("java.lang.Object"));
        extra.setId("Repo#find(java.lang.Object)");
        extra.setReturnType("java.lang.Long");
        symbols.getTypes().get(0).getMethods().add(extra);
        var scenario = branches(method).get(1);
        var planner = BranchMockPlan.prepare(method);
        assertTrue(planner.plan(scenario, Map.of(), d -> true, symbols).stubs().isEmpty());
        symbols.getResolvedCalls().add("repo.find(branchValue1) -> " + extra.getId());
        assertEquals(List.of("when(repo.find(branchValue1)).thenReturn(1L);"),
                planner.plan(scenario, Map.of(), d -> true, symbols).stubs());
        extra.setStaticMethod(true);
        assertTrue(planner.plan(scenario, Map.of(), d -> true, symbols).stubs().isEmpty());
        assertTrue(BranchMockPlan.returnType(method, method.getDependencies().get(0), "find(branchValue1)", symbols).isEmpty());
    }

    public void testUnrelatedReceiverCannotSupplyAnAnswerEvenWhenCallTextMatches() {
        var method = new JavaSourceAnalyzer().analyze("package site; import data.Repo; " + ORDER, "check");
        var symbols = repoReturning("java.lang.String");
        var unrelated = symbols.getTypes().get(0);
        unrelated.setQualifiedName("other.Repo");
        var planner = BranchMockPlan.prepare(method);
        var scenario = branches(method).get(1);
        assertTrue(planner.plan(scenario, Map.of(), d -> true, symbols).stubs().isEmpty());
        unrelated.getMethods().get(0).setId("other.Repo#find(java.lang.String)");
        symbols.getResolvedCalls().add("repo.find(branchValue1) -> other.Repo#find(java.lang.String)");
        assertTrue(planner.plan(scenario, Map.of(), d -> true, symbols).stubs().isEmpty());
        unrelated.setQualifiedName("data.Repo");
        unrelated.getMethods().get(0).setId("data.Repo#find(java.lang.String)");
        symbols.getResolvedCalls().clear();
        assertEquals(List.of("when(repo.find(branchValue1)).thenReturn(\"value\");"),
                planner.plan(scenario, Map.of(), d -> true, symbols).stubs());
    }

    public void testLocalDeclarationAndQualifiedProjectSignatureAgreeForOptionalPayload() {
        var method = new JavaSourceAnalyzer().analyze("package site; import java.util.Optional; "
                + ORDER + "interface Repo { Optional<Order> find(String id); } class Order {}", "check");
        var symbols = repoReturning("java.util.Optional<site.Order>");
        symbols.getTypes().get(0).setQualifiedName("site.Repo");
        var repo = method.getDependencies().get(0);
        assertEquals(Optional.of("java.util.Optional<site.Order>"),
                BranchMockPlan.returnType(method, repo, "find(branchValue1)", symbols));
        symbols.getTypes().get(0).getMethods().get(0).setReturnType("java.util.Optional<other.Order>");
        assertTrue(BranchMockPlan.returnType(method, repo, "find(branchValue1)", symbols).isEmpty());
    }

    public void testParameterMockAndBaselineStrategiesShareGoalsWithoutDuplicateTests() {
        var method = new JavaSourceAnalyzer().analyze("""
                class Access {
                    static int check(PermissionService permissions, String id) {
                        if (false == permissions.allowed(id, "read")) throw new IllegalStateException();
                        return 1;
                    }
                }
                """, "check");
        var scenarios = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults()).stream()
                .filter(s -> "NORMAL".equals(s.getType()) || "EXCEPTION".equals(s.getType())).toList();
        assertEquals(2, scenarios.size());
        for (var scenario : scenarios) {
            assertTrue(scenario.getStrategies().contains(TestStrategy.BRANCH_COVERAGE));
            boolean success = scenario.getType().equals("NORMAL");
            var plan = BranchMockPlan.plan(method, scenario, Map.of(), DependencyModel::isMethodParameter, null);
            assertEquals(List.of("when(permissions.allowed(id, \"read\")).thenReturn(" + success + ");"), plan.stubs());
            assertTrue(BranchMockPlan.plan(method, scenario, Map.of(), d -> false, null).stubs().isEmpty());
            scenario.setInputValues(Map.of("permissions", "null"));
            assertTrue(BranchMockPlan.plan(method, scenario, Map.of(), d -> true, null).stubs().isEmpty());
        }
    }

    public void testNoStubsForUnreachableOrUnmappedCalls() {
        for (String body : List.of(
                "if (skip) return 0; if (!permissions.allowed(id)) return -1;",
                "if (skip && !permissions.allowed(id)) return -1;",
                "if (!permissions.allowed(id.trim())) return -1;",
                "if (permissions.equals(id)) return -1;",
                "if (!permissions.current().allowed(id)) return -1;",
                "id = id.trim(); if (!permissions.allowed(id)) return -1;",
                "if (!permissions.allowed(id)) return -1; if (permissions.allowed(id)) return 2;",
                "if (skip) { if (!permissions.allowed(id)) return -1; }")) {
            var method = new JavaSourceAnalyzer().analyze("class Access { PermissionService permissions; "
                    + "int check(String id, boolean skip) {" + body + "return 1;} }", "check");
            assertTrue(body, BranchMockPlan.guards(method).isEmpty());
            var normal = new TestScenario();
            normal.setType("NORMAL");
            assertTrue(body, BranchMockPlan.plan(method, normal, Map.of(), d -> true, null).stubs().isEmpty());
        }
        var method = new JavaSourceAnalyzer().analyze(ACCESS, "check");
        method.getDependencies().forEach(d -> d.setInternallyOwned(true));
        assertTrue(BranchMockPlan.guards(method).isEmpty());
    }

    private ProjectSymbolSnapshot repoReturning(String type) {
        var symbols = new ProjectSymbolSnapshot();
        var repo = new TypeSymbol();
        repo.setQualifiedName("Repo");
        var find = new CallableSymbol();
        find.setId("Repo#find(java.lang.String)");
        find.setName("find");
        find.setParameterTypes(List.of("java.lang.String"));
        find.setReturnType(type);
        repo.getMethods().add(find);
        symbols.getTypes().add(repo);
        return symbols;
    }

    public void testTerminalQueryIsStubbedOnlyAfterAReachedPermissionCheck() throws Exception {
        String source = """
                class Access {
                    PermissionService permissions;
                    Repo repo;
                    String check(String id) {
                        if (!permissions.allowed(id)) return "denied";
                        return this.repo.find(id);
                    }
                }
                interface PermissionService { boolean allowed(String id); }
                interface Repo { String find(String id); }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var cases = branches(method);
        assertEquals(2, cases.size());
        var planner = BranchMockPlan.prepare(method);
        assertEquals(List.of("when(permissions.allowed(id)).thenReturn(false);"),
                planner.plan(cases.get(0), Map.of(), d -> true, null).stubs());
        assertEquals(List.of("when(permissions.allowed(id)).thenReturn(true);", "when(repo.find(id)).thenReturn(\"stubResult\");"),
                planner.plan(cases.get(1), Map.of(), d -> true, null).stubs());
        String code = generateAndRun(method, cases, source, null);
        assertTrue(code, code.contains("assertEquals(\"stubResult\", result)"));
        assertTrue(code, code.contains("assertEquals(\"denied\", result)"));
    }

    public void testDirectPrimitiveDelegationUsesActualInputAndRejectsUnknownSignatures() throws Exception {
        String source = """
                class Access {
                    Repo repo;
                    int check(String id) { return repo.count(id); }
                }
                interface Repo { int count(String id); }
                """;
        var method = new JavaSourceAnalyzer().analyze(source, "check");
        var scenario = new TestScenario();
        scenario.setType("NORMAL");
        scenario.setMethodNameEn("checkCount");
        scenario.setInputValues(Map.of("id", "\"known\""));
        var cases = List.of(scenario);
        String code = generateAndRun(method, cases, source, null);
        assertTrue(code, code.contains("when(repo.count(id)).thenReturn(37);"));
        assertTrue(code, code.contains("assertEquals(37, result)"));
        assertTrue(BranchMockPlan.plan(method, scenario, Map.of(), d -> false, null).stubs().isEmpty());
        for (String other : List.of(source.substring(0, source.indexOf("interface Repo")),
                source.replace("repo.count(id)", "repo.count(id.trim())"),
                source.replace("repo.count(id)", "repo.count(id) + 1"),
                source.replace("int check", "long check"))) {
            var unsupported = new JavaSourceAnalyzer().analyze(other, "check");
            assertTrue(other, BranchMockPlan.plan(unsupported, scenario, Map.of(), d -> true, null).stubs().isEmpty());
        }
    }

    private String generateAndRun(MethodModel method, List<TestScenario> scenarios, String source,
                                  ProjectSymbolSnapshot symbols) throws Exception {
        var strategy = new MockStrategyPlanner().plan(method, scenarios);
        String code = new JUnitMockitoTestGenerator().generate(method, scenarios, strategy, symbols).getContent();
        var result = FixtureExecutor.run(code.replace("AccessTest", "FixtureTest") + "\n" + source,
                Files.createTempDirectory("unitmind-branch-mock-"));
        assertTrue(code + result.evidence(), result.green());
        assertEquals(code, scenarios.size(), result.found());
        return code;
    }
}
