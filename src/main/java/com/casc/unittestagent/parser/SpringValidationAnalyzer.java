package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ValidationRules;
import com.casc.unittestagent.model.ValidationRules.Rule;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;

/** Recognize independent validation rules. Reject incomplete control flow rather than assuming a valid case. */
final class SpringValidationAnalyzer {
    private SpringValidationAnalyzer() {}

    static ValidationRules analyze(MethodModel model, ClassOrInterfaceDeclaration owner, MethodDeclaration method) {
        if (!"void".equals(model.getReturnType()) || method.getParameters().size() != 2
                || method.getBody().isEmpty() || !model.getMethodBodyText().contains("rejectValue")
                || !owner.isTopLevelType() || method.isPrivate()
                || model.getDependencies().stream().anyMatch(d -> !d.isMethodParameter())) return null;
        String sink = method.getParameter(1).getNameAsString();
        String api = method.getParameter(1).getTypeAsString();
        String errorsType = frameworkType(model, api, "org.springframework.validation.Errors")
                ? "org.springframework.validation.Errors" : "org.springframework.validation.BindingResult";
        if (!frameworkType(model, api, errorsType)) return null;
        var statements = new ArrayDeque<>(method.getBody().get().getStatements());
        String receiver = method.getParameter(0).getNameAsString();
        String type = method.getParameter(0).getTypeAsString();
        if (Set.of("Object", "java.lang.Object").contains(type)) {
            var target = variable(statements.poll());
            if (target == null || !(target.getInitializer().orElse(null) instanceof CastExpr cast)
                    || !cast.getType().equals(target.getType()) || !named(cast.getExpression(), receiver)) return null;
            receiver = target.getNameAsString();
            type = target.getTypeAsString();
        }
        if (!javax.lang.model.SourceVersion.isName(type) || type.startsWith("java.")) return null;
        var constants = new HashMap<String, Expression>();
        for (var field : owner.getFields()) {
            if (!field.isStatic() || !field.isFinal()) continue;
            for (var v : field.getVariables()) v.getInitializer()
                    .filter(e -> e.isStringLiteralExpr() || e.isIntegerLiteralExpr())
                    .ifPresent(e -> constants.put(v.getNameAsString(), e));
        }
        method.getParameters().forEach(p -> constants.remove(p.getNameAsString()));
        method.findAll(VariableDeclarator.class).forEach(v -> constants.remove(v.getNameAsString()));
        var rules = new ArrayList<Rule>();
        var calls = new HashSet<String>();
        var messages = new HashSet<List<String>>();
        while (!statements.isEmpty()) {
            var local = variable(statements.peek());
            if (local != null) statements.remove();
            if (!(statements.poll() instanceof IfStmt guard)) return null;
            var missing = rejection(guard.getThenStmt(), sink, constants);
            if (missing.isEmpty() || !messages.add(missing)) return null;
            Rule rule = local == null ? required(guard, receiver, missing)
                    : text(model, local, guard, receiver, sink, missing, constants);
            if (rule == null || !calls.add(rule.getter()) || !rule.gate().isEmpty() && !calls.add(rule.gate())
                    || !rule.tooLong().isEmpty() && !messages.add(rule.tooLong()) || rules.size() >= 8) return null;
            rules.add(rule);
        }
        return rules.isEmpty() ? null : new ValidationRules(model.getMethodBodyText(), type, errorsType, rules);
    }

    private static Rule required(IfStmt guard, String receiver, List<String> missing) {
        if (guard.getElseStmt().isPresent() || !(guard.getCondition() instanceof BinaryExpr test)) return null;
        String gate = "";
        if (test.getOperator() == BinaryExpr.Operator.AND) {
            gate = getter(test.getLeft(), receiver);
            if (gate.isEmpty() || !(test.getRight() instanceof BinaryExpr check)) return null;
            test = check;
        }
        if (test.getOperator() != BinaryExpr.Operator.EQUALS) return null;
        String read = test.getRight().isNullLiteralExpr() ? getter(test.getLeft(), receiver)
                : test.getLeft().isNullLiteralExpr() ? getter(test.getRight(), receiver) : "";
        return read.isEmpty() ? null : new Rule(read, gate, false, missing, 0, List.of());
    }

    private static Rule text(MethodModel model, VariableDeclarator local, IfStmt guard, String receiver,
                             String sink, List<String> missing, Map<String, Expression> constants) {
        String read = getter(local.getInitializer().orElse(null), receiver);
        String name = local.getNameAsString();
        if (read.isEmpty() || !Set.of("String", "java.lang.String").contains(local.getTypeAsString())
                || !(guard.getCondition() instanceof UnaryExpr neg) || neg.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || !(neg.getExpression() instanceof MethodCallExpr check) || !check.getNameAsString().equals("hasText")
                || !frameworkType(model, check.getScope().map(Object::toString).orElse(""), "org.springframework.util.StringUtils")
                || check.getArguments().size() != 1 || !named(check.getArgument(0), name)) return null;
        if (guard.getElseStmt().isEmpty()) return new Rule(read, "", true, missing, 0, List.of());
        if (!(guard.getElseStmt().get() instanceof IfStmt limit) || limit.getElseStmt().isPresent()
                || !(limit.getCondition() instanceof BinaryExpr test) || test.getOperator() != BinaryExpr.Operator.GREATER
                || !test.getLeft().toString().equals(name + ".length()")) return null;
        var value = literal(test.getRight(), constants);
        if (!(value instanceof IntegerLiteralExpr n) || !n.getValue().matches("[1-9][0-9]{0,2}")) return null;
        var excessive = rejection(limit.getThenStmt(), sink, constants);
        return excessive.isEmpty() ? null : new Rule(read, "", true, missing, Integer.parseInt(n.getValue()), excessive);
    }

    private static List<String> rejection(Statement statement, String sink, Map<String, Expression> constants) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) statement = block.getStatement(0);
        if (!(statement instanceof ExpressionStmt stmt) || !(stmt.getExpression() instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("rejectValue") || !named(call.getScope().orElse(null), sink)
                || call.getArguments().size() < 2 || call.getArguments().size() > 3) return List.of();
        var result = new ArrayList<String>();
        for (Expression arg : call.getArguments()) {
            if (!(literal(arg, constants) instanceof StringLiteralExpr s)) return List.of();
            result.add(s.toString());
        }
        return result;
    }

    private static Expression literal(Expression expression, Map<String, Expression> constants) {
        return expression instanceof NameExpr n ? constants.get(n.getNameAsString()) : expression;
    }

    private static VariableDeclarator variable(Statement statement) {
        return statement instanceof ExpressionStmt e && e.getExpression() instanceof VariableDeclarationExpr v
                && v.getVariables().size() == 1 ? v.getVariable(0) : null;
    }

    private static String getter(Expression expression, String receiver) {
        if (!(expression instanceof MethodCallExpr call) || !call.getArguments().isEmpty()
                || !named(call.getScope().orElse(null), receiver)) return "";
        String name = call.getNameAsString();
        return name.matches("(?:get|is|has)[A-Z][a-zA-Z0-9_]*") && !name.equals("getClass") ? name : "";
    }

    private static boolean named(Expression expression, String name) {
        return expression instanceof NameExpr ref && ref.getNameAsString().equals(name);
    }

    private static boolean frameworkType(MethodModel model, String type, String qualified) {
        return qualified.equals(type) || qualified.endsWith("." + type) && model.getImports().contains(qualified)
                && !type.contains(".") && !type.equals(model.getClassName())
                && model.getMemberClasses().stream().noneMatch(m -> type.equals(m.name()));
    }
}
