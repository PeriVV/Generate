package com.casc.unittestagent.validation;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithBody;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Reaching definitions for the straight-line portions of one test or fixture method. */
final class TestValueFlow {
    private final MethodDeclaration method;
    private final Map<String, VariableDeclarator> fields;
    private final Map<String, List<VariableDeclarator>> locals = new HashMap<>();
    private final Map<Binding, List<Write>> writes = new HashMap<>();
    private final Map<Binding, String> declaredTypes = new HashMap<>();
    private final List<Parameter> parameters;

    TestValueFlow(MethodDeclaration method, Map<String, VariableDeclarator> fields) {
        this.method = method;
        this.fields = fields;
        this.parameters = method.findAll(Parameter.class);
        fields.values().forEach(field -> declaredTypes.put(fieldBinding(field.getNameAsString()), field.getTypeAsString()));
        parameters.forEach(parameter -> declaredTypes.put(new Binding(parameter.getNameAsString(),
                parameter.getBegin().orElse(null), false), parameter.getTypeAsString()));
        for (var variable : method.findAll(VariableDeclarator.class)) {
            if (!inMethod(variable) || variable.getParentNode().orElse(null) instanceof FieldDeclaration) continue;
            declaredTypes.put(binding(variable), variable.getTypeAsString());
            locals.computeIfAbsent(variable.getNameAsString(), name -> new ArrayList<>()).add(variable);
        }
        for (var declarations : locals.values()) {
            for (var variable : declarations) {
                addWrite(binding(variable), variable, variable.getInitializer().orElse(null));
            }
        }
        for (var assignment : method.findAll(AssignExpr.class)) {
            if (!inMethod(assignment)) continue;
            Expression target = assignment.getTarget();
            if (target.isArrayAccessExpr()) target = target.asArrayAccessExpr().getName();
            addWrite(binding(target), assignment, assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && !assignment.getTarget().isArrayAccessExpr() ? assignment.getValue() : null);
        }
        for (var unary : method.findAll(UnaryExpr.class)) {
            if (inMethod(unary)) {
                switch (unary.getOperator()) {
                    case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT ->
                            addWrite(binding(unary.getExpression()), unary, null);
                    default -> { }
                }
            }
        }
        writes.values().forEach(list -> list.sort(Comparator.comparing(write -> write.node().getEnd().orElseThrow())));
    }

    Binding binding(Expression expression) {
        while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
        if (expression.isFieldAccessExpr()) {
            var field = expression.asFieldAccessExpr();
            if (field.getScope().isThisExpr() && field.getScope().asThisExpr().getTypeName().isEmpty()) {
                return fieldBinding(field.getNameAsString());
            }
            return null;
        }
        if (!expression.isNameExpr()) return null;
        String name = expression.asNameExpr().getNameAsString();
        VariableDeclarator closest = null;
        for (var local : locals.getOrDefault(name, List.of())) {
            var declaration = local.getParentNode().flatMap(Node::getParentNode).orElse(method);
            Node scope = declaration;
            if (declaration instanceof ExpressionStmt) scope = declaration.getParentNode().orElse(method);
            if (scope.isAncestorOf(expression) && before(local.getName(), expression)
                    && (closest == null || before(closest.getName(), local.getName()))) {
                closest = local;
            }
        }
        if (closest != null) return binding(closest);
        for (var parameter : parameters) {
            if (parameter.getNameAsString().equals(name)
                    && parameter.getParentNode().orElseThrow().isAncestorOf(expression)) {
                return new Binding(name, parameter.getBegin().orElse(null), false);
            }
        }
        return fieldBinding(name);
    }

    private Binding fieldBinding(String name) {
        var field = fields.get(name);
        return new Binding(name, field == null ? null : field.getBegin().orElse(null), true);
    }

    String declaredType(Binding binding) {
        return declaredTypes.get(binding);
    }

    private static Binding binding(VariableDeclarator variable) {
        return new Binding(variable.getNameAsString(), variable.getBegin().orElse(null), false);
    }

    private void addWrite(Binding binding, Node node, Expression value) {
        if (binding != null && node.getEnd().isPresent()) {
            writes.computeIfAbsent(binding, ignored -> new ArrayList<>()).add(new Write(node, value));
        }
    }

    Write latestWrite(Binding binding, Node use) {
        var candidates = writes.getOrDefault(binding, List.of());
        for (int i = candidates.size() - 1; i >= 0; i--) {
            if (before(candidates.get(i).node(), use)) return candidates.get(i);
        }
        return null;
    }

    Expression valueAt(Binding binding, Node use) {
        Write write = latestWrite(binding, use);
        return write != null && reaches(write.node(), use) ? write.value() : null;
    }

    List<Write> writesTo(Binding binding) {
        return writes.getOrDefault(binding, List.of());
    }

    boolean sameValue(Expression left, Expression right) {
        Binding binding = binding(left);
        return binding != null && binding.equals(binding(right)) && latestWrite(binding, left) == latestWrite(binding, right);
    }

    boolean inMethod(Node node) {
        return node.findAncestor(MethodDeclaration.class).orElse(null) == method;
    }

    static boolean before(Node first, Node second) {
        return first.getEnd().isPresent() && second.getBegin().isPresent()
                && first.getEnd().orElseThrow().isBefore(second.getBegin().orElseThrow());
    }

    static boolean reaches(Node effect, Node use) {
        if (!before(effect, use)) return false;
        Node child = effect;
        for (Node parent = child.getParentNode().orElse(null); parent != null && !(parent instanceof MethodDeclaration);
             child = parent, parent = parent.getParentNode().orElse(null)) {
            if ((parent instanceof IfStmt || parent instanceof ConditionalExpr || parent instanceof SwitchEntry
                    || parent instanceof TryStmt || parent instanceof CatchClause || parent instanceof NodeWithBody<?>
                    || parent instanceof LambdaExpr || parent instanceof BinaryExpr binary
                    && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR))
                    && !child.isAncestorOf(use) && child != use) {
                return false;
            }
        }
        return true;
    }

    record Binding(String name, Position declaration, boolean field) { }

    record Write(Node node, Expression value) { }
}
