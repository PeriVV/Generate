package com.casc.unittestagent.parser;

import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Evaluates only conditions established by literals, stable parameters, or a simple resolved return. */
final class SourcePathConditions {
    private static final Object UNKNOWN = new Object();
    private static final int MAX_RETURN_CALL_DEPTH = 2;

    record Required(PsiExpression expression, boolean outcome) { }
    record Binding(Object value, String entryParameter) { }

    private final PsiClass owner;
    private final Map<PsiMethod, List<PsiParameter>> stableParameters = new LinkedHashMap<>();

    SourcePathConditions(PsiClass owner) {
        this.owner = owner;
    }

    Map<PsiParameter, Binding> entryBindings(PsiMethod entry) {
        var bindings = new LinkedHashMap<PsiParameter, Binding>();
        for (PsiParameter parameter : stableParameters(entry)) {
            bindings.put(parameter, new Binding(UNKNOWN, parameter.getName()));
        }
        return bindings;
    }

    Map<PsiParameter, Binding> callBindings(PsiMethod callee, PsiMethodCallExpression call,
                                           Map<PsiParameter, Binding> caller, int depth) {
        var bindings = new LinkedHashMap<PsiParameter, Binding>();
        PsiExpression[] arguments = call.getArgumentList().getExpressions();
        var parameters = callee.getParameterList();
        for (PsiParameter parameter : stableParameters(callee)) {
            int index = parameters.getParameterIndex(parameter);
            if (parameter.isVarArgs() || index < 0 || index >= arguments.length) continue;
            PsiExpression argument = arguments[index];
            bindings.put(parameter, new Binding(value(argument, caller, depth), entryParameter(argument, caller)));
        }
        return bindings;
    }

    String entryParameter(PsiExpression expression, Map<PsiParameter, Binding> bindings) {
        Binding binding = binding(expression, bindings);
        return binding == null ? "" : binding.entryParameter();
    }

    Boolean truth(PsiExpression expression, Map<PsiParameter, Binding> bindings) {
        Object result = value(expression, bindings, 0);
        return result instanceof Boolean truth ? truth : null;
    }

    private List<PsiParameter> stableParameters(PsiMethod method) {
        return stableParameters.computeIfAbsent(method, current -> {
            var stable = new ArrayList<>(List.of(current.getParameterList().getParameters()));
            if (current.getBody() != null) {
                for (PsiReferenceExpression reference : PsiTreeUtil.findChildrenOfType(current.getBody(), PsiReferenceExpression.class)) {
                    if (PsiUtil.isAccessedForWriting(reference) && reference.resolve() instanceof PsiParameter parameter)
                        stable.remove(parameter);
                }
            }
            return stable;
        });
    }

    private static Binding binding(PsiExpression expression, Map<PsiParameter, Binding> bindings) {
        return PsiUtil.skipParenthesizedExprDown(expression) instanceof PsiReferenceExpression reference
                && reference.resolve() instanceof PsiParameter parameter ? bindings.get(parameter) : null;
    }

    private Object value(PsiExpression expression, Map<PsiParameter, Binding> bindings, int depth) {
        PsiExpression term = PsiUtil.skipParenthesizedExprDown(expression);
        if (term == null) return UNKNOWN;
        Binding binding = binding(term, bindings);
        if (binding != null) return binding.value();
        if (term instanceof PsiLiteralExpression literal && "null".equals(literal.getText())) return null;
        if (term instanceof PsiTypeCastExpression cast && !(cast.getType() instanceof PsiPrimitiveType)
                && value(cast.getOperand(), bindings, depth) == null) return null;
        if (term instanceof PsiPrefixExpression prefix && prefix.getOperationTokenType() == JavaTokenType.EXCL
                && value(prefix.getOperand(), bindings, depth) instanceof Boolean truth) return !truth;
        if (term instanceof PsiPolyadicExpression logical) {
            var operation = logical.getOperationTokenType();
            if (operation == JavaTokenType.ANDAND || operation == JavaTokenType.OROR) {
                boolean decisive = operation == JavaTokenType.OROR;
                boolean unknown = false;
                for (PsiExpression operand : logical.getOperands()) {
                    if (value(operand, bindings, depth) instanceof Boolean truth) {
                        if (truth == decisive) return decisive;
                    } else {
                        unknown = true;
                    }
                }
                return unknown ? UNKNOWN : !decisive;
            }
        }
        if (term instanceof PsiBinaryExpression binary) {
            Object result = compare(binary, bindings, depth);
            if (result != UNKNOWN) return result;
        }
        if (term instanceof PsiConditionalExpression conditional
                && value(conditional.getCondition(), bindings, depth) instanceof Boolean truth) {
            return value(truth ? conditional.getThenExpression() : conditional.getElseExpression(), bindings, depth);
        }
        if (term instanceof PsiMethodCallExpression call && depth < MAX_RETURN_CALL_DEPTH) {
            PsiMethod callee = call.resolveMethod();
            if (callee != null && owner.equals(callee.getContainingClass()) && isFixedDispatch(callee, call)
                    && callee.getBody() != null && callee.getBody().getStatements().length == 1
                    && callee.getBody().getStatements()[0] instanceof PsiReturnStatement returned) {
                return value(returned.getReturnValue(), callBindings(callee, call, bindings, depth + 1), depth + 1);
            }
        }
        Object constant = JavaPsiFacade.getInstance(term.getProject()).getConstantEvaluationHelper().computeConstantExpression(term);
        return constant == null ? UNKNOWN : constant;
    }

    private Object compare(PsiBinaryExpression binary, Map<PsiParameter, Binding> bindings, int depth) {
        var op = binary.getOperationTokenType();
        boolean equality = op == JavaTokenType.EQEQ || op == JavaTokenType.NE;
        if (!equality && op != JavaTokenType.LT && op != JavaTokenType.LE
                && op != JavaTokenType.GT && op != JavaTokenType.GE) return UNKNOWN;
        Object left = value(binary.getLOperand(), bindings, depth);
        Object right = value(binary.getROperand(), bindings, depth);
        if (left == UNKNOWN || right == UNKNOWN) return UNKNOWN;
        if (binary.getROperand() == null) return UNKNOWN;
        PsiType leftType = binary.getLOperand().getType();
        PsiType rightType = binary.getROperand().getType();
        boolean primitiveComparison = isPrimitiveValue(leftType) || isPrimitiveValue(rightType);
        if (equality && (left == null || right == null)) {
            return primitiveComparison ? UNKNOWN : (left == right) == (op == JavaTokenType.EQEQ);
        }
        if (primitiveComparison) {
            if (equality && left instanceof Boolean && right instanceof Boolean)
                return left.equals(right) == (op == JavaTokenType.EQEQ);
            Long a = integralValue(left, leftType);
            Long b = integralValue(right, rightType);
            if (a != null && b != null) {
                int order = a.compareTo(b);
                if (equality) return (order == 0) == (op == JavaTokenType.EQEQ);
                if (op == JavaTokenType.LT) return order < 0;
                if (op == JavaTokenType.LE) return order <= 0;
                if (op == JavaTokenType.GT) return order > 0;
                return order >= 0;
            }
        }
        return UNKNOWN;
    }

    private static boolean isPrimitiveValue(PsiType type) {
        return type instanceof PsiPrimitiveType && !PsiType.NULL.equals(type);
    }

    private static Long integralValue(Object value, PsiType type) {
        PsiType primitive = type instanceof PsiPrimitiveType ? type : PsiPrimitiveType.getUnboxedType(type);
        if (primitive == null || !List.of(PsiType.BYTE, PsiType.SHORT, PsiType.CHAR, PsiType.INT, PsiType.LONG).contains(primitive))
            return null;
        if (value instanceof Character character) return (long) character;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return ((Number) value).longValue();
        return null;
    }

    private boolean isFixedDispatch(PsiMethod callee, PsiMethodCallExpression call) {
        if (callee.hasModifierProperty(PsiModifier.STATIC)) return true;
        PsiExpression qualifier = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
        return (qualifier == null || qualifier instanceof PsiThisExpression self && self.getQualifier() == null)
                && (callee.hasModifierProperty(PsiModifier.PRIVATE) || callee.hasModifierProperty(PsiModifier.FINAL)
                    || owner.hasModifierProperty(PsiModifier.FINAL));
    }
}
