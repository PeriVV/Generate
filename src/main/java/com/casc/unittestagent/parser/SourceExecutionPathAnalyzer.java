package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.SourceExecutionPaths;
import com.casc.unittestagent.model.SourceExecutionPaths.Kind;
import com.casc.unittestagent.model.SourceExecutionPaths.ParameterMinimum;
import com.casc.unittestagent.model.SourceExecutionPaths.Path;
import com.casc.unittestagent.parser.SourcePathConditions.Binding;
import com.casc.unittestagent.parser.SourcePathConditions.Required;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;

import java.util.*;

/** Collects bounded, resolved source paths through the target and its same-instance helpers. */
public final class SourceExecutionPathAnalyzer {
    private static final int MAX_VISITS = 12;
    private static final int MAX_CALL_DEPTH = 2;
    private static final int MAX_NODES_PER_METHOD = 1800;
    private static final int MAX_EXCEPTION_PATHS = 5;
    private static final int MAX_BRANCH_PATHS = 128;

    private record Visit(PsiMethod method, List<PsiMethod> stack, String route,
                         List<String> conditions, Map<PsiParameter, Binding> bindings,
                         boolean exceptionCanPropagate, boolean unconditional) { }

    public record CoverageRoute(String location, List<String> conditions, int callDepth,
                                List<List<String>> branchAlternatives) { }

    private final Document document;
    private final PsiClass owner;
    private final SourcePathConditions evaluator;
    private final Set<Integer> requestedLines;
    private final Deque<Visit> pending = new ArrayDeque<>();
    private final Set<Path> exceptions = new LinkedHashSet<>();
    private final Set<Path> branches = new LinkedHashSet<>();
    private final Map<PsiField, List<String>> callsByField = new LinkedHashMap<>();
    private final Map<String, ParameterMinimum> parameterMinimums = new LinkedHashMap<>();
    private final Set<String> frameworkFacts = new LinkedHashSet<>();
    private final Map<Integer, CoverageRoute> coverageRoutes = new LinkedHashMap<>();

    private SourceExecutionPathAnalyzer(PsiMethod target, Set<Integer> requestedLines) {
        document = PsiDocumentManager.getInstance(target.getProject()).getDocument(target.getContainingFile());
        owner = target.getContainingClass();
        evaluator = new SourcePathConditions(owner);
        this.requestedLines = requestedLines;
        pending.add(new Visit(target, List.of(target), target.getName(), List.of(),
                evaluator.entryBindings(target), true, true));
    }

    public static SourceExecutionPaths analyze(PsiMethod target) {
        if (target == null || target.getBody() == null || target.getContainingClass() == null) {
            return SourceExecutionPaths.EMPTY;
        }
        return new SourceExecutionPathAnalyzer(target, Set.of()).collect();
    }

    public static Map<Integer, CoverageRoute> coverageRoutes(PsiMethod entry, Set<Integer> lines) {
        if (lines.isEmpty() || entry.getBody() == null || entry.getContainingClass() == null) return Map.of();
        var analyzer = new SourceExecutionPathAnalyzer(entry, lines);
        analyzer.scanRoutes();
        Map<Integer, CoverageRoute> result = new LinkedHashMap<>();
        analyzer.coverageRoutes.forEach((line, route) -> {
            var alternatives = analyzer.branches.stream()
                    .filter(path -> path.sourceLine() == line && path.location().equals(route.location()))
                    .map(Path::conditions).distinct().toList();
            result.put(line, new CoverageRoute(route.location(), route.conditions(), route.callDepth(), alternatives));
        });
        return result;
    }

    private void scanRoutes() {
        for (int visited = 0; visited < MAX_VISITS && !pending.isEmpty(); visited++) {
            scan(pending.removeFirst());
        }
    }

    private SourceExecutionPaths collect() {
        scanRoutes();
        List<Path> paths = new ArrayList<>(exceptions);
        paths.addAll(branches);
        List<String> interactionFacts = new ArrayList<>(frameworkFacts);
        callsByField.entrySet().stream()
                .filter(entry -> entry.getValue().size() > 1 || entry.getValue().get(0).contains(" → "))
                .limit(8)
                .map(entry -> "协作者 " + entry.getKey().getName() + " 的源码调用位置："
                        + String.join(" / ", entry.getValue().stream().limit(5).toList()))
                .forEach(interactionFacts::add);
        return new SourceExecutionPaths(paths, interactionFacts, new ArrayList<>(parameterMinimums.values()));
    }

    private void scan(Visit visit) {
        PsiCodeBlock body = visit.method().getBody();
        if (body == null) return;
        Deque<PsiElement> nodes = new ArrayDeque<>();
        nodes.push(body);
        for (int visited = 0; visited < MAX_NODES_PER_METHOD && !nodes.isEmpty(); visited++) {
            ProgressManager.checkCanceled();
            PsiElement element = nodes.pop();
            if (element instanceof PsiLambdaExpression || element instanceof PsiClass) continue;
            if (!requestedLines.isEmpty() && (element instanceof PsiStatement || element instanceof PsiExpression)
                    && requestedLines.contains(sourceLine(element))) {
                recordCoverageRoute(visit, body, element);
            }
            if (element instanceof PsiMethodCallExpression call) {
                inspectCall(visit, body, call);
            } else if (element instanceof PsiThrowStatement statement && visit.stack().size() > 1
                    && canPropagate(visit, body, statement) && statement.getException() != null) {
                addException(visit, statement, conditions(visit, body, statement, List.of()), List.of(),
                        "抛出 " + snippet(statement.getException()));
            } else if (element instanceof PsiConditionalExpression conditional) {
                inspectConditional(visit, body, conditional);
            } else if (element instanceof PsiPolyadicExpression logical && isShortCircuit(logical)) {
                inspectShortCircuit(visit, body, logical);
            }
            PsiElement[] children = element.getChildren();
            for (int i = children.length - 1; i >= 0; i--) nodes.push(children[i]);
        }
    }

    private void recordCoverageRoute(Visit visit, PsiCodeBlock body, PsiElement element) {
        List<String> guards = conditions(visit, body, element, List.of());
        if (guards == null) return;
        var route = new CoverageRoute(location(visit, element), guards, visit.stack().size() - 1, List.of());
        coverageRoutes.merge(sourceLine(element), route, (first, second) ->
                second.callDepth() < first.callDepth()
                        || second.callDepth() == first.callDepth() && second.conditions().size() < first.conditions().size()
                        ? second : first);
    }

    private void inspectCall(Visit visit, PsiCodeBlock body, PsiMethodCallExpression call) {
        PsiMethod resolved = call.resolveMethod();
        if (resolved == null || resolved.getContainingClass() == null) return;
        List<String> guards = conditions(visit, body, call, List.of());
        if (guards == null) return;
        PsiExpression receiver = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
        if ("java.util.Optional".equals(resolved.getContainingClass().getQualifiedName())
                && "orElseThrow".equals(resolved.getName()) && receiver != null && canPropagate(visit, body, call)) {
            PsiExpression[] arguments = call.getArgumentList().getExpressions();
            String effect = arguments.length == 0 ? "抛出 java.util.NoSuchElementException"
                    : "按异常 supplier " + snippet(arguments[0]) + " 核验实际抛出的异常";
            addException(visit, call, guards, List.of(snippet(receiver) + " 返回 Optional.empty()"), effect);
        }
        inspectPageRequest(visit, body, call, resolved, guards);
        if (receiver instanceof PsiReferenceExpression reference && reference.resolve() instanceof PsiField field
                && owner.equals(field.getContainingClass()) && !field.hasModifierProperty(PsiModifier.STATIC)
                && isCurrentInstance(reference.getQualifierExpression())) {
            callsByField.computeIfAbsent(field, ignored -> new ArrayList<>()).add(location(visit, call)
                    + " " + snippet(call) + (guards.isEmpty() ? "" : "，外层条件 " + guards)
                    + (call.getParent() instanceof PsiExpressionStatement && !PsiType.VOID.equals(resolved.getReturnType())
                    ? "，返回值未被接收" : ""));
        }
        if (visit.stack().size() > MAX_CALL_DEPTH || pending.size() >= MAX_VISITS
                || !owner.equals(resolved.getContainingClass()) || resolved.getBody() == null
                || visit.stack().contains(resolved) || !isSameInstanceCall(receiver, resolved)) return;
        List<PsiMethod> stack = new ArrayList<>(visit.stack());
        stack.add(resolved);
        pending.addLast(new Visit(resolved, List.copyOf(stack), visit.route() + " → " + snippet(call),
                guards, evaluator.callBindings(resolved, call, visit.bindings(), 0), canPropagate(visit, body, call),
                visit.unconditional() && guards.isEmpty() && straightLine(body, call)));
    }

    private void inspectPageRequest(Visit visit, PsiCodeBlock body, PsiMethodCallExpression call,
                                    PsiMethod resolved, List<String> guards) {
        if (!"org.springframework.data.domain.PageRequest".equals(resolved.getContainingClass().getQualifiedName())
                || !resolved.hasModifierProperty(PsiModifier.STATIC)) return;
        PsiParameter[] parameters = resolved.getParameterList().getParameters();
        boolean sizeOnly = "ofSize".equals(resolved.getName()) && parameters.length == 1;
        boolean pageAndSize = "of".equals(resolved.getName()) && parameters.length >= 2
                && PsiType.INT.equals(parameters[1].getType());
        if ((!sizeOnly && !pageAndSize) || !PsiType.INT.equals(parameters[0].getType())) return;

        frameworkFacts.add("Spring Data " + snippet(call)
                + " 要求页码 >= 0、页大小 >= 1。PageImpl 的非空分页在 offset + pageSize > total 时会用 "
                + "offset + 内容条数调整总数。构造最后一页时令 total 等于 offset + 内容条数。");
        if (!visit.unconditional() || !guards.isEmpty() || !straightLine(body, call)) return;
        PsiExpression[] arguments = call.getArgumentList().getExpressions();
        for (int index = 0; index < (sizeOnly ? 1 : 2) && index < arguments.length; index++) {
            int minimum = sizeOnly || index == 1 ? 1 : 0;
            String name = evaluator.entryParameter(arguments[index], visit.bindings());
            if (name.isBlank() || !signedPageParameter(visit.stack().get(0), name)) continue;
            var bound = new ParameterMinimum(name, minimum, location(visit, call) + " · " + snippet(call));
            parameterMinimums.merge(name, bound, (first, second) -> first.minimum() >= second.minimum() ? first : second);
            addException(visit, call, guards, List.of(name + " == " + (minimum - 1)),
                    "验证其余分页参数合法时，Spring Data 抛出 IllegalArgumentException");
        }
    }

    private static boolean signedPageParameter(PsiMethod entry, String name) {
        return Arrays.stream(entry.getParameterList().getParameters()).anyMatch(p -> name.equals(p.getName())
                && Set.of("int", "short", "byte", "java.lang.Integer", "java.lang.Short", "java.lang.Byte")
                    .contains(p.getType().getCanonicalText()));
    }

    private static boolean straightLine(PsiCodeBlock body, PsiElement site) {
        for (PsiElement child = site, parent = site.getParent(); parent != null; child = parent, parent = parent.getParent()) {
            if (parent instanceof PsiIfStatement || parent instanceof PsiLoopStatement || parent instanceof PsiTryStatement
                    || parent instanceof PsiConditionalExpression || parent instanceof PsiSwitchBlock) return false;
            if (parent instanceof PsiCodeBlock && child instanceof PsiStatement statement) {
                for (PsiElement earlier = statement.getPrevSibling(); earlier != null; earlier = earlier.getPrevSibling()) {
                    if (earlier instanceof PsiStatement
                            && PsiTreeUtil.findChildOfType(earlier, PsiReturnStatement.class, false) != null) return false;
                }
            }
            if (parent == body) break;
        }
        return true;
    }

    private boolean isSameInstanceCall(PsiExpression receiver, PsiMethod resolved) {
        return isCurrentInstance(receiver)
                || resolved.hasModifierProperty(PsiModifier.STATIC)
                && receiver instanceof PsiReferenceExpression reference && owner.equals(reference.resolve());
    }

    private static boolean isCurrentInstance(PsiExpression receiver) {
        return receiver == null || receiver instanceof PsiThisExpression self && self.getQualifier() == null;
    }

    private static boolean canPropagate(Visit visit, PsiCodeBlock body, PsiElement site) {
        if (!visit.exceptionCanPropagate()) return false;
        for (PsiElement parent = site.getParent(); parent != null && parent != body; parent = parent.getParent()) {
            if (parent instanceof PsiTryStatement) return false;
        }
        return true;
    }

    private void inspectConditional(Visit visit, PsiCodeBlock body, PsiConditionalExpression expression) {
        PsiExpression condition = PsiUtil.skipParenthesizedExprDown(expression.getCondition());
        if (condition == null || condition instanceof PsiPolyadicExpression logical && isShortCircuit(logical)) return;
        addBranch(visit, body, expression, List.of(new Required(condition, true)),
                "选择表达式 " + snippet(expression.getThenExpression()));
        addBranch(visit, body, expression, List.of(new Required(condition, false)),
                "选择表达式 " + snippet(expression.getElseExpression()));
    }

    private void inspectShortCircuit(Visit visit, PsiCodeBlock body, PsiPolyadicExpression expression) {
        PsiExpression[] operands = expression.getOperands();
        if (operands.length < 2 || operands.length > 4) return;
        boolean decisive = expression.getOperationTokenType() == JavaTokenType.OROR;
        List<Required> prefix = new ArrayList<>();
        for (PsiExpression operand : operands) {
            List<Required> path = new ArrayList<>(prefix);
            path.add(new Required(operand, decisive));
            addBranch(visit, body, expression, path, "逻辑表达式取 " + decisive + "，之后的操作数不求值");
            prefix.add(new Required(operand, !decisive));
        }
        addBranch(visit, body, expression, prefix, "所有操作数均求值，逻辑表达式取 " + !decisive);
    }

    private static boolean isShortCircuit(PsiPolyadicExpression expression) {
        return expression.getOperationTokenType() == JavaTokenType.ANDAND
                || expression.getOperationTokenType() == JavaTokenType.OROR;
    }

    private void addException(Visit visit, PsiElement site, List<String> guards, List<String> extra, String effect) {
        if (guards != null && exceptions.size() < MAX_EXCEPTION_PATHS) {
            var constraints = new ArrayList<>(guards);
            constraints.addAll(extra);
            exceptions.add(new Path(Kind.EXCEPTION, sourceLine(site), location(visit, site), constraints, effect));
        }
    }

    private void addBranch(Visit visit, PsiCodeBlock body, PsiElement site, List<Required> extra, String effect) {
        int line = sourceLine(site);
        if (branches.size() < MAX_BRANCH_PATHS && (requestedLines.isEmpty() || requestedLines.contains(line))) {
            List<String> guards = conditions(visit, body, site, extra);
            if (guards != null && (!guards.isEmpty() || extra.isEmpty())) {
                branches.add(new Path(Kind.BRANCH, line, location(visit, site), guards, effect));
            }
        }
    }

    /** Null means a required earlier outcome contradicts known arguments. */
    private List<String> conditions(Visit visit, PsiCodeBlock body, PsiElement site, List<Required> extra) {
        List<Required> local = new ArrayList<>();
        for (PsiElement child = site, parent = site.getParent(); parent != null; child = parent, parent = parent.getParent()) {
            if (parent instanceof PsiIfStatement branch) {
                addEnclosingCondition(local, site, branch.getCondition(), branch.getThenBranch(), branch.getElseBranch());
            } else if (parent instanceof PsiConditionalExpression branch) {
                addEnclosingCondition(local, site, branch.getCondition(), branch.getThenExpression(), branch.getElseExpression());
            } else if (parent instanceof PsiPolyadicExpression expression && isShortCircuit(expression)) {
                boolean needs = expression.getOperationTokenType() == JavaTokenType.ANDAND;
                PsiExpression[] operands = expression.getOperands();
                for (int i = operands.length - 1; i >= 0; i--) {
                    if (PsiTreeUtil.isAncestor(operands[i], site, false)) {
                        for (int j = i - 1; j >= 0; j--) local.add(new Required(operands[j], needs));
                        break;
                    }
                }
            }
            if (parent instanceof PsiCodeBlock && child instanceof PsiStatement statement) {
                if (!addPreviousGuards(local, statement)) return null;
            }
            if (parent == body) break;
        }
        Collections.reverse(local);
        local.addAll(extra);
        var result = new LinkedHashSet<>(visit.conditions());
        for (Required requirement : local) {
            Boolean actual = evaluator.truth(requirement.expression(), visit.bindings());
            if (actual != null && actual != requirement.outcome()) return null;
            if (actual == null) result.add(test(requirement.expression(), requirement.outcome()));
        }
        return List.copyOf(result);
    }

    private static boolean addPreviousGuards(List<Required> conditions, PsiStatement statement) {
        for (PsiElement earlier = statement.getPrevSibling(); earlier != null; earlier = earlier.getPrevSibling()) {
            if (earlier instanceof PsiIfStatement guard && guard.getCondition() != null) {
                boolean thenExits = exitsMethod(guard.getThenBranch()), elseExits = exitsMethod(guard.getElseBranch());
                if (thenExits && elseExits) return false;
                if (thenExits || elseExits) conditions.add(new Required(guard.getCondition(), elseExits));
            }
        }
        return true;
    }

    private static boolean exitsMethod(PsiStatement statement) {
        if (statement instanceof PsiReturnStatement || statement instanceof PsiThrowStatement) return true;
        if (statement instanceof PsiBlockStatement block) {
            var statements = block.getCodeBlock().getStatements();
            return statements.length > 0 && exitsMethod(statements[statements.length - 1]);
        }
        return statement instanceof PsiIfStatement conditional
                && exitsMethod(conditional.getThenBranch()) && exitsMethod(conditional.getElseBranch());
    }

    private static void addEnclosingCondition(List<Required> conditions, PsiElement site, PsiExpression condition,
                                              PsiElement thenBranch, PsiElement elseBranch) {
        if (condition == null) return;
        if (thenBranch != null && PsiTreeUtil.isAncestor(thenBranch, site, false)) conditions.add(new Required(condition, true));
        if (elseBranch != null && PsiTreeUtil.isAncestor(elseBranch, site, false)) conditions.add(new Required(condition, false));
    }

    private String location(Visit visit, PsiElement element) {
        int line = sourceLine(element);
        return line == 0 ? visit.route() : visit.route() + " L" + line;
    }

    private int sourceLine(PsiElement element) {
        return document == null ? 0 : document.getLineNumber(element.getTextRange().getStartOffset()) + 1;
    }

    private static String test(PsiExpression expression, boolean outcome) {
        return "(" + snippet(expression) + ") == " + outcome;
    }

    private static String snippet(PsiElement element) {
        if (element == null) return "";
        String text = element.getText();
        return text.length() <= 240 ? text : text.substring(0, 240) + "…";
    }
}
