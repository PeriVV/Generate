package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;
import java.util.function.Predicate;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Straight-line reads with an early return or throw after each comparison against a literal. */
record SequentialReadPlan(DependencyModel reader, String sourceHash, List<Path> paths) implements InteractionPlan {
    private static final String PREFIX = "SOURCE_SEQUENTIAL_READ_";
    private static final int MAX_GUARDS = 8;
    private record Guard(BranchModel branch, int literal, boolean exitOnEqual, String exception) {}
    private record Path(String id, String description, List<String> conditions,
                        Set<TestStrategy> strategies, MockInteraction example) {
        String type() { return example.exceptionType().isEmpty() ? "NORMAL" : "EXCEPTION"; }
    }

    static boolean applies(TestScenario scenario) {
        return scenario != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    static Optional<SequentialReadPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        if (method == null || !"int".equals(method.getReturnType()) || method.getDependencies().isEmpty()
                || method.getMethodBodyText() == null || method.getBranches().isEmpty()
                || method.getBranches().size() > MAX_GUARDS) return Optional.empty();
        try {
            var statements = StaticJavaParser.parseBlock(method.getMethodBodyText()).getStatements();
            int end = 2 * method.getBranches().size();
            if (statements.size() != end + 1 || !(statements.get(0) instanceof ExpressionStmt first)
                    || !(first.getExpression() instanceof VariableDeclarationExpr declaration)
                    || declaration.getVariables().size() != 1) return Optional.empty();
            var variable = declaration.getVariable(0);
            String local = variable.getNameAsString();
            if (!variable.getType().asString().equals("int")
                    || !(variable.getInitializer().orElse(null) instanceof MethodCallExpr call)
                    || !call.getArguments().isEmpty() || !(statements.get(end) instanceof ReturnStmt last)
                    || !call.equals(last.getExpression().orElse(null))) return Optional.empty();

            var direct = DirectOptionalDelegation.resolve(method, call).orElse(null);
            if (direct == null || method.getParameters().size() != (direct.dependency().isMethodParameter() ? 1 : 0))
                return Optional.empty();
            var reader = direct.dependency();
            boolean unsigned = direct.call().equals("readUnsignedByte()")
                    && MockCallSupport.jdkType(method, symbols, reader.getFieldType(), "java.io.DataInput");
            if (MockCallSupport.resolve(method, call, symbols, Set.of("int")) == null
                    && !(unsigned && unindexed(method, reader, call, symbols))) return Optional.empty();
            var guards = new ArrayList<Guard>();
            for (int i = 0; i < end; i += 2) {
                if (i > 0 && (!(statements.get(i) instanceof ExpressionStmt step)
                        || !(step.getExpression() instanceof AssignExpr assignment)
                        || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                        || !isLocal(assignment.getTarget(), local) || !call.equals(assignment.getValue())))
                    return Optional.empty();
                var guard = guard(method, symbols, statements.get(i + 1), method.getBranches().get(i / 2), local);
                if (guard == null || unsigned && (guard.literal < 0 || guard.literal > 255)) return Optional.empty();
                guards.add(guard);
            }
            String source = CodeFingerprint.sha256(method.getMethodId() + "\n" + method.getMethodBodyText()
                    + "\n" + reader.getFieldType() + "\n" + unsigned);
            return Optional.of(new SequentialReadPlan(reader, source, paths(direct, guards, unsigned)));
        } catch (ParseProblemException | NumberFormatException unsupported) {
            return Optional.empty();
        }
    }

    /** Only use the JDK contract in the absence of signatures, never to override contrary evidence. */
    private static boolean unindexed(MethodModel method, DependencyModel reader, MethodCallExpr call,
                                     ProjectSymbolSnapshot symbols) {
        return reader.isMethodParameter() && method.getDependencies().stream()
                .filter(d -> reader.getFieldName().equals(d.getFieldName())).count() == 1
                && method.getCallContexts().stream().noneMatch(c -> call.toString().equals(c.getExpression())
                && c.getReturnType() != null && !c.getReturnType().isBlank())
                && (symbols == null || symbols.getResolvedCalls().stream().noneMatch(c -> c.startsWith(call + " -> "))
                && ProjectTypeLookup.candidates(method, symbols, reader.getFieldType()).isEmpty());
    }

    private static boolean isLocal(Expression expression, String local) {
        return expression instanceof NameExpr name && local.equals(name.getNameAsString());
    }

    private static Guard guard(MethodModel method, ProjectSymbolSnapshot symbols, Statement statement,
                               BranchModel branch, String local) {
        if (!(statement instanceof IfStmt test) || test.getElseStmt().isPresent()
                || !(test.getCondition() instanceof BinaryExpr comparison)
                || !comparison.toString().equals(branch.getCondition()) || branch.getSafeCondition() == null
                || !(comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                    || comparison.getOperator() == BinaryExpr.Operator.EQUALS)) return null;
        var literal = isLocal(comparison.getLeft(), local) ? comparison.getRight()
                : isLocal(comparison.getRight(), local) ? comparison.getLeft() : null;
        boolean negative = literal instanceof UnaryExpr sign && sign.getOperator() == UnaryExpr.Operator.MINUS;
        if (negative) literal = literal.asUnaryExpr().getExpression();
        if (!(literal instanceof IntegerLiteralExpr integer)) return null;
        var exit = test.getThenStmt();
        if (exit instanceof BlockStmt block && block.getStatements().size() == 1) exit = block.getStatement(0);
        String exception = "";
        if (exit instanceof ReturnStmt returned) {
            if (!"return".equals(branch.getAction()) || !isLocal(returned.getExpression().orElse(null), local)) return null;
        } else if (exit instanceof ThrowStmt thrown && "throw".equals(branch.getAction())
                && branch.isExceptionTypeResolved() && thrown.getExpression() instanceof ObjectCreationExpr error) {
            exception = branch.getExceptionType();
            if (!error.getType().getNameWithScope().equals(exception) || error.getScope().isPresent()
                    || error.getAnonymousClassBody().isPresent() || error.getArguments().size() > 1
                    || !error.getArguments().isEmpty() && !message(method, error.getArgument(0), local)) return null;
            String type = exception;
            if (List.of("java.io.IOException", "java.io.EOFException", "java.lang.IllegalArgumentException",
                    "java.lang.IllegalStateException").stream().noneMatch(q -> MockCallSupport.jdkType(method, symbols, type, q))) return null;
        } else return null;
        int marker = integer.asNumber().intValue();
        return new Guard(branch, negative ? -marker : marker, comparison.getOperator() == BinaryExpr.Operator.EQUALS, exception);
    }

    // An arbitrary expression in an exception message could perform an additional read or throw first.
    private static boolean message(MethodModel method, Expression value, String local) {
        if (value.isStringLiteralExpr() || isLocal(value, local)) return true;
        if (value instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS)
            return message(method, sum.getLeft(), local) && message(method, sum.getRight(), local);
        return value instanceof MethodCallExpr call && call.getArguments().size() == 1
                && isLocal(call.getArgument(0), local) && !MockCallSupport.shadowed(method, "Integer")
                && call.getScope().filter(scope -> isLocal(scope, "Integer")).isPresent()
                && Set.of("toHexString", "toString").contains(call.getNameAsString());
    }

    private static List<Path> paths(DirectOptionalDelegation read, List<Guard> guards, boolean unsigned) {
        var results = new ArrayList<Path>();
        var prefix = new ArrayList<String>();
        var conditions = new ArrayList<String>();
        // Distinct non-marker values expose returning a stale read even when two guards use the same marker.
        var used = new HashSet<Integer>();
        guards.forEach(guard -> used.add(guard.literal));
        int sample = 65;
        for (var guard : guards) {
            while (used.contains(sample)) sample++;
            String other = Integer.toString(sample++);
            String marker = Integer.toString(guard.literal);
            prefix.add(guard.exitOnEqual ? marker : other);
            conditions.add(guard.branch.getCondition());
            results.add(path(read, prefix, conditions, guard.exception, false));
            prefix.set(prefix.size() - 1, guard.exitOnEqual ? other : marker);
            conditions.set(conditions.size() - 1, guard.branch.getSafeCondition());
        }
        while (used.contains(sample)) sample++;
        prefix.add(Integer.toString(sample));
        results.add(path(read, prefix, conditions, "", false));
        if (unsigned) results.add(path(read, prefix.subList(0, 1), conditions.subList(0, 1), "java.io.EOFException", true));
        return List.copyOf(results);
    }

    private static Path path(DirectOptionalDelegation read, List<String> values, List<String> conditions,
                             String exception, boolean interrupted) {
        String name = read.dependency().getFieldName();
        int count = values.size() + (interrupted ? 1 : 0);
        String answers = String.join(", ", values);
        String stub = "when(" + name + "." + read.call() + ").thenReturn(" + answers + ")"
                + (interrupted ? ".thenThrow(new " + exception + "())" : "") + ";";
        var checks = List.of("verify(" + name + ", times(" + count + "))." + read.call() + ";");
        var strategies = interrupted ? EnumSet.of(EXCEPTION_PATHS) : EnumSet.of(BRANCH_COVERAGE, EQUIVALENCE_PARTITIONING);
        if (!exception.isEmpty()) strategies.add(EXCEPTION_PATHS);
        String expected = values.get(values.size() - 1);
        String outcome = exception.isEmpty() ? "返回 " + expected : "抛出 " + exception;
        String id = interrupted ? "PropagateReadFailure" : (exception.isEmpty() ? "Return" : "Reject")
                + "After" + count + (count == 1 ? "Read" : "Reads");
        var interaction = exception.isEmpty() ? new MockInteraction(List.of(stub), checks, "", expected, false)
                : new MockInteraction(List.of(stub), checks, exception);
        return new Path(id, name + " 读取 " + count + " 次后" + outcome, List.copyOf(conditions), Set.copyOf(strategies), interaction);
    }

    @Override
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
            scenario.setDescription(path.description + "。按顺序设置读取结果并核对调用次数。");
            scenario.setType(path.type());
            scenario.setStrategies(tags);
            scenario.setCoveredBranches(new ArrayList<>(path.conditions));
            scenario.setOracleKind(path.example.exceptionType().isEmpty() ? "RETURN_VALUE" : "EXCEPTION");
            scenario.setOracleEvidence(PREFIX + path.id + "_" + sourceHash);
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
                || !scenario.getInputValues().isEmpty() || !scenario.getInputExpressions().isEmpty()
                || !scenario.getTargetConditions().isEmpty() || !enabled.test(reader)
                || JUnitMockitoTestGenerator.explicitlyNull(reader, scenario)) return Optional.empty();
        return paths.stream().filter(p -> (PREFIX + p.id + "_" + sourceHash).equals(scenario.getOracleEvidence())
                        && p.type().equals(scenario.getType()) && p.conditions.equals(scenario.getCoveredBranches()))
                .map(Path::example).findFirst();
    }
}
