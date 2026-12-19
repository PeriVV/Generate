package com.casc.unittestagent.generator;

import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.List;
import java.util.Set;

/** A single direct attempt, with no work between attempts that could also throw or change the arguments. */
record RetryPattern(MethodCallExpr first, MethodCallExpr last, String caught, int attempts) {
    static RetryPattern parse(String body, boolean command) {
        if (body == null || !body.contains("catch")) return null;
        try {
            var statements = StaticJavaParser.parseBlock(body).getStatements();
            if (statements.isEmpty() || statements.size() > 2) return null;
            if (statements.get(0) instanceof ForStmt loop) return loop(loop, statements, command);
            if (!(statements.get(0) instanceof TryStmt guarded) || !simple(guarded)) return null;
            var block = guarded.getTryBlock().getStatements();
            var recovery = guarded.getCatchClauses().get(0);
            var actions = recovery.getBody().getStatements();
            boolean afterCatch = statements.size() == 2;
            if (actions.size() != (afterCatch ? 0 : 1)) return null;
            var first = call(block, command, afterCatch);
            var last = call(List.of(afterCatch ? statements.get(1) : actions.get(0)), command, false);
            if (first == null || last == null) return null;
            return new RetryPattern(first, last, recovery.getParameter().getTypeAsString(), 2);
        } catch (ParseProblemException | NumberFormatException unsupported) {
            return null;
        }
    }

    /** Only a literal increasing counter and a proven exit on the final failed attempt. */
    private static RetryPattern loop(ForStmt loop, List<Statement> body, boolean command) {
        if (loop.getInitialization().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr vars)
                || vars.getVariables().size() != 1 || !"int".equals(vars.getVariable(0).getTypeAsString())
                || !(vars.getVariable(0).getInitializer().orElse(null) instanceof IntegerLiteralExpr start)
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || !(test.getRight() instanceof IntegerLiteralExpr end)
                || !(loop.getUpdate().get(0) instanceof UnaryExpr step)
                || !Set.of(UnaryExpr.Operator.POSTFIX_INCREMENT, UnaryExpr.Operator.PREFIX_INCREMENT).contains(step.getOperator())
                || !(single(loop.getBody()) instanceof TryStmt guarded) || !simple(guarded)) return null;
        String counter = vars.getVariable(0).getNameAsString();
        if (!named(test.getLeft(), counter) || !named(step.getExpression(), counter)
                || !Set.of(BinaryExpr.Operator.LESS, BinaryExpr.Operator.LESS_EQUALS).contains(test.getOperator()))
            return null;
        int begin = Integer.parseInt(start.getValue());
        int last = Integer.parseInt(end.getValue()) - (test.getOperator() == BinaryExpr.Operator.LESS ? 1 : 0);
        if (begin > 1 || last <= begin || last - begin >= 5) return null;
        var action = call(guarded.getTryBlock().getStatements(), command, true);
        if (action == null) return null;
        var clause = guarded.getCatchClauses().get(0);
        var exit = single(clause.getBody());
        if (!(exit instanceof IfStmt stop) || stop.getElseStmt().isPresent()
                || !(stop.getCondition() instanceof BinaryExpr equality)
                || equality.getOperator() != BinaryExpr.Operator.EQUALS || !named(equality.getLeft(), counter)
                || !Integer.toString(last).equals(equality.getRight().toString())
                || !(single(stop.getThenStmt()) instanceof ThrowStmt rethrow)
                || !named(rethrow.getExpression(), clause.getParameter().getNameAsString())) return null;
        if (body.size() == 2 && !body.get(1).isThrowStmt() && !body.get(1).isReturnStmt()) return null;
        return new RetryPattern(action, action, clause.getParameter().getTypeAsString(), last - begin + 1);
    }

    private static boolean named(Expression expression, String name) {
        return expression instanceof NameExpr n && n.getNameAsString().equals(name);
    }

    private static Statement single(Statement statement) {
        return statement instanceof BlockStmt block && block.getStatements().size() == 1 ? block.getStatement(0) : statement;
    }

    private static boolean simple(TryStmt guarded) {
        return guarded.getResources().isEmpty() && guarded.getFinallyBlock().isEmpty()
                && guarded.getCatchClauses().size() == 1;
    }

    private static MethodCallExpr call(List<Statement> block, boolean command, boolean mustExit) {
        if (command && mustExit) {
            if (block.size() != 2 || !(block.get(1) instanceof ReturnStmt exit) || exit.getExpression().isPresent())
                return null;
        } else if (block.size() != 1) return null;
        var first = block.get(0);
        if (command && first instanceof ExpressionStmt stmt && stmt.getExpression() instanceof MethodCallExpr call)
            return call;
        if (!command && first instanceof ReturnStmt stmt && stmt.getExpression().orElse(null) instanceof MethodCallExpr call)
            return call;
        return null;
    }
}
