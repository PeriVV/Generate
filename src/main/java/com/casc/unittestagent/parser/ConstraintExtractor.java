package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.BranchModel;
import com.casc.unittestagent.model.ConstraintModel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 从 JavaParser AST 中提取参数约束和异常分支。
 * 该类负责把源码中的 if 条件转为结构化模型，供后续场景规划和安全输入生成使用。
 * 它与同包内的模型、生成器或 UI 组件协作，但自身只保留当前层级需要承担的职责。
 */
public class ConstraintExtractor {
    /** A lambda or a nested declaration has its own execution path. Constructor arguments still belong to the caller. */
    static boolean inMethodExecution(Node node, MethodDeclaration method) {
        for (Node current = node; current != null; current = current.getParentNode().orElse(null)) {
            if (current == method) return true;
            if (current instanceof LambdaExpr || current instanceof BodyDeclaration<?>) return false;
        }
        return false;
    }

    /**
     * 从目标方法中提取参数约束。
     * 该方法只处理能关联到参数的二元表达式，避免把无关条件误导入测试数据规划。
     *
      * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
      *
     * @param methodDeclaration JavaParser 解析出的目标方法声明节点
     * @return 提取到的约束模型列表
     */
    public List<ConstraintModel> extract(MethodDeclaration methodDeclaration) {
        List<ConstraintModel> constraints = new ArrayList<>();
        if (methodDeclaration == null) {
            return constraints;
        }

        Set<String> parameterNames = new HashSet<>();
        methodDeclaration.getParameters().forEach(parameter -> parameterNames.add(parameter.getNameAsString()));

        for (IfStmt ifStmt : methodDeclaration.findAll(IfStmt.class, node -> inMethodExecution(node, methodDeclaration))) {
            boolean throwsInThen = firstDirectThrow(ifStmt.getThenStmt()) != null;
            String source = throwsInThen ? "if-throw" : "if";
            for (BinaryExpr binaryExpr : ifStmt.getCondition().findAll(BinaryExpr.class, node -> inMethodExecution(node, methodDeclaration))) {
                ConstraintModel constraint = fromBinaryExpr(binaryExpr, parameterNames, source, throwsInThen);
                if (constraint != null) {
                    constraints.add(constraint);
                }
            }
        }

        return constraints;
    }

    /**
     * 从目标方法中提取会抛出异常的保护分支。
     * 异常分支会被转换为可覆盖的场景，同时生成安全条件用于正常路径。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param methodDeclaration JavaParser 解析出的目标方法声明节点
     * @return 提取到的异常分支列表
     */
    public List<BranchModel> extractBranches(MethodDeclaration methodDeclaration) {
        List<BranchModel> branches = new ArrayList<>();
        if (methodDeclaration == null) {
            return branches;
        }

        for (IfStmt ifStmt : methodDeclaration.findAll(IfStmt.class, node -> inMethodExecution(node, methodDeclaration))) {
            ThrowStmt directThrow = firstDirectThrow(ifStmt.getThenStmt());
            BranchModel branch = new BranchModel();
            int startLine = ifStmt.getBegin().map(position -> position.line).orElse(-1);
            int endLine = ifStmt.getEnd().map(position -> position.line).orElse(startLine);
            branch.setBranchId("IF:" + startLine + ":" + Integer.toHexString(ifStmt.getCondition().toString().hashCode()));
            branch.setSourceStartLine(startLine);
            branch.setSourceEndLine(endLine);
            branch.setCondition(ifStmt.getCondition().toString());
            branch.setSafeCondition(negate(ifStmt.getCondition()));
            if (directThrow != null) {
                recordThrow(branch, methodDeclaration, directThrow);
            } else if (hasDirectReturn(ifStmt.getThenStmt())) {
                branch.setAction("return");
                branch.setExceptionType("");
            } else {
                branch.setAction("conditional");
                branch.setExceptionType("");
            }
            branch.setPreconditions(enclosingPreconditions(ifStmt));
            branches.add(branch);
        }

        for (SwitchExpr switchExpr : methodDeclaration.findAll(SwitchExpr.class, node -> inMethodExecution(node, methodDeclaration))) {
            appendSwitchBranches(branches, methodDeclaration, switchExpr.getSelector().toString(), switchExpr.getEntries());
        }

        for (SwitchStmt switchStmt : methodDeclaration.findAll(SwitchStmt.class, node -> inMethodExecution(node, methodDeclaration))) {
            appendSwitchBranches(branches, methodDeclaration, switchStmt.getSelector().toString(), switchStmt.getEntries());
        }

        return branches;
    }

    /**
     * 追加 switch 分支模型。
     * switch expression 的 case 和 default 是分支覆盖的重要路径，必须进入场景规划视图。
     */
    private void appendSwitchBranches(List<BranchModel> branches, MethodDeclaration caller, String selector, List<SwitchEntry> entries) {
        for (SwitchEntry entry : entries) {
            BranchModel branch = new BranchModel();
            String condition = switchCondition(selector, entry);
            int startLine = entry.getBegin().map(position -> position.line).orElse(-1);
            int endLine = entry.getEnd().map(position -> position.line).orElse(startLine);
            branch.setBranchId("SWITCH:" + startLine + ":" + Integer.toHexString(condition.hashCode()));
            branch.setSourceStartLine(startLine);
            branch.setSourceEndLine(endLine);
            branch.setCondition(condition);
            branch.setSafeCondition(condition);
            ThrowStmt throwStmt = firstThrowStatement(entry);
            if (throwStmt == null) {
                branch.setAction("return");
                branch.setExceptionType("");
            } else {
                recordThrow(branch, caller, throwStmt);
            }
            branches.add(branch);
        }
    }

    /** 包含父级分支的方向，以及进入当前语句前必须绕过的提前返回或异常。 */
    private List<String> enclosingPreconditions(IfStmt target) {
        List<String> result = new ArrayList<>();
        Node child = target;
        Node current = target.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof MethodDeclaration || current instanceof LambdaExpr) break;
            if (current instanceof BlockStmt block) {
                var earlier = new ArrayList<String>();
                for (Statement previous : block.getStatements()) {
                    if (previous == child) break;
                    if (!previous.isIfStmt()) continue;
                    IfStmt guard = previous.asIfStmt();
                    boolean thenExits = hasDirectReturn(guard.getThenStmt()) || firstDirectThrow(guard.getThenStmt()) != null;
                    boolean elseExits = guard.getElseStmt().map(stmt -> hasDirectReturn(stmt) || firstDirectThrow(stmt) != null).orElse(false);
                    if (thenExits != elseExits) earlier.add(thenExits ? negate(guard.getCondition()) : guard.getCondition().toString());
                }
                result.addAll(0, earlier);
            } else if (current instanceof IfStmt parent) {
                Node nestedNode = child;
                boolean inElse = parent.getElseStmt()
                    .map(node -> node == nestedNode || node.isAncestorOf(nestedNode))
                    .orElse(false);
                result.add(0, inElse ? negate(parent.getCondition()) : parent.getCondition().toString());
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return result;
    }

    /**
     * 构造 switch case 的可读条件。
     * default 分支单独标记，方便 UI 和异常场景说明用户输入会落入兜底分支。
     */
    private String switchCondition(String selector, SwitchEntry entry) {
        if (entry.getLabels().isEmpty()) {
            return selector + " default";
        }
        List<String> labels = new ArrayList<>();
        entry.getLabels().forEach(label -> labels.add(selector + " == " + label));
        return String.join(" || ", labels);
    }

    /**
     * 查找 switch 分支中的直接 throw，避免把嵌套 if 的条件 throw 错当成整个 case 的动作。
     */
    private ThrowStmt firstThrowStatement(SwitchEntry entry) {
        for (Statement statement : entry.getStatements()) {
            ThrowStmt direct = firstDirectThrow(statement);
            if (direct != null) return direct;
        }
        return null;
    }

    /** 只沿当前 block 的顶层语句查找，明确排除嵌套控制结构里的 throw。 */
    private ThrowStmt firstDirectThrow(Statement statement) {
        if (statement == null) return null;
        if (statement.isThrowStmt()) return statement.asThrowStmt();
        if (!statement.isBlockStmt()) return null;
        for (Statement nested : statement.asBlockStmt().getStatements()) {
            if (nested.isThrowStmt()) return nested.asThrowStmt();
        }
        return null;
    }

    private boolean hasDirectReturn(Statement statement) {
        if (statement == null) return false;
        if (statement.isReturnStmt()) return true;
        if (!statement.isBlockStmt()) return false;
        return statement.asBlockStmt().getStatements().stream().anyMatch(Statement::isReturnStmt);
    }

    /**
     * 对简单条件表达式生成安全反向条件。
     * 优先替换常见比较运算符，复杂表达式退回为整体取反以保留语义。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param expression 需要分析或取反的表达式节点
     * @return 取反后的条件表达式文本
     */
    public String negate(Expression expression) {
        if (expression != null && expression.isEnclosedExpr()) return negate(expression.asEnclosedExpr().getInner());
        if (expression != null && expression.isUnaryExpr()
                && expression.asUnaryExpr().getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return expression.asUnaryExpr().getExpression().toString();
        }
        if (expression != null && expression.isBinaryExpr()) {
            BinaryExpr binary = expression.asBinaryExpr();
            if (binary.getOperator() == BinaryExpr.Operator.AND) {
                return "(" + negate(binary.getLeft()) + ") || (" + negate(binary.getRight()) + ")";
            }
            if (binary.getOperator() == BinaryExpr.Operator.OR) {
                return "(" + negate(binary.getLeft()) + ") && (" + negate(binary.getRight()) + ")";
            }
            String inverse = inverseOperator(binary.getOperator());
            if (inverse != null) {
                return binary.getLeft() + " " + inverse + " " + binary.getRight();
            }
        }
        return negate(expression == null ? "" : expression.toString());
    }

    /**
     * 对简单条件表达式生成安全反向条件。
     * 优先替换常见比较运算符，复杂表达式退回为整体取反以保留语义。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param condition 需要取反或标准化的条件表达式文本
     * @return 取反后的条件表达式文本
     */
    public String negate(String condition) {
        if (condition == null || condition.isBlank()) {
            return "";
        }

        String trimmed = trimOuterParentheses(condition.trim());
        String replacement = replaceOperator(trimmed, "==", "!=");
        if (replacement != null) {
            return replacement;
        }
        replacement = replaceOperator(trimmed, "!=", "==");
        if (replacement != null) {
            return replacement;
        }
        replacement = replaceOperator(trimmed, ">=", "<");
        if (replacement != null) {
            return replacement;
        }
        replacement = replaceOperator(trimmed, ">", "<=");
        if (replacement != null) {
            return replacement;
        }
        replacement = replaceOperator(trimmed, "<=", ">");
        if (replacement != null) {
            return replacement;
        }
        replacement = replaceOperator(trimmed, "<", ">=");
        if (replacement != null) {
            return replacement;
        }
        return "!(" + trimmed + ")";
    }

    /**
     * 把二元表达式转换为约束模型。
     * 仅当表达式至少一侧是方法参数时才生成约束，减少无关条件污染生成结果。
     */
    private ConstraintModel fromBinaryExpr(BinaryExpr expression, Set<String> parameterNames, String source, boolean exceptionGuard) {
        String left = expression.getLeft().toString();
        String right = expression.getRight().toString();
        boolean leftIsParameter = parameterNames.contains(left);
        boolean rightIsParameter = parameterNames.contains(right);

        if (!leftIsParameter && !rightIsParameter) {
            return null;
        }

        String kind = kindOf(expression, leftIsParameter, rightIsParameter, left, right);
        if (kind == null) {
            return null;
        }

        ConstraintModel constraint = new ConstraintModel();
        String parameterName = leftIsParameter ? left : right;
        boolean nullComparison = isNullComparison(expression, left, right);
        constraint.setParameterName(parameterName);
        constraint.setExpression(nullComparison
                ? parameterName + " " + expression.getOperator().asString() + " null"
                : expression.toString());
        constraint.setSafeExpression(nullComparison
                ? parameterName + " " + inverseOperator(expression.getOperator()) + " null"
                : negate(expression));
        constraint.setKind(exceptionGuard ? "EXCEPTION_GUARD" : kind);
        constraint.setSource(source);
        constraint.setConfidence(0.8d);
        return constraint;
    }

    /**
     * 判断约束表达式的业务分类。
     * 分类结果决定后续是按空值、范围还是参数关系处理测试输入。
     */
    private String kindOf(BinaryExpr expression, boolean leftIsParameter, boolean rightIsParameter, String left, String right) {
        BinaryExpr.Operator operator = expression.getOperator();
        if ((operator == BinaryExpr.Operator.EQUALS || operator == BinaryExpr.Operator.NOT_EQUALS)
                && ("null".equals(left) || "null".equals(right))) {
            return operator == BinaryExpr.Operator.EQUALS ? "NULL_CHECK" : "NOT_NULL_CHECK";
        }
        if (leftIsParameter && rightIsParameter) {
            return "RELATION";
        }
        if (operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.LESS_EQUALS
                || operator == BinaryExpr.Operator.GREATER || operator == BinaryExpr.Operator.GREATER_EQUALS) {
            return "RANGE";
        }
        return null;
    }

    private boolean isNullComparison(BinaryExpr expression, String left, String right) {
        return (expression.getOperator() == BinaryExpr.Operator.EQUALS
                || expression.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                && ("null".equals(left) || "null".equals(right));
    }

    private String inverseOperator(BinaryExpr.Operator operator) {
        if (operator == BinaryExpr.Operator.EQUALS) return "!=";
        if (operator == BinaryExpr.Operator.NOT_EQUALS) return "==";
        if (operator == BinaryExpr.Operator.GREATER) return "<=";
        if (operator == BinaryExpr.Operator.GREATER_EQUALS) return "<";
        if (operator == BinaryExpr.Operator.LESS) return ">=";
        if (operator == BinaryExpr.Operator.LESS_EQUALS) return ">";
        return null;
    }

    /** 兜底类型只供展示，否则准备数据时的 NullPointerException 也能通过 assertThrows。 */
    private void recordThrow(BranchModel branch, MethodDeclaration caller, ThrowStmt statement) {
        branch.setAction("throw");
        Expression expression = unwrap(statement.getExpression());
        String type = expression instanceof MethodCallExpr call ? factoryExceptionType(caller, call)
                : expression instanceof ObjectCreationExpr created ? constructedExceptionType(caller, created) : null;
        if (type == null) branch.markExceptionTypeUnresolved();
        else branch.setExceptionType(type);
    }

    private String constructedExceptionType(MethodDeclaration caller, ObjectCreationExpr created) {
        if (created.getAnonymousClassBody().isPresent() || created.getScope().isPresent()) return null;
        String name = created.getType().getNameWithScope();
        if (caller.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner) {
            for (var member : owner.getMembers()) {
                if (!member.isClassOrInterfaceDeclaration()) continue;
                var nested = member.asClassOrInterfaceDeclaration();
                String reference = owner.getNameAsString() + "." + nested.getNameAsString();
                if (name.equals(nested.getNameAsString()) || name.equals(reference)
                        || nested.getFullyQualifiedName().filter(name::equals).isPresent())
                    return nested.isPrivate() ? null : reference;
            }
        }
        if (caller.findAll(com.github.javaparser.ast.stmt.LocalClassDeclarationStmt.class).stream()
                .anyMatch(c -> c.getClassDeclaration().getNameAsString().equals(name))) return null;
        return name;
    }

    /** 只接受当前类内可唯一定位、直接返回异常实例的工厂。声明返回类型可能只是父类。 */
    private String factoryExceptionType(MethodDeclaration caller, MethodCallExpr call) {
        if (!(caller.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !(owner.getParentNode().orElse(null) instanceof CompilationUnit unit)
                || call.getScope().filter(scope -> !scope.isThisExpr() || scope.asThisExpr().getTypeName().isPresent()).isPresent()
                || call.getTypeArguments().isPresent()) return null;
        // 未解析的父类或接口可能引入更具体的重载。
        if (!owner.getExtendedTypes().isEmpty() || owner.getImplementedTypes().stream()
                .anyMatch(type -> !"java.io.Serializable".equals(type.getNameWithScope()))) return null;

        MethodDeclaration factory = null;
        int arity = call.getArguments().size();
        for (var candidate : owner.getMethodsByName(call.getNameAsString())) {
            int count = candidate.getParameters().size();
            if (count > 0 && candidate.getParameter(count - 1).isVarArgs()) {
                if (arity >= count - 1) return null;
                continue;
            }
            if (count != arity) continue;
            if (factory != null || !candidate.getTypeParameters().isEmpty()) return null;
            factory = candidate;
        }
        if (factory == null || (caller.isStatic() && !factory.isStatic())) return null;
        BlockStmt body = factory.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1 || !body.getStatement(0).isReturnStmt()) return null;
        var result = body.getStatement(0).asReturnStmt().getExpression().orElse(null);
        if (!(unwrap(result) instanceof ObjectCreationExpr created)
                || created.getAnonymousClassBody().isPresent() || created.getScope().isPresent()) return null;
        return visibleFactoryType(unit, owner, created.getType().getNameWithScope());
    }

    /** 生成的测试位于同包的独立文件，不能直接引用工厂里的私有成员类。 */
    private String visibleFactoryType(CompilationUnit unit, ClassOrInterfaceDeclaration owner, String name) {
        for (var member : owner.getMembers()) {
            if (!member.isClassOrInterfaceDeclaration()) continue;
            var nested = member.asClassOrInterfaceDeclaration();
            String reference = owner.getNameAsString() + "." + nested.getNameAsString();
            if (name.equals(nested.getNameAsString()) || name.equals(reference)
                    || nested.getFullyQualifiedName().filter(name::equals).isPresent()) {
                return nested.isPrivate() ? null : reference;
            }
        }
        if (unit.getTypes().stream().anyMatch(type -> name.equals(type.getNameAsString()))
                || unit.getImports().stream().anyMatch(i -> !i.isStatic() && !i.isAsterisk()
                        && i.getName().getIdentifier().equals(name))) return name;
        String jdkType = name.contains(".") ? name : "java.lang." + name;
        if (!jdkType.startsWith("java.")) return null;
        try {
            Class<?> type = Class.forName(jdkType, false, null);
            return Throwable.class.isAssignableFrom(type) && java.lang.reflect.Modifier.isPublic(type.getModifiers())
                    ? name : null;
        } catch (ClassNotFoundException unknown) {
            return null;
        }
    }

    private Expression unwrap(Expression expression) {
        while (expression != null && expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
        return expression;
    }

    /**
     * 尝试替换简单比较运算符。
     * 遇到复合逻辑时返回 null，让上层使用整体取反，避免错误改写语义。
     */
    private String replaceOperator(String condition, String operator, String inverse) {
        int index = condition.indexOf(operator);
        if (index < 0) {
            return null;
        }
        String left = condition.substring(0, index).trim();
        String right = condition.substring(index + operator.length()).trim();
        if (left.isEmpty() || right.isEmpty() || right.contains("&&") || right.contains("||")) {
            return null;
        }
        return left + " " + inverse + " " + right;
    }

    /**
     * 去除条件表达式最外层括号。
     * 只做一层轻量处理，避免在不了解完整表达式结构时破坏源码语义。
     */
    private String trimOuterParentheses(String condition) {
        if (condition.startsWith("(") && condition.endsWith(")")) {
            return condition.substring(1, condition.length() - 1).trim();
        }
        return condition;
    }
}
