package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.ConstraintExtractor;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import java.math.BigInteger;
import java.util.*;
import java.util.stream.Stream;

/** Bounded technique planning. Unsupported conditions are notes, never fabricated coverage claims. */
public final class StrategyScenarioPlanner {
    public static final int MAX_SCENARIOS = 24;
    private static final Set<String> STRINGS = Set.of("String", "java.lang.String");
    private static final List<String> STRING_INPUTS = List.of("\"text\"", "\" \"", "\"\"");
    private final ConstraintExtractor constraints = new ConstraintExtractor();
    public List<TestScenario> plan(MethodModel method, TestStrategySelection selection, List<TestScenario> baseline) {
        var candidates = new ArrayList<TestScenario>();
        for (var scenario : baseline) {
            var tags = EnumSet.noneOf(TestStrategy.class); String type = scenario.getType();
            if (type.equals("NORMAL_BRANCH_PATH")) {
                if (selection.includes(TestStrategy.BRANCH_COVERAGE)) tags.add(TestStrategy.BRANCH_COVERAGE);
            } else if (type.startsWith("NORMAL") && selection.includes(TestStrategy.EQUIVALENCE_PARTITIONING)) {
                tags.add(TestStrategy.EQUIVALENCE_PARTITIONING);
            }
            if (type.startsWith("BOUNDARY") && selection.includes(TestStrategy.BOUNDARY_VALUE)) tags.add(TestStrategy.BOUNDARY_VALUE);
            if (type.startsWith("EXCEPTION")) {
                if (selection.includes(TestStrategy.EXCEPTION_PATHS)) tags.add(TestStrategy.EXCEPTION_PATHS);
                if (type.equals("EXCEPTION") && selection.includes(TestStrategy.EQUIVALENCE_PARTITIONING)) tags.add(TestStrategy.EQUIVALENCE_PARTITIONING);
            }
            if (selection.includes(TestStrategy.BRANCH_COVERAGE)
                    && (DelimitedTextPlan.applies(scenario) || OptionalLookup.applies(scenario)))
                tags.add(TestStrategy.BRANCH_COVERAGE);
            if (!tags.isEmpty()) {
                scenario.setStrategies(tags);
                alignGuardInputs(method, scenario);
                candidates.add(scenario);
            }
        }
        if (selection.includes(TestStrategy.BOUNDARY_VALUE)) boundaries(method, candidates);
        // A lookup already plans both outcomes and any null-key exit. A generic copy of
        // the same branch would call the real method without its scenario-specific stub.
        if (selection.includes(TestStrategy.BRANCH_COVERAGE) && baseline.stream().noneMatch(OptionalLookup::applies))
            branches(method, candidates);
        var result = new ArrayList<TestScenario>(); var seen = new HashMap<String, TestScenario>(); int executable = 0, omitted = 0;
        for (var scenario : candidates) {
            String key = scenario.getType() + scenario.getCoveredBranches() + new TreeMap<>(scenario.getInputValues()) + scenario.getTargetConditions()
                    + (scenario.getType().endsWith("_REASON") ? scenario.getDescription() : "");
            var existing = seen.putIfAbsent(key, scenario);
            if (existing != null) {
                var tags = EnumSet.noneOf(TestStrategy.class);
                tags.addAll(existing.getStrategies());
                tags.addAll(scenario.getStrategies());
                existing.setStrategies(tags);
                continue;
            }
            if (!scenario.getType().endsWith("_REASON") && executable++ >= MAX_SCENARIOS) { omitted++; continue; }
            result.add(scenario);
        }
        if (omitted > 0) result.add(note(selection.strategies(), "LIMIT_REASON", "已保留 " + MAX_SCENARIOS + " 个场景，另有 " + omitted + " 个候选需分批补充。"));
        return result;
    }

    /** Solve baseline guards together too. Replaying each condition in isolation can undo an earlier one. */
    private void alignGuardInputs(MethodModel method, TestScenario scenario) {
        if (scenario.isRequiresModelPlanning() || !scenario.getInputValues().isEmpty()
                || !scenario.getTargetConditions().isEmpty()) return;
        var guards = new ArrayList<String>();
        if ("EXCEPTION".equals(scenario.getType())) {
            guards.addAll(scenario.getInputExpressions());
            guards.addAll(scenario.getCoveredBranches());
        } else if ("NORMAL".equals(scenario.getType()) && scenario.getCoveredBranches().isEmpty()) {
            for (var branch : method.getBranches()) {
                if ("throw".equals(branch.getAction())) guards.add(branch.getSafeCondition());
            }
        }
        if (guards.isEmpty() || guards.stream().anyMatch(Objects::isNull)) return;
        for (var path : conjunction(method, guards)) {
            var inputs = solvePath(method, path);
            if (inputs.isPresent()) {
                scenario.setInputValues(inputs.get());
                scenario.setTargetConditions(path);
                return;
            }
        }
    }

    private void boundaries(MethodModel method, List<TestScenario> output) {
        int index = 0;
        for (var branch : method.getBranches()) {
            try {
                if (!(normalizeComparison(StaticJavaParser.parseExpression(branch.getCondition())) instanceof BinaryExpr binary)
                        || !comparison(binary.getOperator()) || !(binary.getLeft() instanceof NameExpr name)) continue;
                var parameter = method.getParameters().stream().filter(p -> p.getName().equals(name.getNameAsString())).findFirst().orElse(null);
                if (parameter == null || !Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long").contains(parameter.getType())) continue;
                String raw = binary.getRight().toString().replace("_", "").replaceAll("[lL]$", "");
                if (!raw.matches("-?\\d+")) continue;
                var threshold = new BigInteger(raw);
                for (int delta : new int[]{-1, 0, 1}) {
                    var value = threshold.add(BigInteger.valueOf(delta)); if (!inRange(parameter.getType(), value)) continue;
                    if (!meetsMinimum(method, parameter.getName(), value)) continue;
                    BranchModel expected = matchingThrow(method, parameter.getName(), value);
                    var scenario = scenario(method, "Boundary" + ++index, expected == null ? "BOUNDARY" : "EXCEPTION",
                            parameter.getName() + "=" + value + "（阈值 " + threshold + " 的" + (delta < 0 ? "下方" : delta > 0 ? "上方" : "临界点") + "）", TestStrategy.BOUNDARY_VALUE);
                    scenario.setInputValues(Map.of(parameter.getName(), value + (parameter.getType().equalsIgnoreCase("long") ? "L" : "")));
                    if (expected != null) {
                        scenario.setCoveredBranches(List.of(expected.getCondition())); scenario.setTargetConditions(expected.getPreconditions());
                        exceptionOracle(scenario);
                    } else scenario.setTargetConditions(branch.getPreconditions());
                    output.add(scenario);
                }
            } catch (RuntimeException unsupported) { /* Symbolic or compound conditions require user evidence. */ }
        }
    }

    private boolean meetsMinimum(MethodModel method, String parameter, BigInteger value) {
        return method.getExecutionPaths().parameterMinimums().stream()
                .filter(bound -> bound.parameterName().equals(parameter))
                .allMatch(bound -> value.compareTo(BigInteger.valueOf(bound.minimum())) >= 0);
    }

    private BranchModel matchingThrow(MethodModel method, String parameter, BigInteger value) {
        for (var branch : method.getBranches()) {
            if (!"throw".equals(branch.getAction())) continue;
            try {
                if (normalizeComparison(StaticJavaParser.parseExpression(branch.getCondition())) instanceof BinaryExpr b
                        && b.getLeft().toString().equals(parameter) && comparison(b.getOperator())) {
                    var threshold = new BigInteger(b.getRight().toString().replace("_", "").replaceAll("[lL]$", ""));
                    if (evaluate(b.getOperator(), value.compareTo(threshold))) return branch;
                }
            } catch (RuntimeException unsupported) { }
        }
        return null;
    }

    private void branches(MethodModel method, List<TestScenario> output) {
        if (method.getBranches().isEmpty()) {
            if (output.stream().noneMatch(scenario -> "NORMAL_BRANCH_PATH".equals(scenario.getType()))) {
                output.add(note(Set.of(TestStrategy.BRANCH_COVERAGE), "BRANCH_REASON", "未识别到条件分支，分支策略不适用。"));
            }
            return;
        }
        int index = 0;
        var concreteNormalPaths = new HashMap<Map<String, String>, TestScenario>();
        var mockGuards = BranchMockPlan.guards(method);
        for (var branch : method.getBranches()) {
            if (mockGuards.contains(branch)) {
                addMockBranch(method, branch, true, ++index, output);
                // The next early exit already exercises the false edge of each preceding guard.
                if (branch == mockGuards.get(mockGuards.size() - 1)) addMockBranch(method, branch, false, ++index, output);
                continue;
            }
            var positivePaths = witnesses(method, branch.getCondition());
            var negativePaths = witnesses(method, branch.getSafeCondition());
            var prerequisites = conjunction(method, branch.getPreconditions());
            if (positivePaths.isEmpty() || negativePaths.isEmpty() || prerequisites.isEmpty()) {
                output.add(note(Set.of(TestStrategy.BRANCH_COVERAGE), "BRANCH_REASON", "分支 L" + branch.getSourceStartLine() + " 暂不能静态求解，请补充场景：" + branch.getCondition()));
                var exploration=scenario(method,"ExploreBranch"+(++index),"throw".equals(branch.getAction())?"EXCEPTION":"NORMAL",
                        "探索分支 L"+branch.getSourceStartLine()+"："+branch.getCondition()+"；根据源码构造可达输入，并在适用时分别验证条件成立与不成立。需要运行和覆盖率证明，不得凭测试名宣称覆盖。",TestStrategy.BRANCH_COVERAGE);
                exploration.setRequiresModelPlanning(true); exploration.setTargetConditions(branch.getPreconditions()); exploration.setCoveredBranches(List.of(branch.getCondition()));
                output.add(exploration); continue;
            }
            for (boolean positive : new boolean[]{true, false}) {
                // Switch labels describe a single dispatch target, with no opposite outcome in this model.
                if (!positive && branch.getCondition().equals(branch.getSafeCondition())) continue;
                String condition = positive ? branch.getCondition() : branch.getSafeCondition();
                boolean exception = positive && "throw".equals(branch.getAction());
                var prefixes = prerequisites;
                // A return/throw ends this path before later guards. Other normal scenarios
                // should also avoid throwing after they pass through the target decision.
                if (!(positive && (exception || "return".equals(branch.getAction())))) {
                    for (var guard : method.getBranches()) {
                        if (guard == branch || !"throw".equals(guard.getAction())
                                || guard.getCondition().equals(guard.getSafeCondition())
                                || branch.getPreconditions().contains(guard.getSafeCondition())) continue;
                        var safe = witnesses(method, guard.getSafeCondition());
                        if (!safe.isEmpty()) prefixes = combine(prefixes, safe);
                    }
                }
                boolean planned = false;
                for (var trace : positive ? positivePaths : negativePaths) {
                    for (var prefix : prefixes) {
                        var path = new ArrayList<>(prefix);
                        path.addAll(trace);
                        var inputs = solvePath(method, path);
                        if (inputs.isEmpty()) continue;
                        planned = true;
                        // A later decision can extend the very same concrete input from an earlier guard.
                        // Keep the full trace once. Partial assignments may still differ at generation time.
                        boolean complete = !exception && inputs.get().size() == method.getParameters().size();
                        if (complete && extendTrace(concreteNormalPaths.get(inputs.get()), condition, path)) break;
                        var scenario = scenario(method, "Branch" + ++index, exception ? "EXCEPTION" : "NORMAL",
                                "条件" + (positive ? "成立" : "不成立") + "：" + branch.getCondition(), TestStrategy.BRANCH_COVERAGE);
                        scenario.setTargetConditions(path); scenario.setCoveredBranches(List.of(condition));
                        scenario.setInputValues(inputs.get());
                        if (exception) exceptionOracle(scenario);
                        if (complete) concreteNormalPaths.put(inputs.get(), scenario);
                        output.add(scenario);
                        break;
                    }
                }
                if (!planned) output.add(note(Set.of(TestStrategy.BRANCH_COVERAGE), "BRANCH_REASON",
                        "路径条件无可用输入，请检查可达性：" + condition));
            }
        }
    }

    private void addMockBranch(MethodModel method, BranchModel branch, boolean take, int index, List<TestScenario> output) {
        boolean throwing = take && "throw".equals(branch.getAction());
        String goal = take ? branch.getCondition() : branch.getSafeCondition();
        String type = throwing ? "EXCEPTION" : "NORMAL";
        for (var existing : output) {
            if (!type.equals(existing.getType()) || existing.isRequiresModelPlanning()
                    || !existing.getTargetConditions().isEmpty() || !existing.getInputValues().isEmpty()) continue;
            if (throwing ? !existing.getCoveredBranches().equals(List.of(goal))
                    : take || !existing.getCoveredBranches().isEmpty()) continue;
            var strategies = EnumSet.of(TestStrategy.BRANCH_COVERAGE);
            strategies.addAll(existing.getStrategies());
            existing.setStrategies(strategies);
            existing.setCoveredBranches(List.of(goal));
            existing.setOracleEvidence(BranchMockPlan.GUARD_EVIDENCE);
            return;
        }
        var directed = scenario(method, "MockBranch" + index, type, "按调用实参准备 Mock，使条件成立：" + goal,
                TestStrategy.BRANCH_COVERAGE);
        directed.setCoveredBranches(List.of(goal));
        directed.setTargetConditions(branch.getPreconditions());
        if (throwing) exceptionOracle(directed);
        directed.setOracleEvidence(BranchMockPlan.GUARD_EVIDENCE);
        output.add(directed);
    }

    private static boolean extendTrace(TestScenario previous, String condition, List<String> path) {
        if (previous == null) return false;
        var prior = previous.getTargetConditions();
        if (path.containsAll(prior)) previous.setTargetConditions(path);
        else if (!prior.containsAll(path)) return false;
        var branches = new LinkedHashSet<>(previous.getCoveredBranches());
        branches.add(condition);
        previous.setCoveredBranches(List.copyOf(branches));
        return true;
    }

    private List<List<String>> conjunction(MethodModel method, List<String> conditions) {
        List<List<String>> paths = List.of(List.of());
        for (String condition : new LinkedHashSet<>(conditions)) {
            paths = combine(paths, witnesses(method, condition));
        }
        return paths;
    }

    /** Each row constrains only operands actually evaluated on one short-circuit trace. */
    private List<List<String>> witnesses(MethodModel method, String condition) {
        try {
            var decision = decision(method, StaticJavaParser.parseExpression(condition));
            return decision == null ? List.of() : decision.yes();
        } catch (ParseProblemException invalid) {
            return List.of();
        }
    }

    private record Decision(List<List<String>> yes, List<List<String>> no) {}

    private Decision decision(MethodModel method, Expression expression) {
        var e = normalizeComparison(expression);
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            var inner = decision(method, u.getExpression());
            return inner == null ? null : new Decision(inner.no(), inner.yes());
        }
        if (e instanceof BinaryExpr b && (b.getOperator() == BinaryExpr.Operator.AND || b.getOperator() == BinaryExpr.Operator.OR)) {
            var left = decision(method, b.getLeft());
            var right = decision(method, b.getRight());
            if (left == null || right == null) return null;
            if (b.getOperator() == BinaryExpr.Operator.AND) {
                return new Decision(combine(left.yes(), right.yes()), alternatives(left.no(), combine(left.yes(), right.no())));
            }
            return new Decision(alternatives(left.yes(), combine(left.no(), right.yes())), combine(left.no(), right.no()));
        }
        if (!supported(method, e)) return null;
        String opposite = constraints.negate(e);
        return new Decision(List.of(List.of(e.toString())), List.of(List.of(opposite)));
    }

    private static List<List<String>> alternatives(List<List<String>> first, List<List<String>> second) {
        return Stream.concat(first.stream(), second.stream()).limit(MAX_SCENARIOS).toList();
    }

    private static List<List<String>> combine(List<List<String>> first, List<List<String>> second) {
        var paths = new ArrayList<List<String>>();
        for (var prefix : first) for (var suffix : second) {
            var path = new ArrayList<>(prefix);
            path.addAll(suffix);
            paths.add(path);
            if (paths.size() == MAX_SCENARIOS) return paths;
        }
        return paths;
    }

    private boolean supported(MethodModel method, Expression e) {
        if (e instanceof MethodCallExpr call) {
            if (!call.getArguments().isEmpty() || !Set.of("isEmpty", "isBlank").contains(call.getNameAsString())
                    || !(call.getScope().map(StrategyScenarioPlanner::unwrap).orElse(null) instanceof NameExpr receiver)) return false;
            return method.getParameters().stream().anyMatch(p -> p.getName().equals(receiver.getNameAsString()) && STRINGS.contains(p.getType()));
        }
        if (e instanceof NameExpr n) return method.getParameters().stream().anyMatch(p -> p.getName().equals(n.getNameAsString()) && Set.of("boolean", "Boolean").contains(p.getType()));
        if (!(e instanceof BinaryExpr b) || !comparison(b.getOperator())) return false;
        if (!(b.getLeft() instanceof NameExpr n)) return false;
        var parameter = method.getParameters().stream().filter(p -> p.getName().equals(n.getNameAsString())).findFirst().orElse(null);
        if (parameter == null) return false;
        boolean equality = b.getOperator() == BinaryExpr.Operator.EQUALS || b.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
        if (b.getRight() instanceof NullLiteralExpr) return equality && !Set.of("byte", "short", "int", "long", "boolean", "char", "float", "double").contains(parameter.getType());
        if (b.getRight() instanceof BooleanLiteralExpr) return equality && Set.of("boolean", "Boolean").contains(parameter.getType());
        return Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long").contains(parameter.getType())
                && b.getRight().toString().replace("_", "").matches("-?\\d+[lL]?");
    }

    /** Solve supported scalar constraints together so a later condition cannot erase an earlier one. */
    private Optional<Map<String, String>> solvePath(MethodModel method, List<String> conditions) {
        var inputs = new LinkedHashMap<String, String>();
        var byParameter = new HashMap<String, List<Expression>>();
        for (String condition : new LinkedHashSet<>(conditions)) {
            var expression = unwrap(StaticJavaParser.parseExpression(condition));
            byParameter.computeIfAbsent(parameterName(expression), ignored -> new ArrayList<>()).add(expression);
        }
        for (var parameter : method.getParameters()) {
            var relevant = byParameter.get(parameter.getName());
            if (relevant == null) continue;
            var candidates = new LinkedHashSet<String>();
            boolean integral = Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long").contains(parameter.getType());
            if (integral) {
                candidates.addAll(List.of("0", "1", "-1"));
                for (var e : relevant) if (e instanceof BinaryExpr b && !(b.getRight() instanceof NullLiteralExpr)) {
                    var threshold = new BigInteger(b.getRight().toString().replace("_", "").replaceAll("[lL]$", ""));
                    for (int delta : new int[]{-1, 0, 1}) candidates.add(threshold.add(BigInteger.valueOf(delta)).toString());
                }
                candidates.removeIf(v -> !inRange(parameter.getType(), new BigInteger(v))
                        || !meetsMinimum(method, parameter.getName(), new BigInteger(v)));
            } else if (Set.of("boolean", "Boolean").contains(parameter.getType())) candidates.addAll(List.of("false", "true"));
            else if (STRINGS.contains(parameter.getType()) && relevant.stream().anyMatch(e -> e.findFirst(MethodCallExpr.class).isPresent()))
                candidates.addAll(STRING_INPUTS);
            else candidates.add("NON_NULL"); // Leave construction of reference values to the generator.
            if (!Set.of("byte", "short", "int", "long", "boolean").contains(parameter.getType())
                    && method.getExecutionPaths().parameterMinimums().stream().noneMatch(bound -> bound.parameterName().equals(parameter.getName())))
                candidates.add("null");
            var satisfying = candidates.stream().filter(value -> relevant.stream().allMatch(e -> satisfies(e, value))).findFirst();
            if (satisfying.isEmpty()) return Optional.empty();
            String value = satisfying.get();
            if (!value.equals("NON_NULL")) inputs.put(parameter.getName(), value + (integral && !value.equals("null") && parameter.getType().equalsIgnoreCase("long") ? "L" : ""));
        }
        return Optional.of(inputs);
    }
    private static String parameterName(Expression e) {
        if (e instanceof NameExpr n) return n.getNameAsString();
        if (e instanceof UnaryExpr u) return parameterName(unwrap(u.getExpression()));
        if (e instanceof MethodCallExpr call) return parameterName(unwrap(call.getScope().orElseThrow()));
        return e instanceof BinaryExpr b && b.getLeft() instanceof NameExpr n ? n.getNameAsString() : "";
    }
    private static boolean satisfies(Expression e, String value) {
        if (e instanceof NameExpr) return value.equals("true");
        if (e instanceof UnaryExpr u) return !value.equals("null") && !satisfies(unwrap(u.getExpression()), value);
        if (e instanceof MethodCallExpr call) {
            if (value.equals("null")) return false;
            return value.equals("\"\"") || call.getNameAsString().equals("isBlank") && value.equals("\" \"");
        }
        var b = (BinaryExpr)e;
        if (b.getRight() instanceof NullLiteralExpr) return b.getOperator() == BinaryExpr.Operator.EQUALS ? value.equals("null") : !value.equals("null");
        if (value.equals("null")) return false;
        if (b.getRight() instanceof BooleanLiteralExpr literal)
            return b.getOperator() == BinaryExpr.Operator.EQUALS ? value.equals(literal.toString()) : !value.equals(literal.toString());
        return evaluate(b.getOperator(), new BigInteger(value).compareTo(new BigInteger(b.getRight().toString().replace("_", "").replaceAll("[lL]$", ""))));
    }

    private TestScenario scenario(MethodModel method, String suffix, String type, String description, TestStrategy strategy) {
        var s = new TestScenario(); String name = "shouldTest" + method.getMethodName() + suffix;
        s.setName(name); s.setMethodNameEn(name); s.setDisplayNameCn(strategy.getLabel() + "：" + description);
        s.setDescription(description); s.setType(type); s.setStrategies(Set.of(strategy)); return s;
    }
    private TestScenario note(Set<TestStrategy> tags, String type, String message) {
        var s = new TestScenario(); s.setType(type); s.setDisplayNameCn(message); s.setDescription(message); s.setStrategies(tags); s.setEnabled(false); return s;
    }
    private void exceptionOracle(TestScenario s) { s.setOracleKind("EXCEPTION"); s.setOracleEvidence("SOURCE_THROW_BRANCH"); s.setOracleConfidence("HIGH"); }
    private static Expression unwrap(Expression e) { while (e instanceof EnclosedExpr enclosed) e = enclosed.getInner(); return e; }
    /** Put the parameter first, reversing order comparisons but preserving equality. */
    private static Expression normalizeComparison(Expression expression) {
        var e = unwrap(expression);
        if (!(e instanceof BinaryExpr b) || !comparison(b.getOperator())) return e;
        var left = unwrap(b.getLeft());
        var right = unwrap(b.getRight());
        if (right instanceof NameExpr && !(left instanceof NameExpr)) {
            var reversed = switch (b.getOperator()) {
                case LESS -> BinaryExpr.Operator.GREATER;
                case LESS_EQUALS -> BinaryExpr.Operator.GREATER_EQUALS;
                case GREATER -> BinaryExpr.Operator.LESS;
                case GREATER_EQUALS -> BinaryExpr.Operator.LESS_EQUALS;
                default -> b.getOperator();
            };
            return new BinaryExpr(right.clone(), left.clone(), reversed);
        }
        return left == b.getLeft() && right == b.getRight() ? b : new BinaryExpr(left.clone(), right.clone(), b.getOperator());
    }
    private static boolean comparison(BinaryExpr.Operator op) { return Set.of(BinaryExpr.Operator.LESS, BinaryExpr.Operator.LESS_EQUALS,
            BinaryExpr.Operator.GREATER, BinaryExpr.Operator.GREATER_EQUALS, BinaryExpr.Operator.EQUALS, BinaryExpr.Operator.NOT_EQUALS).contains(op); }
    private static boolean evaluate(BinaryExpr.Operator op, int c) {
        return switch (op) { case LESS -> c < 0; case LESS_EQUALS -> c <= 0; case GREATER -> c > 0;
            case GREATER_EQUALS -> c >= 0; case EQUALS -> c == 0; case NOT_EQUALS -> c != 0; default -> false; };
    }
    private static boolean inRange(String type, BigInteger value) {
        int bits = switch (type.toLowerCase(Locale.ROOT)) { case "byte" -> 8; case "short" -> 16; case "long" -> 64; default -> 32; };
        var max = BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE);
        return value.compareTo(max) <= 0 && value.compareTo(max.negate().subtract(BigInteger.ONE)) >= 0;
    }
}
