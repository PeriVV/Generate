package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.MethodModel.CursorInput;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.Set;

/** Find real, finite cursor fixtures without calling constructors or loading project classes. */
final class CursorInputAnalyzer {
    private CursorInputAnalyzer() {}

    static void collect(MethodModel model, ClassOrInterfaceDeclaration owner, MethodDeclaration method) {
        if (model.getParameters().isEmpty() || model.getParameters().size() > 2
                || model.getBranches().isEmpty() || !owner.isTopLevelType()
                || !(model.getMethodBodyText().contains("hasMoreTokens") || model.getMethodBodyText().contains("hasNext")))
            return;
        var param = model.getParameters().get(0);
        String name = param.getName();
        if (model.getParameters().size() == 2 && !model.getParameters().get(1).getType().equals("int")) return;
        if (model.getDependencies().stream().anyMatch(d -> d.getFieldName().equals(name))) return;
        String type = param.getType().replace(" ", "");
        boolean iterator = type.matches("(java\\.util\\.)?Iterator<(java\\.lang\\.)?String>")
                && jdkType(model, owner, type.substring(0, type.indexOf('<')), "Iterator");
        String separators = " \t\n\r\f";
        boolean retain = false;
        String pushBack = "";
        if (!iterator && !jdkType(model, owner, type, "StringTokenizer")) {
            var nested = owner.getMembers().stream().filter(m -> m.isClassOrInterfaceDeclaration())
                    .map(m -> m.asClassOrInterfaceDeclaration())
                    .filter(c -> type.equals(owner.getNameAsString() + "." + c.getNameAsString())).findFirst().orElse(null);
            if (nested == null || !nested.isStatic() || nested.isPrivate() || nested.isAbstract()
                    || !nested.getTypeParameters().isEmpty() || nested.getExtendedTypes().size() != 1
                    || !jdkType(model, owner, nested.getExtendedTypes().get(0).asString(), "StringTokenizer")
                    || nested.getConstructors().size() != 1 || nested.getMembers().stream().anyMatch(m -> m.isInitializerDeclaration()))
                return;
            var ctor = nested.getConstructors().get(0);
            if (ctor.isPrivate() || ctor.getParameters().size() != 1 || !ctor.getThrownExceptions().isEmpty()
                    || !ctor.getParameter(0).getTypeAsString().equals("String") || ctor.getParameter(0).isVarArgs()
                    || ctor.getBody().getStatements().isEmpty()
                    || !(ctor.getBody().getStatement(0) instanceof ExplicitConstructorInvocationStmt init)
                    || init.isThis() || init.getArguments().isEmpty() || init.getArguments().size() > 3) return;
            String input = ctor.getParameter(0).getNameAsString();
            if (!init.getArguments().get(0).toString().equals(input)) return;
            if (init.getArguments().size() > 1) {
                if (!(init.getArguments().get(1) instanceof StringLiteralExpr literal)) return;
                separators = literal.asString();
            }
            if (init.getArguments().size() == 3) {
                if (!(init.getArguments().get(2) instanceof BooleanLiteralExpr flag)) return;
                retain = flag.getValue();
            }
            for (var stmt : ctor.getBody().getStatements().stream().skip(1).toList()) {
                if (!(stmt instanceof ExpressionStmt e) || !(e.getExpression() instanceof AssignExpr a)
                        || a.getOperator() != AssignExpr.Operator.ASSIGN || !a.getValue().toString().equals(input)
                        || !simpleField(a.getTarget())) return;
            }
            if (nested.getFields().stream().flatMap(f -> f.getVariables().stream())
                    .anyMatch(v -> v.getInitializer().filter(i -> !i.isLiteralExpr()).isPresent())) return;
            if (!nested.getMethodsByName("nextToken").isEmpty() || !nested.getMethodsByName("hasMoreTokens").isEmpty()) {
                pushBack = pushBack(nested);
                if (pushBack.isEmpty()) return;
            }
        }
        String helper = "", field = "", resolver = "";
        for (var call : method.findAll(MethodCallExpr.class)) {
            if (call.getScope().isPresent() || call.getArguments().isEmpty()
                    || !call.getArgument(0).toString().equals(name + (iterator ? ".next()" : ".nextToken()"))) continue;
            var candidates = owner.getMethodsByName(call.getNameAsString());
            if (candidates.size() != 1 || !helper.isEmpty()) return;
            var delegate = candidates.get(0);
            if (delegate.getParameters().size() != call.getArguments().size() || delegate.isStatic()
                    || !delegate.getParameter(0).getTypeAsString().equals("String")
                    || !delegate.getTypeAsString().equals("Class<?>") || delegate.getBody().isEmpty()) continue;
            var body = delegate.getBody().get();
            if (body.getStatements().size() == 1 && body.getStatement(0) instanceof TryStmt attempt
                    && attempt.getResources().isEmpty() && attempt.getFinallyBlock().isEmpty()) body = attempt.getTryBlock();
            if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt ret)
                    || !(ret.getExpression().orElse(null) instanceof MethodCallExpr lookup)
                    || lookup.getArguments().size() != 1 || !lookup.getArgument(0).toString().equals(delegate.getParameter(0).getNameAsString())
                    || lookup.getScope().isEmpty() || !simpleField(lookup.getScope().get())) continue;
            String receiver = lookup.getScope().get().toString();
            if (delegate.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(receiver))) continue;
            helper = call.getNameAsString();
            field = receiver.replaceFirst("^this\\.", "");
            resolver = lookup.getNameAsString();
        }
        model.setCursorInput(new CursorInput(name, iterator, separators, retain, pushBack, helper, field, resolver));
    }

    private static boolean jdkType(MethodModel method, ClassOrInterfaceDeclaration owner, String type, String simple) {
        if (type.equals("java.util." + simple)) return true;
        return type.equals(simple) && method.getImports().stream().anyMatch(Set.of("java.util." + simple, "java.util.*")::contains)
                && method.getImports().stream().noneMatch(i -> i.endsWith("." + simple) && !i.equals("java.util." + simple))
                && owner.findCompilationUnit().orElseThrow().getTypes().stream().noneMatch(t -> simple.equals(t.getNameAsString()))
                && owner.getMembers().stream().noneMatch(m -> m.isTypeDeclaration()
                && m.asTypeDeclaration().getNameAsString().equals(simple));
    }

    private static boolean simpleField(Expression e) {
        return e instanceof NameExpr || e instanceof FieldAccessExpr field && field.getScope().isThisExpr();
    }

    /** Only accept the one-slot lookahead variant which otherwise reads from the JDK tokenizer. */
    private static String pushBack(ClassOrInterfaceDeclaration nested) {
        var checks = nested.getMethodsByName("hasMoreTokens");
        var reads = nested.getMethodsByName("nextToken");
        if (checks.size() != 1 || reads.size() != 1 || checks.get(0).getBody().isEmpty() || reads.get(0).getBody().isEmpty())
            return "";
        var test = checks.get(0).getBody().get();
        var next = reads.get(0).getBody().get();
        if (test.getStatements().size() != 1 || !(test.getStatement(0) instanceof ReturnStmt returned)
                || !(returned.getExpression().orElse(null) instanceof BinaryExpr or) || or.getOperator() != BinaryExpr.Operator.OR
                || !or.getRight().toString().equals("super.hasMoreTokens()")
                || next.getStatements().size() != 3 || !(next.getStatement(1) instanceof IfStmt branch)
                || !branch.getThenStmt().isBlockStmt() || branch.getElseStmt().isEmpty()
                || !(next.getStatement(2) instanceof ReturnStmt result) || result.getExpression().isEmpty()) return "";
        Expression condition = or.getLeft();
        while (condition.isEnclosedExpr()) condition = condition.asEnclosedExpr().getInner();
        if (!(condition instanceof BinaryExpr check) || check.getOperator() != BinaryExpr.Operator.NOT_EQUALS
                || !check.getRight().isNullLiteralExpr() || !check.getLeft().isNameExpr()
                || !branch.getCondition().equals(condition)) return "";
        String slot = check.getLeft().toString(), local = result.getExpression().get().toString();
        if (nested.getFieldByName(slot).stream().flatMap(f -> f.getVariables().stream())
                .noneMatch(v -> v.getNameAsString().equals(slot) && v.getInitializer().isEmpty())) return "";
        var then = branch.getThenStmt().asBlockStmt().getStatements();
        if (then.size() != 2 || !then.get(0).toString().equals(local + " = " + slot + ";")
                || !then.get(1).toString().equals(slot + " = null;")) return "";
        var other = branch.getElseStmt().get();
        if (!other.isBlockStmt() || other.asBlockStmt().getStatements().isEmpty()
                || !other.asBlockStmt().getStatement(0).toString().equals(local + " = super.nextToken();")) return "";
        for (var stmt : other.asBlockStmt().getStatements().stream().skip(1).toList()) {
            if (stmt.toString().equals(local + " = " + local + ".trim();")) continue;
            if (!(stmt instanceof ExpressionStmt expr) || !(expr.getExpression() instanceof AssignExpr a)
                    || a.getOperator() != AssignExpr.Operator.PLUS || !a.getTarget().isNameExpr()
                    || !a.getValue().toString().equals(local + ".length()")) return "";
        }
        for (var m : nested.getMethods()) {
            if (m.isStatic() || m.isPrivate() || m.getParameters().size() != 1 || m.getBody().isEmpty()
                    || !m.getParameter(0).getTypeAsString().equals("String")) continue;
            var stmts = m.getBody().get().getStatements();
            if (stmts.size() == 1 && stmts.get(0) instanceof ExpressionStmt stmt
                    && stmt.getExpression().toString().equals(slot + " = " + m.getParameter(0).getNameAsString()))
                return m.getNameAsString();
        }
        return "";
    }
}
