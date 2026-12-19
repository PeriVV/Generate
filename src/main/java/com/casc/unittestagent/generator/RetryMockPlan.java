package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.StringUtils;

import java.util.*;
import java.util.function.Predicate;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Script one failed invocation per attempt. Mockito repeats the final answer, so verify the count as well. */
record RetryMockPlan(List<Path> paths, Map<String, String> inputs, List<DependencyModel> required)
        implements InteractionPlan {
    private static final String PREFIX = "SOURCE_RETRY_";
    private static final Set<String> CHECKED = Set.of("java.io.IOException", "java.io.EOFException",
            "java.net.SocketTimeoutException", "java.util.concurrent.TimeoutException", "java.sql.SQLException");
    private static final Set<String> UNCHECKED = Set.of("java.lang.IllegalStateException",
            "java.lang.IllegalArgumentException", "java.lang.RuntimeException", "java.lang.Exception");
    private record Path(String id, String name, String description, Set<TestStrategy> strategies, MockInteraction example) {}

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence() != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    static Optional<RetryMockPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        if (method == null || method.getDependencies().isEmpty() || method.getReturnType() == null) return Optional.empty();
        String type = method.getReturnType();
        boolean command = "void".equals(type);
        var pattern = RetryPattern.parse(method.getMethodBodyText(), command);
        if (pattern == null || type.contains("<") || type.endsWith("[]")) return Optional.empty();
        String caught = exception(method, symbols, pattern.caught());
        if (caught == null || MockCallSupport.shadowed(method, type)
                && Set.of("String", "Integer", "Long", "Boolean").contains(type)) return Optional.empty();
        if (caught.equals("java.lang.Exception")) caught = "java.lang.IllegalStateException";
        Predicate<String> compatible = actual -> BranchMockPlan.sourceName(method, type)
                .equals(BranchMockPlan.sourceName(method, actual));
        var primary = MockCallSupport.resolve(method, pattern.first(), symbols, compatible);
        var fallback = MockCallSupport.resolve(method, pattern.last(), symbols, compatible);
        if (primary == null || fallback == null || !primary.call().equals(fallback.call())
                || !canThrow(method, symbols, primary, caught)) return Optional.empty();
        boolean peer = primary.dependency() != fallback.dependency();
        var required = peer ? List.of(primary.dependency(), fallback.dependency()) : List.of(primary.dependency());
        if (peer && required.stream().noneMatch(DependencyModel::isMethodParameter)
                && primary.dependency().getFieldType().equals(fallback.dependency().getFieldType())
                && ExplicitMockConstruction.expression(method, required::contains).isEmpty()) return Optional.empty();
        var inputs = new LinkedHashMap<String, String>();
        for (var parameter : method.getParameters()) {
            String name = parameter.getName();
            if (required.stream().anyMatch(d -> d.isMethodParameter() && name.equals(d.getFieldName()))) continue;
            String sample = MockCallSupport.sample(parameter.getType(), inputs.size() + 1);
            if (sample == null || MockCallSupport.shadowed(method, parameter.getType())
                    || pattern.first().getArguments().stream().noneMatch(a -> a.isNameExpr()
                    && a.asNameExpr().getNameAsString().equals(name))) return Optional.empty();
            inputs.put(name, sample);
        }
        var paths = new ArrayList<Path>();
        int count = pattern.attempts();
        boolean escapes = !peer || canThrow(method, symbols, fallback, caught);
        for (int failures = 0; failures < count + (escapes ? 1 : 0); failures++) {
            var path = path(method, symbols, primary, peer ? fallback : null, caught, count, failures);
            if (path == null) return Optional.empty();
            paths.add(path);
        }
        return Optional.of(new RetryMockPlan(List.copyOf(paths), Collections.unmodifiableMap(inputs), required));
    }

    private static Path path(MethodModel method, ProjectSymbolSnapshot symbols, DirectOptionalDelegation primary,
                             DirectOptionalDelegation fallback, String exception, int count, int failures) {
        boolean exhausted = failures == count;
        boolean command = "void".equals(method.getReturnType());
        int calls = exhausted ? count : failures + 1;
        var stubs = new ArrayList<String>();
        var checks = new ArrayList<String>();
        var errors = new ArrayList<String>();
        String subject = JUnitMockitoTestGenerator.availableName(method, StringUtils.lowerCamel(method.getClassName()), null);
        // Distinct references make rethrowing the first error instead of the last observable.
        for (int i = 1; i <= failures; i++) {
            String error = JUnitMockitoTestGenerator.availableName(method, "attempt" + i + "Failure", subject);
            stubs.add(exception + " " + error + " = new " + exception + "(\"attempt " + i + "\");");
            errors.add(error);
        }
        String expected = exhausted ? errors.get(failures - 1) : command ? ""
                : BranchMockPlan.suppliedValue(method.getReturnType(), method, symbols, stubs);
        if (expected == null) return null;
        boolean identity = exhausted || !command && javax.lang.model.SourceVersion.isName(expected);
        if (fallback == null) {
            arrange(primary, command, errors, exhausted ? "" : expected, !exhausted, stubs);
            checks.add(verify(primary, calls));
        } else {
            arrange(primary, command, errors.subList(0, Math.min(1, failures)), expected, failures == 0, stubs);
            if (failures > 0) arrange(fallback, command, errors.subList(1, failures), expected, !exhausted, stubs);
            checks.add(verify(primary, 1));
            checks.add(verify(fallback, calls - 1));
        }
        String title = exhausted ? "连续 " + calls + " 次失败，透传最后一次异常" : failures == 0
                ? "首次成功，立即结束" : fallback == null ? "第 " + calls + " 次尝试成功" : "主依赖失败，备用依赖成功";
        String id = exhausted ? "PropagateLastFailure" : failures == 0 ? "SucceedImmediately"
                : fallback == null ? "SucceedOnAttempt" + calls : "UseFallback";
        String target = method.getMethodName();
        String name = "should" + id + "For" + Character.toUpperCase(target.charAt(0)) + target.substring(1);
        var example = new MockInteraction(stubs, checks, exhausted ? exception : "", expected, identity);
        String proof = PREFIX + id + "_" + CodeFingerprint.sha256(method.getMethodId() + "\n" + method.getMethodBodyText()
                + "\n" + exception + "\n" + example);
        var tags = EnumSet.of(BRANCH_COVERAGE);
        if (failures == 0) tags.add(EQUIVALENCE_PARTITIONING);
        else tags.add(EXCEPTION_PATHS);
        if (calls == count && fallback == null) tags.add(BOUNDARY_VALUE);
        return new Path(proof, name, title, tags, example);
    }

    private static void arrange(DirectOptionalDelegation target, boolean command, List<String> failures,
                                String answer, boolean succeeds, List<String> stubs) {
        String receiver = target.dependency().getFieldName();
        if (command && failures.isEmpty()) return;
        if (command) {
            var chain = new StringJoiner(".");
            for (String failure : failures) chain.add("doThrow(" + failure + ")");
            if (succeeds) chain.add("doNothing()");
            stubs.add(chain + ".when(" + receiver + ")." + target.call() + ";");
        } else {
            var chain = new StringBuilder("when(").append(receiver).append(".").append(target.call()).append(")");
            for (String failure : failures) chain.append(".thenThrow(").append(failure).append(")");
            if (succeeds) chain.append(".thenReturn(").append(answer).append(")");
            stubs.add(chain + ";");
        }
    }

    private static String verify(DirectOptionalDelegation target, int calls) {
        String count = calls == 0 ? "never()" : "times(" + calls + ")";
        return "verify(" + target.dependency().getFieldName() + ", " + count + ")." + target.call() + ";";
    }

    @Override
    public List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        var result = new ArrayList<TestScenario>();
        for (var path : paths) {
            var tags = EnumSet.copyOf(path.strategies);
            tags.retainAll(selection.strategies());
            if (tags.isEmpty()) continue;
            var scenario = new TestScenario();
            scenario.setName(path.name);
            scenario.setMethodNameEn(path.name);
            scenario.setDescription(path.description);
            scenario.setDisplayNameCn(path.description);
            scenario.setInputValues(inputs);
            scenario.setStrategies(tags);
            boolean normal = path.example.exceptionType().isEmpty();
            scenario.setType(normal ? "NORMAL" : "EXCEPTION");
            scenario.setOracleKind(normal ? "INTERACTION" : "EXCEPTION");
            scenario.setOracleEvidence(path.id);
            scenario.setOracleConfidence("HIGH");
            scenario.getExpectedAssertions().add(path.description);
            scenario.getExpectedAssertions().addAll(path.example.checks());
            result.add(scenario);
        }
        return result;
    }

    @Override
    public Optional<MockInteraction> match(TestScenario scenario, Predicate<DependencyModel> enabled) {
        if (!applies(scenario) || !scenario.isEnabled() || scenario.isRequiresModelPlanning()
                || !scenario.getInputValues().equals(inputs) || !scenario.getCoveredBranches().isEmpty()
                || !scenario.getInputExpressions().isEmpty() || !scenario.getTargetConditions().isEmpty() || !required.stream().allMatch(enabled)) return Optional.empty();
        return paths.stream().filter(p -> p.id.equals(scenario.getOracleEvidence())
                && (p.example.exceptionType().isEmpty() ? "NORMAL" : "EXCEPTION").equals(scenario.getType()))
                .map(Path::example).findFirst();
    }

    private static boolean canThrow(MethodModel method, ProjectSymbolSnapshot symbols, DirectOptionalDelegation target,
                                    String type) {
        return !CHECKED.contains(type) || BranchMockPlan.permitsChecked(method, target, symbols, declared -> {
            String name = exception(method, symbols, declared);
            return type.equals(name) || "java.lang.Exception".equals(name)
                    || "java.io.IOException".equals(name) && (type.equals("java.io.EOFException")
                    || type.equals("java.net.SocketTimeoutException"));
        });
    }

    private static String exception(MethodModel method, ProjectSymbolSnapshot symbols, String type) {
        for (String allowed : CHECKED) if (MockCallSupport.jdkType(method, symbols, type, allowed)) return allowed;
        for (String allowed : UNCHECKED) if (MockCallSupport.jdkType(method, symbols, type, allowed)) return allowed;
        return null;
    }
}
