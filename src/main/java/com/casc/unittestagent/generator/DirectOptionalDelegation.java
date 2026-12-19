package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Optional;

/** 只有直接透传的调用，才可以用同一个 Mock 同时证明 Optional 的有值和空值路径。 */
record DirectOptionalDelegation(DependencyModel dependency, String call) {
    static Optional<DirectOptionalDelegation> find(MethodModel method) {
        String type = method.getReturnType();
        if (type == null || !type.startsWith("Optional<") || type.contains("?")
                || method.getMethodBodyText() == null || method.getDependencies().isEmpty()) return Optional.empty();
        try {
            var body = StaticJavaParser.parseBlock(method.getMethodBodyText());
            if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt returned))
                return Optional.empty();
            Expression value = returned.getExpression().orElse(null);
            while (value != null && value.isEnclosedExpr()) value = value.asEnclosedExpr().getInner();
            if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) return Optional.empty();
            return resolve(method, call);
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    static Optional<DirectOptionalDelegation> resolve(MethodModel method, MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getTypeArguments().isPresent()) return Optional.empty();
        if (method.getCallContexts().stream().anyMatch(c -> ("STATIC_CALL".equals(c.getKind()) || "UNMOCKABLE_CALL".equals(c.getKind()))
                && call.toString().equals(c.getExpression()))) return Optional.empty();
        var receiver = call.getScope().get();
        String name;
        if (receiver.isNameExpr()) name = receiver.asNameExpr().getNameAsString();
        else if (receiver instanceof FieldAccessExpr field && field.getScope().isThisExpr()
                && field.getScope().asThisExpr().getTypeName().isEmpty()) name = field.getNameAsString();
        else return Optional.empty();

        // Do not copy a production local, helper or side effect into the test's when(...).
        for (var argument : call.getArguments()) {
            if (argument.isLiteralExpr()) continue;
            if (!argument.isNameExpr() || method.getParameters().stream()
                    .noneMatch(p -> p.getName().equals(argument.asNameExpr().getNameAsString()))) return Optional.empty();
        }
        boolean parameter = method.getParameters().stream().anyMatch(p -> p.getName().equals(name));
        if (parameter && !receiver.isNameExpr()) return Optional.empty();
        String invocation = call.clone().removeScope().toString();
        return method.getDependencies().stream()
                .filter(d -> name.equals(d.getFieldName()) && d.isMethodParameter() == parameter
                        && !d.isInternallyOwned() && d.getCallExpressions().contains(invocation))
                .findFirst().map(d -> new DirectOptionalDelegation(d, invocation));
    }
}
