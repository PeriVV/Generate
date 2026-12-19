package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TestScenario;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Optional;

/** A single, typed collaborator lookup followed by JDK Optional unwrapping. */
record OptionalLookup(DirectOptionalDelegation query, String fallback, String exceptionType, NullPath nullPath) {
    static final String HIT = "SOURCE_OPTIONAL_LOOKUP_HIT";
    static final String MISS = "SOURCE_OPTIONAL_LOOKUP_MISS";
    static final String BYPASS = "SOURCE_OPTIONAL_LOOKUP_BYPASS";
    record NullPath(String parameter, String nonNullValue, boolean createsObject) {}

    static boolean applies(TestScenario scenario) {
        return HIT.equals(scenario.getOracleEvidence()) || MISS.equals(scenario.getOracleEvidence())
                || BYPASS.equals(scenario.getOracleEvidence());
    }

    /** Both are empty when the supplier creates a private member exception. */
    boolean canAssertMiss() {
        return !fallback.isBlank() || !exceptionType.isBlank();
    }

    /** A user may edit the key after planning. Only a literal proves which arm still runs. */
    boolean matchesInputs(TestScenario scenario) {
        if (MISS.equals(scenario.getOracleEvidence()) && !canAssertMiss()) return false;
        boolean bypass = BYPASS.equals(scenario.getOracleEvidence());
        if (nullPath == null) return !bypass;
        String input = scenario.getInputValues().get(nullPath.parameter());
        if (input == null || input.isBlank()) return false;
        if ("null".equals(input)) return bypass;
        if (nullPath.nonNullValue().equals(input)) return !bypass;
        try {
            Expression value = strip(StaticJavaParser.parseExpression(input));
            if (bypass) return value.isNullLiteralExpr();
            if (value instanceof UnaryExpr sign && (sign.getOperator() == UnaryExpr.Operator.MINUS
                    || sign.getOperator() == UnaryExpr.Operator.PLUS)) {
                value = strip(sign.getExpression());
                if (!value.isIntegerLiteralExpr() && !value.isLongLiteralExpr()) return false;
            }
            if (value.getClass() != StaticJavaParser.parseExpression(nullPath.nonNullValue()).getClass()) return false;
            // JavaParser permits oversized tokens until conversion. The decimal minimum has
            // a larger unsigned magnitude and is represented by a wider Number under '-'.
            if (value.isIntegerLiteralExpr()) {
                var integer = value.asIntegerLiteralExpr();
                integer.setValue(integer.getValue().replace("_", ""));
                integer.asNumber();
            } else if (value.isLongLiteralExpr()) {
                var number = value.asLongLiteralExpr();
                number.setValue(number.getValue().replace("_", "").replace('l', 'L'));
                number.asNumber();
            }
            return true;
        } catch (ParseProblemException | NumberFormatException invalid) {
            return false;
        }
    }

    static Optional<OptionalLookup> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        String body = method.getMethodBodyText();
        String type = method.getReturnType();
        if (body == null || !body.contains("orElse") || method.getDependencies().isEmpty()
                || type == null || type.contains("<") || type.endsWith("[]")
                || JUnitMockitoTestGenerator.containsTypeVariable(type)) return Optional.empty();
        try {
            var statements = StaticJavaParser.parseBlock(body).getStatements();
            if (!(statements.getLast().orElse(null) instanceof ReturnStmt exit))
                return Optional.empty();
            int first = 0, end = statements.size() - 1;
            NullPath nullPath = null;
            if (statements.get(0) instanceof IfStmt guard) {
                nullPath = earlyReturn(method, guard);
                if (nullPath == null) return Optional.empty();
                first++;
            }

            // Walk backwards through at most two single-use locals. Do not skip assignments,
            // calls or other statements, even if they appear unrelated to the returned value.
            if (end - first > 2) return Optional.empty();
            var returned = strip(exit.getExpression().orElse(null));
            if (end > first && returned != null && returned.isNameExpr()) {
                var local = binding(statements.get(--end), returned);
                if (local == null || !inferred(local) && !local.getType().asString().equals(type))
                    return Optional.empty();
                returned = strip(local.getInitializer().orElseThrow());
            }
            if (returned instanceof ConditionalExpr conditional) {
                // A query already evaluated in a local before the condition cannot be bypassed.
                if (end != first || nullPath != null) return Optional.empty();
                var test = strip(conditional.getCondition());
                boolean reversed = test instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
                nullPath = nullPath(method, test, strip(reversed ? conditional.getElseExpr() : conditional.getThenExpr()), reversed);
                if (nullPath == null) return Optional.empty();
                returned = strip(reversed ? conditional.getThenExpr() : conditional.getElseExpr());
            }
            if (!(returned instanceof MethodCallExpr unwrap)) return Optional.empty();
            var receiver = strip(unwrap.getScope().orElse(null));
            if (end > first) {
                var local = binding(statements.get(--end), receiver);
                if (local == null || !inferred(local) && !matchesPayload(method, type, local.getType().asString()))
                    return Optional.empty();
                receiver = strip(local.getInitializer().orElseThrow());
            }
            if (end != first || !(receiver instanceof MethodCallExpr call)) return Optional.empty();
            return resolve(method, symbols, call, unwrap, nullPath);
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    private static Optional<OptionalLookup> resolve(MethodModel method, ProjectSymbolSnapshot symbols,
                                                    MethodCallExpr call, MethodCallExpr unwrap, NullPath nullPath) {
        var query = DirectOptionalDelegation.resolve(method, call).orElse(null);
        if (query == null) return Optional.empty();
        String resolved = BranchMockPlan.returnType(method, query.dependency(), query.call(), symbols).orElse("");
        if (!matchesPayload(method, method.getReturnType(), resolved)) return Optional.empty();
        if ("orElse".equals(unwrap.getNameAsString()) && unwrap.getArguments().size() == 1) {
            Expression value = strip(unwrap.getArgument(0));
            if (value.isNullLiteralExpr() || value.isStringLiteralExpr() || value.isBooleanLiteralExpr()) {
                return Optional.of(new OptionalLookup(query, value.toString(), "", nullPath));
            }
        }
        if ("orElseThrow".equals(unwrap.getNameAsString())) {
            String exception = exceptionType(method, unwrap);
            if (exception.isBlank()) return Optional.empty();
            for (var member : method.getMemberClasses()) {
                String nested = method.getClassName() + "." + member.name();
                if (exception.equals(member.name()) || exception.equals(nested)
                        || exception.equals(method.getPackageName() + "." + nested)) {
                    exception = member.privateType() ? "" : nested;
                    break;
                }
            }
            return Optional.of(new OptionalLookup(query, "", exception, nullPath));
        }
        return Optional.empty();
    }

    private static Expression strip(Expression expression) {
        while (expression != null && expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
        return expression;
    }

    private static VariableDeclarator binding(Statement statement, Expression reference) {
        if (reference == null || !reference.isNameExpr() || !statement.isExpressionStmt()
                || !statement.asExpressionStmt().getExpression().isVariableDeclarationExpr()) return null;
        var variables = statement.asExpressionStmt().getExpression().asVariableDeclarationExpr().getVariables();
        if (variables.size() != 1) return null;
        var local = variables.get(0);
        return local.getNameAsString().equals(reference.asNameExpr().getNameAsString())
                && local.getInitializer().isPresent() ? local : null;
    }

    private static boolean inferred(VariableDeclarator local) {
        return "var".equals(local.getType().asString());
    }

    private static NullPath earlyReturn(MethodModel method, IfStmt guard) {
        if (guard.getElseStmt().isPresent()) return null;
        var bypass = guard.getThenStmt();
        if (bypass.isBlockStmt() && bypass.asBlockStmt().getStatements().size() == 1)
            bypass = bypass.asBlockStmt().getStatement(0);
        if (!(bypass instanceof ReturnStmt early)) return null;
        return nullPath(method, guard.getCondition(), strip(early.getExpression().orElse(null)), false);
    }

    // The null-input side must not call the repository or evaluate arbitrary application code.
    private static NullPath nullPath(MethodModel method, Expression condition, Expression bypass, boolean reversed) {
        if (bypass == null || !(strip(condition) instanceof BinaryExpr test)
                || test.getOperator() != (reversed ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) return null;
        Expression left = strip(test.getLeft()), right = strip(test.getRight());
        Expression key = left.isNullLiteralExpr() ? right : right.isNullLiteralExpr() ? left : null;
        if (key == null || !key.isNameExpr()) return null;
        String name = key.asNameExpr().getNameAsString();
        var parameter = method.getParameters().stream().filter(p -> name.equals(p.getName())).findFirst().orElse(null);
        if (parameter == null) return null;
        String value = switch (parameter.getType()) {
            case "Integer", "java.lang.Integer" -> "1";
            case "Long", "java.lang.Long" -> "1L";
            case "String", "java.lang.String" -> "\"lookup-key\"";
            default -> null;
        };
        if (value == null) return null;
        if (bypass.isNullLiteralExpr()) return new NullPath(name, value, false);
        if (!bypass.isObjectCreationExpr()) return null;
        var created = bypass.asObjectCreationExpr();
        return created.getArguments().isEmpty() && created.getAnonymousClassBody().isEmpty()
                && created.getScope().isEmpty() && created.getType().asString().equals(method.getReturnType())
                ? new NullPath(name, value, true) : null;
    }

    private static boolean matchesPayload(MethodModel method, String type, String resolved) {
        if (resolved.startsWith("Optional<")) {
            var imports = method.getImports();
            if (!imports.contains("java.util.Optional") && !imports.contains("java.util.*")) return false;
            if (imports.stream().anyMatch(i -> i.endsWith(".Optional") && !i.equals("java.util.Optional"))) return false;
        } else if (!resolved.startsWith("java.util.Optional<")) return false;
        if (!resolved.endsWith(">")) return false;
        String payload = resolved.substring(resolved.indexOf('<') + 1, resolved.length() - 1).strip();
        if (payload.equals(type)) return true;
        if (type.contains(".")) return false;
        String imported = method.getImports().stream().filter(i -> i.endsWith("." + type)).findFirst().orElse("");
        if (!imported.isBlank()) return payload.equals(imported);
        return payload.equals("java.lang." + type) || payload.equals(method.getPackageName() + "." + type);
    }

    private static String exceptionType(MethodModel method, MethodCallExpr unwrap) {
        if (unwrap.getArguments().isEmpty()) return "java.util.NoSuchElementException";
        if (unwrap.getArguments().size() != 1) return "";
        Expression supplier = unwrap.getArgument(0);
        if (supplier.isMethodReferenceExpr()) {
            var reference = supplier.asMethodReferenceExpr();
            if ("new".equals(reference.getIdentifier()) && reference.getScope().isTypeExpr())
                return reference.getScope().asTypeExpr().getType().asString();
        } else if (supplier.isLambdaExpr()) {
            var created = supplier.asLambdaExpr().getExpressionBody().orElse(null);
            if (created != null && created.isObjectCreationExpr()
                    && created.asObjectCreationExpr().getAnonymousClassBody().isEmpty()
                    && created.asObjectCreationExpr().getScope().isEmpty()
                    && created.asObjectCreationExpr().getArguments().stream().allMatch(arg -> simpleMessage(method, arg)))
                return created.asObjectCreationExpr().getType().asString();
        }
        return "";
    }

    /** A supplier such as () -> new Missing(found.get()) throws before it constructs Missing. */
    private static boolean simpleMessage(MethodModel method, Expression expression) {
        var value = strip(expression);
        if (value.isLiteralExpr()) return true;
        if (value.isNameExpr()) return method.getParameters().stream()
                .anyMatch(p -> p.getName().equals(value.asNameExpr().getNameAsString()));
        return value instanceof BinaryExpr concat && concat.getOperator() == BinaryExpr.Operator.PLUS
                && simpleMessage(method, concat.getLeft()) && simpleMessage(method, concat.getRight());
    }
}
