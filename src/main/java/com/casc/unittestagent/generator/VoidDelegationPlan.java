package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;
import java.util.function.Predicate;

import static com.casc.unittestagent.generator.MockCallSupport.*;
import static com.casc.unittestagent.model.TestStrategy.*;

/** One observable void command, optionally preceded by a null check and a permission check. */
record VoidDelegationPlan(List<Path> paths) implements InteractionPlan {
    private static final String PREFIX = "SOURCE_VOID_DELEGATE_";
    private static final Set<String> BOOLEAN = Set.of("boolean", "Boolean", "java.lang.Boolean");
    private record Guard(BranchModel branch, String nullInput, DirectOptionalDelegation permission, boolean stopOnTrue) {}
    private record Path(String id, String description, String type, Map<String, String> inputs, List<String> conditions,
                        Set<TestStrategy> strategies, List<DependencyModel> required, MockInteraction example) {}

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence() != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    static Optional<VoidDelegationPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        if (method == null || !"void".equals(method.getReturnType()) || method.getDependencies().isEmpty()
                || method.getMethodBodyText() == null || method.getBranches().size() > 2) return Optional.empty();
        try {
            var statements = StaticJavaParser.parseBlock(method.getMethodBodyText()).getStatements();
            int last = statements.size() - 1;
            if (last != method.getBranches().size() || !(statements.get(last) instanceof ExpressionStmt command)
                    || !(command.getExpression() instanceof MethodCallExpr call)) return Optional.empty();
            var target = resolve(method, call, symbols, Set.of("void"));
            if (target == null) return Optional.empty();
            var used = new HashSet<String>();
            call.getArguments().stream().filter(Expression::isNameExpr).forEach(arg -> used.add(arg.asNameExpr().getNameAsString()));
            if (used.isEmpty() && !call.getArguments().isEmpty()) return Optional.empty();
            var guards = new ArrayList<Guard>();
            for (int i = 0; i < last; i++) {
                if (!(statements.get(i) instanceof IfStmt condition) || condition.getElseStmt().isPresent()) return Optional.empty();
                var guard = guard(method, method.getBranches().get(i), condition, symbols);
                // A permission check must immediately precede the command. Never prepare it on a null-input exit.
                if (guard == null || (guard.permission == null ? i != 0 : i != last - 1)) return Optional.empty();
                condition.getCondition().findAll(NameExpr.class).forEach(name -> used.add(name.getNameAsString()));
                guards.add(guard);
            }
            var inputs = new LinkedHashMap<String, String>();
            for (var parameter : method.getParameters()) {
                String name = parameter.getName();
                if (receiver(target, name) || guards.stream().anyMatch(g -> receiver(g.permission, name))) continue;
                String literal = sample(parameter.getType(), inputs.size() + 1);
                if (literal == null || !used.contains(name) || shadowed(method, parameter.getType())) return Optional.empty();
                inputs.put(name, literal);
            }
            if (inputs.isEmpty() && !call.getArguments().isEmpty()) return Optional.empty();
            var paths = new ArrayList<Path>();
            boolean isolated = target.dependency().isMethodParameter() && method.getDependencies().stream()
                    .noneMatch(d -> !d.isMethodParameter() && d.getFieldType().equals(target.dependency().getFieldType()))
                    && method.getConstructorBindings().stream().noneMatch(b -> b.type().equals(target.dependency().getFieldType()));
            for (int i = guards.size(); i >= 0; i--) paths.add(path(target, guards, inputs, i, isolated));
            return Optional.of(new VoidDelegationPlan(List.copyOf(paths)));
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    public List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        var result = new ArrayList<TestScenario>();
        for (var path : paths) {
            var tags = EnumSet.copyOf(path.strategies);
            tags.retainAll(selection.strategies());
            if (tags.isEmpty()) continue;
            var scenario = new TestScenario();
            String target = method.getMethodName();
            String name = "should" + path.id + "For" + Character.toUpperCase(target.charAt(0)) + target.substring(1);
            scenario.setName(name);
            scenario.setMethodNameEn(name);
            scenario.setDisplayNameCn(path.description);
            scenario.setDescription(path.description + "。按实际参数验证转发调用。");
            scenario.setType(path.type);
            scenario.setStrategies(tags);
            scenario.setInputValues(path.inputs);
            scenario.setCoveredBranches(path.conditions);
            scenario.setOracleKind(path.example.exceptionType().isEmpty() ? "INTERACTION" : "EXCEPTION");
            scenario.setOracleEvidence(PREFIX + path.id);
            scenario.setOracleConfidence("HIGH");
            scenario.getExpectedAssertions().addAll(path.example.checks());
            result.add(scenario);
        }
        return result;
    }

    public Optional<MockInteraction> match(TestScenario scenario, Predicate<DependencyModel> enabled) {
        if (!applies(scenario) || !scenario.isEnabled() || scenario.isRequiresModelPlanning()) return Optional.empty();
        return paths.stream().filter(path -> (PREFIX + path.id).equals(scenario.getOracleEvidence())
                && path.type.equals(scenario.getType()) && path.inputs.equals(scenario.getInputValues())
                && path.conditions.equals(scenario.getCoveredBranches())
                && path.required.stream().allMatch(d -> enabled.test(d) && !JUnitMockitoTestGenerator.explicitlyNull(d, scenario)))
                .map(Path::example).findFirst();
    }

    private static Path path(DirectOptionalDelegation target, List<Guard> guards, Map<String, String> normal, int stop,
                             boolean isolated) {
        var inputs = new LinkedHashMap<>(normal);
        var required = new LinkedHashSet<DependencyModel>();
        required.add(target.dependency());
        var conditions = new ArrayList<String>();
        var stubs = new ArrayList<String>();
        var tags = EnumSet.of(EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE);
        String id = "Forward", type = "NORMAL", exception = "";
        for (int i = 0; i < guards.size() && i <= stop; i++) {
            var guard = guards.get(i);
            boolean take = i == stop;
            conditions.add(take ? guard.branch.getCondition() : guard.branch.getSafeCondition());
            if (guard.permission != null) {
                var permission = guard.permission;
                if (permission.dependency() == target.dependency()) isolated = false;
                required.add(permission.dependency());
                stubs.add("when(" + permission.dependency().getFieldName() + "." + permission.call()
                        + ").thenReturn(" + (take == guard.stopOnTrue) + ");");
                if (take) id = "SkipOnGuard";
            } else if (take) {
                inputs.put(guard.nullInput, "null");
                id = "SkipOnNull";
                type = "BOUNDARY";
                tags.add(BOUNDARY_VALUE);
            }
            if (take && "throw".equals(guard.branch.getAction())) {
                exception = guard.branch.getExceptionType();
                type = "EXCEPTION";
                tags.add(EXCEPTION_PATHS);
            }
        }
        boolean forward = stop == guards.size();
        String receiver = target.dependency().getFieldName();
        String check = "verify(" + receiver + (forward ? "" : ", never()") + ")." + target.call() + ";";
        // A fresh argument mock has no legitimate calls on this exit, even with a different payload.
        // Never impose this on injected fields or on a receiver used by an earlier permission check.
        List<String> checks = !forward && isolated ? List.of(check, "verifyNoMoreInteractions(" + receiver + ");") : List.of(check);
        String description = (forward ? "" : "当 " + conditions.get(stop) + " 时") + (exception.isEmpty() ? "" : "抛出 " + exception + " 并")
                + (forward ? "转发至 " : "跳过 ") + receiver + "." + target.call();
        return new Path(id, description, type, Map.copyOf(inputs), List.copyOf(conditions), Set.copyOf(tags),
                List.copyOf(required), new MockInteraction(stubs, checks, exception));
    }

    private static Guard guard(MethodModel method, BranchModel branch, IfStmt condition, ProjectSymbolSnapshot symbols) {
        if (!condition.getCondition().toString().equals(branch.getCondition()) || branch.getSafeCondition() == null) return null;
        var exit = condition.getThenStmt();
        if (exit instanceof BlockStmt block && block.getStatements().size() == 1) exit = block.getStatement(0);
        if (exit instanceof ThrowStmt thrown) {
            if (!"throw".equals(branch.getAction()) || !branch.isExceptionTypeResolved()
                    || !(thrown.getExpression() instanceof ObjectCreationExpr error)
                    || error.getScope().isPresent() || error.getAnonymousClassBody().isPresent()
                    || !Set.of("IllegalArgumentException", "IllegalStateException", "SecurityException").contains(branch.getExceptionType())
                    || shadowed(method, branch.getExceptionType())
                    || !error.getType().asString().equals(branch.getExceptionType())
                    || error.getArguments().stream().anyMatch(arg -> !arg.isStringLiteralExpr())) return null;
        } else if (!(exit instanceof ReturnStmt returned) || returned.getExpression().isPresent()
                || !"return".equals(branch.getAction())) return null;
        Expression test = condition.getCondition();
        if (test instanceof BinaryExpr comparison && comparison.getOperator() == BinaryExpr.Operator.EQUALS) {
            var left = comparison.getLeft();
            var right = comparison.getRight();
            var checked = left.isNullLiteralExpr() ? right : right.isNullLiteralExpr() ? left : null;
            if (!(checked instanceof NameExpr input)) return null;
            // A null boxed value might unbox inside verify(...), before Mockito can inspect the invocation.
            String key = input.getNameAsString();
            return method.getParameters().stream().anyMatch(p -> key.equals(p.getName())
                    && Set.of("String", "java.lang.String").contains(p.getType())) ? new Guard(branch, key, null, false) : null;
        }
        boolean positive = true;
        if (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            positive = false;
            test = unary.getExpression();
        }
        if (!(test instanceof MethodCallExpr call)) return null;
        var permission = resolve(method, call, symbols, BOOLEAN);
        return permission == null ? null : new Guard(branch, "", permission, positive);
    }

    private static boolean receiver(DirectOptionalDelegation call, String name) {
        return call != null && call.dependency().isMethodParameter() && call.dependency().getFieldName().equals(name);
    }
}
