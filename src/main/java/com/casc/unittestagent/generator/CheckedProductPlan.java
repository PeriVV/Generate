package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.BranchModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Invert a checked long product back to its two inputs. Never run the target to obtain an oracle. */
record CheckedProductPlan(String first, String second, BranchModel overflow, boolean text) {
    private static final String PREFIX = "SOURCE_CHECKED_PRODUCT_";
    private static final String PRECONDITIONS = "com.google.common.base.Preconditions.";
    private static final Set<String> SAFE_EXCEPTIONS = Set.of("ArithmeticException", "IllegalArgumentException",
            "IllegalStateException", "ArrayIndexOutOfBoundsException", "IndexOutOfBoundsException");

    static List<TestScenario> scenarios(MethodModel method) {
        return scenarios(method, TestStrategySelection.defaults());
    }

    static List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        return find(method).map(plan -> plan.examples(selection)).orElseGet(List::of);
    }

    /** Parse the current body once per generation, never cache it across user edits. */
    static Prepared prepare(MethodModel method) {
        var plan = find(method);
        return new Prepared(plan, plan.map(p -> p.examples(TestStrategySelection.defaults())).orElseGet(List::of));
    }

    record Prepared(Optional<CheckedProductPlan> plan, List<TestScenario> examples) {
        /** Revalidate both factors as a pair, especially the input that overflows to a negative size. */
        boolean invalidInputs(TestScenario scenario) {
            if (!scenario.getOracleEvidence().startsWith(PREFIX)) return false;
            return examples.stream().noneMatch(valid ->
                    valid.getOracleEvidence().equals(scenario.getOracleEvidence())
                            && valid.getType().equals(scenario.getType())
                            && valid.getInputValues().equals(scenario.getInputValues())
                            && valid.getCoveredBranches().equals(scenario.getCoveredBranches()));
        }

        /** A library precondition has no explicit throw statement in the target. */
        Optional<String> exceptionType(TestScenario scenario) {
            if (!"EXCEPTION".equals(scenario.getType()) || plan.isEmpty() || !plan.get().text || invalidInputs(scenario))
                return Optional.empty();
            return switch (scenario.getOracleEvidence()) {
                case PREFIX + "NullText" -> Optional.of("NullPointerException");
                case PREFIX + "NegativeCount" -> Optional.of("IllegalArgumentException");
                default -> Optional.empty();
            };
        }

        Optional<String> expected(Map<String, String> values) {
            return plan.flatMap(p -> p.result(values.get(p.first), values.get(p.second)));
        }
    }

    private Optional<String> result(String left, String right) {
        if (left == null || right == null || !right.matches("0|-?[1-9][0-9]{0,9}")) return Optional.empty();
        try {
            int n = Integer.parseInt(right);
            if (text) {
                // Even an edited scenario must never cause the generator to expand a large string.
                if (n < 0 || n > 8 || !left.matches("\"[a-zA-Z0-9]{0,32}\"")) return Optional.empty();
                return Optional.of("\"" + left.substring(1, left.length() - 1).repeat(n) + "\"");
            }
            if (!left.matches("0|-?[1-9][0-9]{0,9}")) return Optional.empty();
            long product = (long) Integer.parseInt(left) * n;
            return product == (int) product ? Optional.of(Long.toString(product)) : Optional.empty();
        } catch (NumberFormatException outsideInt) {
            return Optional.empty();
        }
    }

    private List<TestScenario> examples(TestStrategySelection selection) {
        var cases = new ArrayList<TestScenario>();
        if (text) {
            add(cases, selection, "RepeatText", "\"ab\"", 3, "NORMAL", "", EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE);
            add(cases, selection, "EmptyText", "\"\"", 2, "BOUNDARY", "", BOUNDARY_VALUE, BRANCH_COVERAGE);
            add(cases, selection, "ZeroCount", "\"ab\"", 0, "BOUNDARY", "", BOUNDARY_VALUE, BRANCH_COVERAGE);
            add(cases, selection, "OneCopy", "\"ab\"", 1, "BOUNDARY", "", BOUNDARY_VALUE, BRANCH_COVERAGE);
            add(cases, selection, "TwoCopies", "\"ab\"", 2, "BOUNDARY", "", BOUNDARY_VALUE, BRANCH_COVERAGE);
            add(cases, selection, "NegativeCount", "\"ab\"", -1, "EXCEPTION", "IllegalArgumentException",
                    EQUIVALENCE_PARTITIONING, EXCEPTION_PATHS, BRANCH_COVERAGE, BOUNDARY_VALUE);
            add(cases, selection, "NullText", "null", 2, "EXCEPTION", "NullPointerException",
                    EQUIVALENCE_PARTITIONING, EXCEPTION_PATHS, BRANCH_COVERAGE);
            // 2 * 2^30 narrows to MIN_VALUE. Even removing the guard leaves a negative array size.
            add(cases, selection, "SizeOverflow", "\"ab\"", 1 << 30, "EXCEPTION", overflow.getExceptionType(),
                    TestStrategy.values());
        } else {
            add(cases, selection, "SignedProduct", "-6", 7, "NORMAL", "", EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE);
            add(cases, selection, "ZeroProduct", "0", 12, "BOUNDARY", "", BOUNDARY_VALUE);
            add(cases, selection, "MinimumProduct", "-1073741824", 2, "BOUNDARY", "", BOUNDARY_VALUE);
            add(cases, selection, "MaximumProduct", Integer.toString(Integer.MAX_VALUE), 1, "BOUNDARY", "", BOUNDARY_VALUE);
            // Exactly one outside each signed limit. Each direction reaches a different short-circuit path.
            add(cases, selection, "ProductUnderflow", "-715827883", 3, "EXCEPTION", overflow.getExceptionType(),
                    TestStrategy.values());
            add(cases, selection, "ProductOverflow", "1073741824", 2, "EXCEPTION", overflow.getExceptionType(),
                    TestStrategy.values());
        }
        return cases;
    }

    private void add(List<TestScenario> cases, TestStrategySelection selection, String id, String left, int n,
                     String type, String exception, TestStrategy... techniques) {
        var tags = EnumSet.copyOf(selection.strategies());
        tags.retainAll(List.of(techniques));
        if (tags.isEmpty()) return;
        String right = String.valueOf(n);
        String outcome = exception.isEmpty() ? "返回 " + result(left, right).orElseThrow() : "抛出 " + exception;
        var scenario = new TestScenario();
        String name = (exception.isEmpty() ? "shouldReturn" : "shouldReject") + id;
        scenario.setName(name);
        scenario.setMethodNameEn(name);
        scenario.setDisplayNameCn(first + "=" + left + "，" + second + "=" + right + " 时应" + outcome);
        scenario.setType(type);
        scenario.setStrategies(tags);
        scenario.setInputValues(Map.of(first, left, second, right));
        String condition;
        if (text && "null".equals(left)) condition = first + " == null";
        else if (text && n < 0) condition = second + " < 0";
        else if (text && n <= 1) condition = second + " == " + n;
        else {
            condition = exception.isEmpty() ? overflow.getSafeCondition() : overflow.getCondition();
            if (!exception.isEmpty()) scenario.getCoveredBranches().add(condition);
        }
        scenario.setTargetConditions(List.of(condition));
        scenario.setDescription("根据源码中的条件 " + condition + " 选择输入，预期" + outcome + "。");
        scenario.setOracleEvidence(PREFIX + id);
        scenario.setOracleKind(exception.isEmpty() ? "RETURN_VALUE" : "EXCEPTION");
        scenario.setOracleConfidence("HIGH");
        scenario.getExpectedAssertions().add(outcome);
        cases.add(scenario);
    }

    private static Optional<CheckedProductPlan> find(MethodModel method) {
        String source = method.getMethodBodyText();
        if (source == null || !source.contains("*") || !source.contains("long") || !source.contains("throw")
                || method.getParameters().size() != 2) return Optional.empty();
        var left = method.getParameters().get(0);
        var right = method.getParameters().get(1);
        boolean text = "String".equals(method.getReturnType()) && "String".equals(left.getType());
        if (!"int".equals(right.getType()) || !text && !("int".equals(left.getType()) && "int".equals(method.getReturnType())))
            return Optional.empty();
        String a = left.getName(), b = right.getName();
        try {
            var body = StaticJavaParser.parseBlock(source);
            body.getAllContainedComments().forEach(Node::remove);
            var statements = new ArrayDeque<>(body.getStatements());
            // Reject extra effects, reassignments, allocations or exits before the overflow guard.
            String factor = a;
            if (text) {
                if (!jdkType(method, "String") || !jdkType(method, "System")
                        || !shortCounts(method, statements, a, b)) return Optional.empty();
                var length = variable(statements.poll(), "int");
                if (length == null || !init(length).equals(a + ".length()")) return Optional.empty();
                factor = length.getNameAsString();
            }
            var wide = variable(statements.poll(), "long");
            if (wide == null || !product(wide.getInitializer().orElse(null), factor, b)) return Optional.empty();
            String value = wide.getNameAsString();
            String narrowed = "(int) " + value;
            var size = variable(statements.peek(), "int");
            if (size != null) {
                if (!init(size).equals(narrowed)) return Optional.empty();
                narrowed = size.getNameAsString();
                statements.remove();
            }
            if (!(statements.poll() instanceof IfStmt guard) || guard.getElseStmt().isPresent()
                    || !overflowGuard(method, guard.getCondition(), value, narrowed)) return Optional.empty();
            if (text) {
                if (size == null || !copies(statements, a, factor, narrowed)) return Optional.empty();
            } else if (!(statements.poll() instanceof ReturnStmt exit) || !statements.isEmpty()
                    || !exit.getExpression().map(Object::toString).orElse("").equals(narrowed)) return Optional.empty();
            var failure = guard.getThenStmt();
            if (failure instanceof BlockStmt block && block.getStatements().size() == 1) failure = block.getStatement(0);
            var names = List.of(a, b, value, factor, narrowed);
            if (!(failure instanceof ThrowStmt thrown) || !(thrown.getExpression() instanceof ObjectCreationExpr error)
                    || error.getAnonymousClassBody().isPresent() || error.getScope().isPresent()
                    || !SAFE_EXCEPTIONS.contains(error.getType().asString()) || !jdkType(method, error.getType().asString())
                    || !error.getArguments().stream().allMatch(e -> message(e, names)))
                return Optional.empty();
            return method.getBranches().stream().filter(branch -> "throw".equals(branch.getAction()) && branch.isExceptionTypeResolved()
                    && guard.getCondition().toString().equals(branch.getCondition())
                    && branch.getSafeCondition() != null && !branch.getSafeCondition().isBlank()
                    && error.getType().asString().equals(branch.getExceptionType())).findFirst()
                    .map(branch -> new CheckedProductPlan(a, b, branch, text));
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    private static boolean jdkType(MethodModel method, String name) {
        return !name.equals(method.getClassName()) && method.getImports().stream()
                .noneMatch(i -> i.endsWith("." + name) && !i.equals("java.lang." + name))
                && method.getDependencies().stream().noneMatch(d -> name.equals(d.getFieldName()));
    }

    private static boolean message(Expression expression, List<String> variables) {
        return expression instanceof LiteralExpr || expression instanceof NameExpr n && variables.contains(n.getNameAsString())
                || expression instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS
                && message(sum.getLeft(), variables) && message(sum.getRight(), variables);
    }

    private static VariableDeclarator variable(Statement statement, String type) {
        if (!(statement instanceof ExpressionStmt expression)
                || !(expression.getExpression() instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1) return null;
        var variable = declaration.getVariable(0);
        return variable.getType().asString().equals(type) ? variable : null;
    }

    private static String init(VariableDeclarator variable) {
        return variable.getInitializer().map(Object::toString).orElse("");
    }

    private static boolean product(Expression expression, String a, String b) {
        if (!(expression instanceof BinaryExpr multiply) || multiply.getOperator() != BinaryExpr.Operator.MULTIPLY)
            return false;
        String left = multiply.getLeft().toString(), right = multiply.getRight().toString();
        return (left.startsWith("(long) ") || right.startsWith("(long) "))
                && (factor(left, a) && factor(right, b) || factor(left, b) && factor(right, a));
    }

    private static boolean factor(String input, String name) {
        return input.equals(name) || input.equals("(long) " + name);
    }

    private static boolean overflowGuard(MethodModel method, Expression expression, String wide, String narrow) {
        if (!(expression instanceof BinaryExpr test)) return false;
        String left = test.getLeft().toString(), right = test.getRight().toString();
        if (test.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
            return left.equals(narrow) && right.equals(wide) || left.equals(wide) && right.equals(narrow);
        if (test.getOperator() != BinaryExpr.Operator.OR || !jdkType(method, "Integer")) return false;
        var low = Set.of(wide + " < Integer.MIN_VALUE", "Integer.MIN_VALUE > " + wide);
        var high = Set.of(wide + " > Integer.MAX_VALUE", "Integer.MAX_VALUE < " + wide);
        return low.contains(left) && high.contains(right) || low.contains(right) && high.contains(left);
    }

    private static boolean shortCounts(MethodModel method, Deque<Statement> statements, String input, String count) {
        if (!(statements.poll() instanceof ExpressionStmt check)
                || !(check.getExpression() instanceof MethodCallExpr notNull)
                || !precondition(method, notNull, "checkNotNull") || notNull.getArguments().size() != 1
                || !notNull.getArgument(0).toString().equals(input)
                || !(statements.poll() instanceof IfStmt early) || early.getElseStmt().isPresent()
                || !early.getCondition().toString().equals(count + " <= 1")
                || !(early.getThenStmt() instanceof BlockStmt block) || block.getStatements().size() != 2
                || !(block.getStatement(0) instanceof ExpressionStmt checkCount)
                || !(checkCount.getExpression() instanceof MethodCallExpr valid)
                || !precondition(method, valid, "checkArgument") || valid.getArguments().isEmpty()
                || !valid.getArgument(0).toString().equals(count + " >= 0")
                || !(block.getStatement(1) instanceof ReturnStmt exit)
                || !(exit.getExpression().orElse(null) instanceof ConditionalExpr result)) return false;
        for (int i = 1; i < valid.getArguments().size(); i++)
            if (!message(valid.getArgument(i), List.of(count))) return false;
        Expression condition = result.getCondition();
        while (condition instanceof EnclosedExpr enclosed) condition = enclosed.getInner();
        return condition.toString().equals(count + " == 0")
                && result.getThenExpr().toString().equals("\"\"") && result.getElseExpr().toString().equals(input);
    }

    private static boolean precondition(MethodModel method, MethodCallExpr call, String name) {
        if (!call.getNameAsString().equals(name)) return false;
        if (call.getScope().isPresent()) return call.getScope().get().toString().equals("com.google.common.base.Preconditions");
        return method.getImports().contains(PRECONDITIONS + name) && !method.getDeclaredMethodNames().contains(name);
    }

    /** Prove contiguous doubling and the final partial copy, all into the checked array. */
    private static boolean copies(Deque<Statement> statements, String input, String len, String size) {
        var storage = variable(statements.poll(), "char[]");
        var seed = statements.poll();
        var cursor = variable(statements.poll(), "int");
        if (storage == null || !init(storage).equals("new char[" + size + "]")
                || cursor == null || cursor.getInitializer().isPresent()
                || !(statements.poll() instanceof ForStmt loop) || statements.size() != 2) return false;
        String data = storage.getNameAsString(), n = cursor.getNameAsString();
        var copy = loop.getBody();
        if (copy instanceof BlockStmt block && block.getStatements().size() == 1) copy = block.getStatement(0);
        String prefix = "System.arraycopy(" + data + ", 0, " + data + ", " + n + ", ";
        return seed.toString().equals(input + ".getChars(0, " + len + ", " + data + ", 0);")
                && loop.getInitialization().size() == 1 && loop.getInitialization().get(0).toString().equals(n + " = " + len)
                && loop.getCompare().map(Object::toString).orElse("").equals(n + " < " + size + " - " + n)
                && loop.getUpdate().size() == 1 && loop.getUpdate().get(0).toString().equals(n + " <<= 1")
                && copy.toString().equals(prefix + n + ");")
                && statements.getFirst().toString().equals(prefix + size + " - " + n + ");")
                && statements.getLast().toString().equals("return new String(" + data + ");");
    }
}
