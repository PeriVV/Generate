package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.BranchModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestScenario;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Solve a guard on a decoded digit by choosing the original character, never the local variable. */
record CharacterDigitPlan(String parameter, int radix, BranchModel guard) {
    static List<TestScenario> scenarios(MethodModel method) {
        return scenarios(method, TestStrategySelection.defaults());
    }

    static List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        return find(method).map(plan -> plan.examples(method, selection)).orElseGet(List::of);
    }

    /** Re-evaluate only a concrete input literal. Scenario text must never become executable assertions. */
    static Optional<String> expected(MethodModel method, Map<String, String> values) {
        return find(method).flatMap(plan -> {
            String literal = values.get(plan.parameter);
            if (literal == null || literal.length() != 3 || literal.charAt(0) != '\'' || literal.charAt(2) != '\'')
                return Optional.empty();
            int digit = Character.digit(literal.charAt(1), plan.radix);
            return digit < 0 ? Optional.empty() : Optional.of(Integer.toString(digit));
        });
    }

    private List<TestScenario> examples(MethodModel method, TestStrategySelection selection) {
        var scenarios = new ArrayList<TestScenario>();
        char typical = radix > 10 ? 'A' : Character.forDigit(radix / 2, radix);
        char last = Character.forDigit(radix - 1, radix);
        char invalid = radix == Character.MAX_RADIX ? '!' : Character.forDigit(radix, Character.MAX_RADIX);
        var normal = EnumSet.of(EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE);
        normal.retainAll(selection.strategies());
        if (!normal.isEmpty()) {
            // In base two the representative is already the upper boundary.
            if (typical == last && selection.includes(BOUNDARY_VALUE)) normal.add(BOUNDARY_VALUE);
            scenarios.add(example(method, typical, "NORMAL", "ValidDigit", normal));
        }
        if (selection.includes(BOUNDARY_VALUE)) {
            scenarios.add(example(method, '0', "BOUNDARY", "LowestDigit", Set.of(BOUNDARY_VALUE)));
            if (typical != last || normal.isEmpty())
                scenarios.add(example(method, last, "BOUNDARY", "HighestDigit", Set.of(BOUNDARY_VALUE)));
        }
        scenarios.add(example(method, invalid, "EXCEPTION", "InvalidDigit", selection.strategies()));
        return scenarios;
    }

    private TestScenario example(MethodModel method, char input, String type, String suffix, Set<TestStrategy> tags) {
        int digit = Character.digit(input, radix);
        String literal = "'" + input + "'";
        String outcome = digit < 0 ? "抛出 " + guard.getExceptionType() : "返回 " + digit;
        String name = "should" + (digit < 0 ? "Reject" : "Decode") + suffix + "InBase" + radix;
        var scenario = new TestScenario();
        scenario.setName(name);
        scenario.setMethodNameEn(name);
        scenario.setDisplayNameCn(radix + " 进制字符 " + literal + " 应" + outcome);
        scenario.setDescription("Character.digit(" + literal + ", " + radix + ") 得到 " + digit
                + "，条件 " + guard.getCondition() + (digit < 0 ? " 成立" : " 不成立") + "，应" + outcome + "。");
        scenario.setType(type);
        scenario.setStrategies(tags);
        var inputs = new LinkedHashMap<String, String>();
        for (var argument : method.getParameters())
            inputs.put(argument.getName(), parameter.equals(argument.getName()) ? literal : "0");
        scenario.setInputValues(inputs);
        scenario.setTargetConditions(List.of(digit < 0 ? guard.getCondition() : guard.getSafeCondition()));
        if (digit < 0) scenario.getCoveredBranches().add(guard.getCondition());
        scenario.setOracleKind(digit < 0 ? "EXCEPTION" : "RETURN_VALUE");
        scenario.setOracleEvidence(digit < 0 ? "SOURCE_THROW_BRANCH" : "SOURCE_CHARACTER_DIGIT");
        scenario.setOracleConfidence("HIGH");
        scenario.getExpectedAssertions().add(outcome);
        return scenario;
    }

    private static Optional<CharacterDigitPlan> find(MethodModel method) {
        String body = method.getMethodBodyText();
        if (body == null || !body.contains("digit") || !"int".equals(method.getReturnType())
                || method.getBranches().size() != 1) return Optional.empty();
        try {
            var statements = StaticJavaParser.parseBlock(body).getStatements();
            if (statements.size() != 3 || !(statements.get(0) instanceof ExpressionStmt first)
                    || !(first.getExpression() instanceof VariableDeclarationExpr binding)
                    || binding.getVariables().size() != 1 || !(statements.get(1) instanceof IfStmt guard)
                    || guard.getElseStmt().isPresent() || !(statements.get(2) instanceof ReturnStmt exit))
                return Optional.empty();
            var local = binding.getVariable(0);
            String name = local.getNameAsString();
            if (!Set.of("int", "var").contains(local.getType().asString())
                    || !(strip(local.getInitializer().orElse(null)) instanceof MethodCallExpr call)
                    || !"digit".equals(call.getNameAsString()) || call.getArguments().size() != 2
                    || !jdkCharacter(method, call.getScope().map(Object::toString).orElse(""))
                    || !(strip(call.getArgument(0)) instanceof NameExpr argument)
                    || !(strip(call.getArgument(1)) instanceof IntegerLiteralExpr literal)
                    || !(literal.asNumber() instanceof Integer radix)
                    || radix < Character.MIN_RADIX || radix > Character.MAX_RADIX
                    || !isLocal(exit.getExpression().orElse(null), name)
                    || !invalidGuard(guard.getCondition(), name)) return Optional.empty();
            String parameter = argument.getNameAsString();
            var locals = new HashSet<String>();
            for (var p : method.getParameters()) {
                String expectedType = parameter.equals(p.getName()) ? "char" : "int";
                if (!expectedType.equals(p.getType())) return Optional.empty();
                locals.add(p.getName());
            }
            if (!locals.contains(parameter)) return Optional.empty();
            locals.add(name);

            BranchModel branch = method.getBranches().get(0);
            Statement failure = guard.getThenStmt();
            if (failure instanceof BlockStmt block && block.getStatements().size() == 1) failure = block.getStatement(0);
            if (!(failure instanceof ThrowStmt thrown) || !(thrown.getExpression() instanceof ObjectCreationExpr error)
                    || error.getAnonymousClassBody().isPresent() || error.getScope().isPresent()
                    || error.getArguments().stream().anyMatch(arg -> !simpleMessage(arg, locals))
                    || !"throw".equals(branch.getAction()) || !error.getType().asString().equals(branch.getExceptionType())
                    || !guard.getCondition().toString().equals(branch.getCondition())
                    || branch.getSafeCondition() == null || branch.getSafeCondition().isBlank()) return Optional.empty();
            return Optional.of(new CharacterDigitPlan(parameter, radix, branch));
        } catch (ParseProblemException | NumberFormatException unsupported) {
            return Optional.empty();
        }
    }

    private static boolean jdkCharacter(MethodModel method, String scope) {
        if ("java.lang.Character".equals(scope)) return true;
        return "Character".equals(scope) && !"Character".equals(method.getClassName())
                && method.getImports().stream().noneMatch(i -> i.endsWith(".Character") && !i.equals("java.lang.Character"))
                && method.getDependencies().stream().noneMatch(d -> "Character".equals(d.getFieldName()));
    }

    private static boolean simpleMessage(Expression expression, Set<String> locals) {
        var e = strip(expression);
        if (e instanceof NameExpr name) return locals.contains(name.getNameAsString());
        return e instanceof LiteralExpr || e instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS
                && simpleMessage(sum.getLeft(), locals) && simpleMessage(sum.getRight(), locals);
    }

    /** Character.digit returns -1 or [0, radix). Accept only tests isolating exactly -1. */
    private static boolean invalidGuard(Expression condition, String name) {
        if (!(strip(condition) instanceof BinaryExpr test)) return false;
        boolean reversed = isLocal(test.getRight(), name);
        if (!reversed && !isLocal(test.getLeft(), name)) return false;
        String limit = strip(reversed ? test.getLeft() : test.getRight()).toString();
        return switch (test.getOperator()) {
            case EQUALS -> limit.equals("-1");
            case LESS -> !reversed && limit.equals("0");
            case GREATER -> reversed && limit.equals("0");
            case LESS_EQUALS -> !reversed && limit.equals("-1");
            case GREATER_EQUALS -> reversed && limit.equals("-1");
            default -> false;
        };
    }

    private static boolean isLocal(Expression expression, String name) {
        return strip(expression) instanceof NameExpr local && local.getNameAsString().equals(name);
    }

    private static Expression strip(Expression expression) {
        while (expression instanceof EnclosedExpr enclosed) expression = enclosed.getInner();
        return expression;
    }
}
