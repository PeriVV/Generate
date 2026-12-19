package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TestScenario;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Couple a delimited input to the actual constructor values and the text slice passed to a callback.
 * Refuse to reproduce arbitrary collaborator arguments, local variables or business expressions.
 */
record DelimitedTextPlan(DependencyModel callback, String parameter, String openingField, String openingValue,
                         List<Example> examples) {
    private static final String PREFIX = "SOURCE_DELIMITED_";
    record Example(String evidence, String description, String input, List<String> stubs, String expected) {}
    private record Search(String index, String delimiter, String offset) {}

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence() != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    Optional<Example> match(TestScenario scenario) {
        return examples.stream().filter(e -> e.evidence().equals(scenario.getOracleEvidence())
                && e.input().equals(scenario.getInputValues().get(parameter))).findFirst();
    }

    /** Include the constructor value only while this exact constructor and callback are active. */
    Optional<String> earlyResult(MethodModel method, Map<String, String> inputs) {
        var values = new java.util.HashMap<>(inputs);
        values.put(openingField, quote(openingValue));
        return SourceBackedExpectedValue.expected(method, values);
    }

    List<TestScenario> scenarios(String methodPart) {
        var scenarios = new ArrayList<TestScenario>();
        for (var example : examples) {
            var scenario = new TestScenario();
            String name = "should" + methodPart + example.evidence().substring(PREFIX.length());
            scenario.setName(name);
            scenario.setMethodNameEn(name);
            scenario.setDisplayNameCn(example.description());
            scenario.setDescription("根据构造器分隔符和回调实参准备输入，核对最终文本。");
            scenario.setInputValues(Map.of(parameter, example.input()));
            scenario.setType(example.stubs().isEmpty() ? "BOUNDARY" : "NORMAL");
            scenario.setOracleEvidence(example.evidence());
            scenario.setOracleKind("RETURN_VALUE");
            scenario.setOracleConfidence("MEDIUM");
            scenario.getExpectedAssertions().add("return " + example.expected());
            scenarios.add(scenario);
        }
        return scenarios;
    }

    static Optional<DelimitedTextPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        String source = method.getMethodBodyText();
        if (method.isStaticMethod() || source == null || !source.contains("indexOf")
                || !source.contains("append") || method.getConstructorBindings().size() < 3
                || method.getParameters().size() != 1 || !isString(method.getReturnType())
                || !isString(method.getParameters().get(0).getType())) return Optional.empty();
        String input = method.getParameters().get(0).getName();
        try {
            var body = StaticJavaParser.parseBlock(source);
            if (body.getStatements().isEmpty() || body.findFirst(LambdaExpr.class).isPresent()
                    || body.findFirst(LocalClassDeclarationStmt.class).isPresent()
                    || body.findAll(ObjectCreationExpr.class).stream().anyMatch(c -> c.getAnonymousClassBody().isPresent()))
                return Optional.empty();
            var last = body.getStatement(body.getStatements().size() - 1);
            if (!last.isReturnStmt() || !(last.asReturnStmt().getExpression().orElse(null) instanceof MethodCallExpr output)
                    || !output.getNameAsString().equals("toString") || !output.getArguments().isEmpty()) return Optional.empty();
            String builder = receiver(output);
            var locals = body.findAll(VariableDeclarator.class);
            if (locals.stream().noneMatch(v -> v.getNameAsString().equals(builder) && isBuilder(v))) return Optional.empty();
            var searches = locals.stream().map(v -> search(v, input)).filter(java.util.Objects::nonNull).toList();
            if (searches.size() != 2) return Optional.empty();
            var first = searches.get(0);
            var lastSearch = searches.get(1);
            if (!first.offset().isEmpty() || lastSearch.offset().isEmpty()
                    || first.delimiter().equals(input) || lastSearch.delimiter().equals(input)) return Optional.empty();
            String open = ExplicitMockConstruction.stringValue(method, first.delimiter()).orElse("");
            String close = ExplicitMockConstruction.stringValue(method, lastSearch.delimiter()).orElse("");
            if (open.isEmpty() || close.isEmpty() || open.contains(close) || close.contains(open)) return Optional.empty();
            String offset = lastSearch.offset();
            if (!advances(body, offset, first)) return Optional.empty();
            var calls = body.findAll(MethodCallExpr.class);
            var callbacks = calls.stream().filter(c -> receiver(c).equals(builder) && c.getNameAsString().equals("append")
                    && c.getArguments().size() == 1 && c.getArgument(0).isMethodCallExpr())
                    .map(c -> c.getArgument(0).asMethodCallExpr()).filter(c -> c.getArguments().size() == 1
                            && slices(c.getArgument(0), input, offset, lastSearch.index(), locals, calls)).toList();
            if (callbacks.size() != 1) return Optional.empty();
            var call = callbacks.get(0);
            String field = receiver(call);
            if (field.isEmpty() || field.equals(input) || locals.stream().anyMatch(v -> field.equals(v.getNameAsString())
                    || first.delimiter().equals(v.getNameAsString()) || lastSearch.delimiter().equals(v.getNameAsString())))
                return Optional.empty();
            var slice = call.getArgument(0).asMethodCallExpr();
            String buffer = slice.getNameAsString().equals("toString") ? receiver(slice) : "";
            if (field.equals(builder) || builder.equals(buffer)
                    || !supportedWrites(body, input, first, lastSearch, buffer, locals)
                    || calls.stream().anyMatch(c -> receiver(c).equals(field) && c != call)
                    || !plainBuffer(calls, builder, input, offset, first, locals, call)
                    || !buffer.isEmpty() && !plainBuffer(calls, buffer, input, offset, lastSearch, locals, null))
                return Optional.empty();
            var dependency = method.getDependencies().stream().filter(d -> d.getFieldName().equals(field)
                    && !d.isMethodParameter() && !d.isInternallyOwned()).findFirst().orElse(null);
            if (dependency == null || method.getConstructorBindings().stream().noneMatch(b -> field.equals(b.fieldName())))
                return Optional.empty();
            String invocation = call.clone().removeScope().toString();
            if (!dependency.getCallExpressions().contains(invocation)
                    || !isString(BranchMockPlan.returnType(method, dependency, invocation, symbols).orElse("")))
                return Optional.empty();
            String callback = field + "." + call.getNameAsString();
            String token = open + "alpha" + close;
            String answer = stub(callback, "alpha", "resolvedA");
            var examples = new ArrayList<Example>();
            examples.add(new Example(PREFIX + "SingleToken", "替换一个完整标记", quote(token), List.of(answer), "\"resolvedA\""));
            if (repeats(call, input, first, offset) && advances(body, offset, lastSearch)) {
                examples.add(new Example(PREFIX + "TwoTokens", "按顺序替换两个不同标记",
                        quote(token + open + "beta" + close), List.of(answer,
                        stub(callback, "beta", "resolvedB")), "\"resolvedAresolvedB\""));
            }
            if (preservesUnclosed(body, input, first.index(), lastSearch.index(), builder, locals)) {
                String unclosed = quote(open + "alpha");
                examples.add(new Example(PREFIX + "UnclosedToken", "未闭合标记保留原文", unclosed, List.of(), unclosed));
            }
            for (var guard : body.findAll(IfStmt.class)) {
                if (!(guard.getCondition() instanceof BinaryExpr condition)) continue;
                if (condition.getOperator() == BinaryExpr.Operator.AND
                        && unwrap(condition.getLeft()).toString().equals(first.index() + " > 0")
                        && guard.getElseStmt().filter(s -> s.isAncestorOf(call)).isPresent()
                        && escapedAppend(guard.getThenStmt(), builder, first, offset, input, locals)) {
                    escape(condition, first, BinaryExpr.Operator.EQUALS, input, locals).ifPresent(ch ->
                            examples.add(new Example(PREFIX + "EscapedOpen", "转义的开始标记不触发回调",
                                    quote(ch + token), List.of(), quote(token))));
                }
                if (buffer.isEmpty() || condition.getOperator() != BinaryExpr.Operator.OR
                        || !unwrap(condition.getLeft()).toString().equals(lastSearch.index() + " <= " + offset)
                        || guard.getThenStmt().findFirst(BreakStmt.class).isEmpty()
                        || guard.getThenStmt().findAll(MethodCallExpr.class).stream().noneMatch(c ->
                        receiver(c).equals(buffer) && c.getNameAsString().equals("append") && c.getArguments().size() == 3
                                && c.getArgument(2).toString().equals(lastSearch.index() + " - " + offset))) continue;
                var block = guard.getParentNode().orElse(null);
                if (!(block instanceof BlockStmt) || !(block.getParentNode().orElse(null) instanceof WhileStmt loop)
                        || !escapedAppend(loop, buffer, lastSearch, offset, input, locals)
                        || !advances(loop.getBody(), offset, lastSearch)
                        || !searchAgain(loop, input, lastSearch, offset)) continue;
                escape(condition, lastSearch, BinaryExpr.Operator.NOT_EQUALS, input, locals).ifPresent(ch -> {
                    examples.add(new Example(PREFIX + "EscapedClose", "转义的结束标记作为回调实参的一部分",
                            quote(open + "alpha" + ch + close + "beta" + close),
                            List.of(stub(callback, "alpha" + close + "beta", "resolvedA")), "\"resolvedA\""));
                    examples.add(new Example(PREFIX + "EmptyToken", "空标记以空串调用回调", quote(open + close),
                            List.of(stub(callback, "", "resolvedEmpty")), "\"resolvedEmpty\""));
                });
            }
            return Optional.of(new DelimitedTextPlan(dependency, input, first.delimiter(), open, List.copyOf(examples)));
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    private static boolean isBuilder(VariableDeclarator variable) {
        return variable.getInitializer().filter(DelimitedTextPlan::newBuilder).isPresent();
    }

    private static boolean newBuilder(Expression value) {
        return value instanceof ObjectCreationExpr created
                && created.getType().getNameAsString().equals("StringBuilder") && created.getArguments().isEmpty();
    }

    private static boolean isString(String type) {
        return "String".equals(type) || "java.lang.String".equals(type);
    }

    private static String quote(String value) {
        return new StringLiteralExpr().setString(value).toString();
    }

    private static String stub(String callback, String payload, String answer) {
        return "when(" + callback + "(" + quote(payload) + ")).thenReturn(" + quote(answer) + ");";
    }

    private static Expression unwrap(Expression expression) {
        while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
        return expression;
    }

    private static String receiver(MethodCallExpr call) {
        return call.getScope().map(DelimitedTextPlan::name).orElse("");
    }

    private static String name(Expression expr) {
        if (expr instanceof NameExpr local) return local.getNameAsString();
        if (expr instanceof FieldAccessExpr field && field.getScope() instanceof ThisExpr self
                && self.getTypeName().isEmpty()) return field.getNameAsString();
        return "";
    }

    private static Search search(VariableDeclarator v, String input) {
        if (!(v.getInitializer().orElse(null) instanceof MethodCallExpr call)
                || !receiver(call).equals(input) || !call.getNameAsString().equals("indexOf")
                || call.getArguments().isEmpty() || call.getArguments().size() > 2) return null;
        if (call.getArguments().size() == 2 && name(call.getArgument(1)).isEmpty()) return null;
        return new Search(v.getNameAsString(), name(call.getArgument(0)),
                call.getArguments().size() == 2 ? name(call.getArgument(1)) : "");
    }

    // A valid-looking substring is insufficient if its cursor was subsequently changed.
    private static boolean supportedWrites(BlockStmt body, String input, Search first, Search last, String buffer,
                                           List<VariableDeclarator> locals) {
        if (locals.stream().map(VariableDeclarator::getNameAsString).distinct().count() != locals.size()
                || body.findAll(UnaryExpr.class).stream().anyMatch(u -> switch (u.getOperator()) {
                    case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                    default -> false;
                })) return false;
        var cursor = locals.stream().filter(v -> v.getNameAsString().equals(last.offset())).findFirst().orElse(null);
        if (cursor == null || cursor.getInitializer().filter(e -> !e.toString().equals("0") && !after(e, first)).isPresent())
            return false;
        if (!buffer.isEmpty() && locals.stream().noneMatch(v -> v.getNameAsString().equals(buffer)
                && (isBuilder(v) || v.getInitializer().filter(Expression::isNullLiteralExpr).isPresent()))) return false;
        for (var write : body.findAll(AssignExpr.class)) {
            if (write.getOperator() != AssignExpr.Operator.ASSIGN || !(write.getTarget() instanceof NameExpr)) return false;
            String target = name(write.getTarget());
            Expression value = write.getValue();
            if (target.equals(buffer) && newBuilder(value)) continue;
            if (target.equals(last.offset()) && (after(value, first) || after(value, last)
                    || value instanceof FieldAccessExpr end && end.getNameAsString().equals("length")
                    && isInputArray(end.getScope(), input, locals))) continue;
            if (!repeatedSearch(write, input, first, last.offset()) && !repeatedSearch(write, input, last, last.offset()))
                return false;
        }
        return true;
    }

    private static boolean after(Expression value, Search search) {
        return value instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS
                && name(sum.getLeft()).equals(search.index()) && sum.getRight() instanceof MethodCallExpr length
                && length.getNameAsString().equals("length") && length.getArguments().isEmpty()
                && receiver(length).equals(search.delimiter());
    }

    private static boolean advances(Statement body, String offset, Search search) {
        return body.findAll(AssignExpr.class).stream().anyMatch(a -> name(a.getTarget()).equals(offset) && after(a.getValue(), search))
                || body.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(offset)
                && v.getInitializer().filter(e -> after(e, search)).isPresent());
    }

    private static boolean slices(Expression argument, String input, String offset, String end,
                                  List<VariableDeclarator> locals, List<MethodCallExpr> calls) {
        if (!(argument instanceof MethodCallExpr slice)) return false;
        if (slice.getNameAsString().equals("substring") && receiver(slice).equals(input)
                && slice.getArguments().size() == 2 && name(slice.getArgument(0)).equals(offset)
                && name(slice.getArgument(1)).equals(end)) return true;
        if (!slice.getNameAsString().equals("toString") || !slice.getArguments().isEmpty()) return false;
        String buffer = receiver(slice);
        return !buffer.isEmpty() && calls.stream().anyMatch(append -> receiver(append).equals(buffer)
                && append.getNameAsString().equals("append") && append.getArguments().size() == 3
                && isInputArray(append.getArgument(0), input, locals)
                && name(append.getArgument(1)).equals(offset) && append.getArgument(2) instanceof BinaryExpr length
                && length.getOperator() == BinaryExpr.Operator.MINUS && name(length.getLeft()).equals(end)
                && name(length.getRight()).equals(offset));
    }

    private static boolean isInputArray(Expression expression, String input, List<VariableDeclarator> locals) {
        return locals.stream().anyMatch(v -> v.getNameAsString().equals(name(expression))
                && v.getInitializer().orElse(null) instanceof MethodCallExpr array && receiver(array).equals(input)
                && array.getNameAsString().equals("toCharArray") && array.getArguments().isEmpty());
    }

    // Only account for direct slices, a proven escape sequence and the callback result.
    // An extra prefix, conversion, chained append or reverse would change the exact assertion.
    private static boolean plainBuffer(List<MethodCallExpr> calls, String buffer, String input, String offset,
                                       Search search, List<VariableDeclarator> locals, MethodCallExpr callback) {
        for (var call : calls) {
            if (!receiver(call).equals(buffer) || call.getNameAsString().equals("toString")) continue;
            if (callback == null && call.getNameAsString().equals("setLength")
                    && call.getArguments().size() == 1 && call.getArgument(0).toString().equals("0")) continue;
            if (!call.getNameAsString().equals("append")) return false;
            if (isEscapedAppend(call, search, offset, input, locals)) continue;
            if (!(call.getParentNode().orElse(null) instanceof ExpressionStmt)) return false;
            if (call.getArguments().size() == 1 && call.getArgument(0) == callback) continue;
            if (call.getArguments().size() != 3 || !isInputArray(call.getArgument(0), input, locals)) return false;
            String from = name(call.getArgument(1));
            String length = call.getArgument(2).toString();
            if (from.equals(offset) && length.equals(search.index() + " - " + offset)) continue;
            if (callback == null || !(from.equals(offset) || from.equals(search.index()))
                    || !length.equals(name(call.getArgument(0)) + ".length - " + from)) return false;
        }
        return true;
    }

    private static Optional<Character> escape(BinaryExpr condition, Search search, BinaryExpr.Operator operator,
                                               String input, List<VariableDeclarator> locals) {
        if (!(unwrap(condition.getRight()) instanceof BinaryExpr check) || check.getOperator() != operator
                || !(check.getLeft() instanceof ArrayAccessExpr access) || !isInputArray(access.getName(), input, locals)
                || !access.getIndex().toString().equals(search.index() + " - 1")
                || !(check.getRight() instanceof CharLiteralExpr literal)) return Optional.empty();
        char ch = literal.asChar();
        return ch >= '!' && ch <= '~' && !Character.isLetterOrDigit(ch) ? Optional.of(ch) : Optional.empty();
    }

    private static boolean escapedAppend(Node scope, String buffer, Search search, String offset, String input,
                                         List<VariableDeclarator> locals) {
        return scope.findAll(MethodCallExpr.class).stream().anyMatch(c -> receiver(c).equals(buffer)
                && isEscapedAppend(c, search, offset, input, locals));
    }

    private static boolean isEscapedAppend(MethodCallExpr call, Search search, String offset, String input,
                                           List<VariableDeclarator> locals) {
        return call.getNameAsString().equals("append") && call.getArguments().size() == 3
                && isInputArray(call.getArgument(0), input, locals) && name(call.getArgument(1)).equals(offset)
                && call.getArgument(2).toString().equals(search.index() + " - " + offset + " - 1")
                && call.getParentNode().orElse(null) instanceof MethodCallExpr chain && chain.getNameAsString().equals("append")
                && chain.getArguments().size() == 1 && name(chain.getArgument(0)).equals(search.delimiter())
                && chain.getParentNode().orElse(null) instanceof ExpressionStmt;
    }

    private static boolean searchAgain(Node loop, String input, Search search, String offset) {
        return loop.findAll(AssignExpr.class).stream().anyMatch(a -> repeatedSearch(a, input, search, offset));
    }

    private static boolean repeatedSearch(AssignExpr a, String input, Search search, String offset) {
        return name(a.getTarget()).equals(search.index())
                && a.getOperator() == AssignExpr.Operator.ASSIGN && a.getValue() instanceof MethodCallExpr c
                && receiver(c).equals(input) && c.getNameAsString().equals("indexOf") && c.getArguments().size() == 2
                && name(c.getArgument(0)).equals(search.delimiter()) && name(c.getArgument(1)).equals(offset);
    }

    private static boolean repeats(MethodCallExpr callback, String input, Search first, String offset) {
        for (Node n = callback; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof DoStmt || n instanceof WhileStmt || n instanceof ForStmt) {
                return searchAgain(n, input, first, offset);
            }
        }
        return false;
    }

    private static boolean preservesUnclosed(BlockStmt body, String input, String start, String end, String builder,
                                              List<VariableDeclarator> locals) {
        for (var condition : body.findAll(IfStmt.class)) {
            if (!(condition.getCondition() instanceof BinaryExpr b) || b.getOperator() != BinaryExpr.Operator.EQUALS
                    || !name(b.getLeft()).equals(end) || !b.getRight().toString().equals("-1")) continue;
            for (var append : condition.getThenStmt().findAll(MethodCallExpr.class)) {
                if (!receiver(append).equals(builder) || !append.getNameAsString().equals("append")
                        || append.getArguments().size() != 3 || !isInputArray(append.getArgument(0), input, locals)
                        || !name(append.getArgument(1)).equals(start)) continue;
                if (append.getArgument(2) instanceof BinaryExpr length && length.getOperator() == BinaryExpr.Operator.MINUS
                        && length.getLeft().toString().equals(name(append.getArgument(0)) + ".length")
                        && name(length.getRight()).equals(start)) return true;
            }
        }
        return false;
    }
}
