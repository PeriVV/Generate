package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Exact, per-test answers for direct guards. A call in an arbitrary subtree is not evidence of execution. */
record BranchMockPlan(List<String> stubs, Optional<String> expected, boolean expectSame) {
    static final String GUARD_EVIDENCE = "SOURCE_MOCK_GUARD";
    private static final BranchMockPlan EMPTY = new BranchMockPlan(List.of(), Optional.empty(), false);
    private static final Set<String> BOOLEAN = Set.of("Boolean", "java.lang.Boolean", "boolean");
    private static final Set<String> PRIMITIVES = Set.of("void", "boolean", "int", "short", "byte", "long", "char", "float", "double");
    private static final Set<String> OBJECT_METHODS = Set.of("equals", "hashCode", "getClass", "toString",
            "clone", "finalize", "notify", "notifyAll", "wait");
    private static final Pattern QUALIFIED_NAME = Pattern.compile("[\\w$]+(?:\\.[\\w$]+)+");

    static boolean requiresStub(TestScenario scenario) {
        return GUARD_EVIDENCE.equals(scenario.getOracleEvidence());
    }

    private record Call(DependencyModel dependency, String invocation, String name, int arity,
                        boolean nullCheck, boolean positive) {}
    private record Local(String name, String type, MethodCallExpr query) {}
    private record Guard(BranchModel branch, Call call, Statement exit, Local local) {}
    private record Path(List<Guard> guards, Statement fallthrough) {
        Path { guards = List.copyOf(guards); }
    }

    static List<BranchModel> guards(MethodModel method) {
        return inspect(method).guards().stream().map(Guard::branch).toList();
    }

    static BranchMockPlan plan(MethodModel method, TestScenario scenario, Map<String, String> values,
                               Predicate<DependencyModel> mocked, ProjectSymbolSnapshot symbols) {
        return prepare(method).plan(scenario, values, mocked, symbols);
    }

    static Planner prepare(MethodModel method) {
        return new Planner(method, inspect(method));
    }

    /** One immutable parse per method, shared by all scenarios in the preview or generation pass. */
    record Planner(MethodModel method, Path path) {
        BranchMockPlan plan(TestScenario scenario, Map<String, String> values,
                            Predicate<DependencyModel> mocked, ProjectSymbolSnapshot symbols) {
            return build(method, path, scenario, values, mocked, symbols);
        }
    }

    private static BranchMockPlan build(MethodModel method, Path path, TestScenario scenario, Map<String, String> values,
                                        Predicate<DependencyModel> mocked, ProjectSymbolSnapshot symbols) {
        if (path.guards().isEmpty() && !(path.fallthrough() instanceof ReturnStmt)
                || scenario == null || !scenario.isEnabled() || scenario.isRequiresModelPlanning()
                || !("NORMAL".equals(scenario.getType()) || "BOUNDARY".equals(scenario.getType())
                || "EXCEPTION".equals(scenario.getType()))) return EMPTY;
        boolean throwing = "EXCEPTION".equals(scenario.getType());
        var stubs = new ArrayList<String>();
        Statement exit = path.fallthrough();
        String identity = null;
        boolean matched = false;
        for (var guard : path.guards()) {
            var branch = guard.branch();
            boolean take = scenario.getCoveredBranches().contains(branch.getCondition());
            boolean bypass = scenario.getCoveredBranches().contains(branch.getSafeCondition());
            if (take && (bypass || throwing != guard.exit().isThrowStmt())) return EMPTY;
            matched |= take || bypass;
            var call = guard.call();
            if (!mocked.test(call.dependency()) || JUnitMockitoTestGenerator.explicitlyNull(call.dependency(), scenario))
                return EMPTY;
            var evidence = resolve(method, call.dependency(), call.invocation(), call.name(), call.arity(), symbols);
            if (evidence.invalid()) return EMPTY;
            var local = guard.local();
            if (local != null && !matchesLocalType(method, local, evidence.type(), call.nullCheck())) return EMPTY;
            boolean answer = take == call.positive();
            String value;
            if (call.nullCheck()) {
                if (PRIMITIVES.contains(evidence.type())) return EMPTY;
                value = answer ? "null" : nonNullValue(evidence.type(), method, symbols, stubs);
                if (value == null) return EMPTY;
            } else {
                // A call used directly in if/! must yield boolean or Boolean even without an index.
                if (!evidence.type().isEmpty() && !BOOLEAN.contains(evidence.type())) return EMPTY;
                value = Boolean.toString(answer);
            }
            stubs.add("when(" + call.dependency().getFieldName() + "." + call.invocation() + ").thenReturn(" + value + ");");
            if (local != null) {
                Statement selected = take ? guard.exit() : path.fallthrough();
                // A domain mock returned without transformation is the same instance. Its production
                // local is not in scope in the test; use the fixture variable created before when().
                if (selected instanceof ReturnStmt result && result.getExpression().map(BranchMockPlan::unwrap)
                        .filter(e -> isLocal(e, local)).isPresent()) {
                    if ("null".equals(value) && PRIMITIVES.contains(method.getReturnType())) return EMPTY;
                    if (javax.lang.model.SourceVersion.isName(value)) identity = value;
                }
                values = new HashMap<>(values);
                values.put(local.name(), value);
            }
            if (take) {
                exit = guard.exit();
                break;
            }
        }
        if ((throwing || requiresStub(scenario)) && !matched) return EMPTY;
        if (identity != null && !throwing) return new BranchMockPlan(List.copyOf(stubs), Optional.of(identity), true);
        var expected = Optional.<String>empty();
        if (exit instanceof ReturnStmt returned && !throwing) {
            // On a direct delegation, use an observable non-default answer. The same
            // rule handles the last call after a successful permission check.
            if (returned.getExpression().map(BranchMockPlan::unwrap).orElse(null) instanceof MethodCallExpr call) {
                var delegated = delegatedResult(method, path, scenario, mocked, symbols, stubs, call);
                if (delegated != null) return delegated;
            }
            if (stubs.isEmpty()) return EMPTY;
            var selected = new MethodModel();
            selected.setReturnType(method.getReturnType());
            selected.setMethodBodyText("{ " + returned + " }");
            expected = SourceBackedExpectedValue.expected(selected, values);
        }
        return new BranchMockPlan(List.copyOf(stubs), expected, false);
    }

    private static BranchMockPlan delegatedResult(MethodModel method, Path path, TestScenario scenario,
                                                   Predicate<DependencyModel> mocked, ProjectSymbolSnapshot symbols,
                                                   List<String> stubs, MethodCallExpr expression) {
        var call = collaborator(method, expression, false, true);
        if (call == null || !mocked.test(call.dependency())
                || JUnitMockitoTestGenerator.explicitlyNull(call.dependency(), scenario)
                || path.guards().stream().anyMatch(g -> g.call().dependency() == call.dependency()
                && g.call().name().equals(call.name()))) return null;
        var evidence = resolve(method, call.dependency(), call.invocation(), call.name(), call.arity(), symbols);
        return evidence.invalid() ? null : suppliedResult(method, symbols, stubs, evidence.type(),
                call.dependency().getFieldName() + "." + call.invocation());
    }

    /** Only the test fixture may consume the string cursor; never call next() in when(...). */
    static BranchMockPlan cursorResult(MethodModel method, ProjectSymbolSnapshot symbols, DependencyModel field,
                                       MethodCallExpr call, StringLiteralExpr token) {
        if (OBJECT_METHODS.contains(call.getNameAsString()) || call.getTypeArguments().isPresent()
                || call.getArguments().size() != 1 || field.isInternallyOwned() || field.isMethodParameter()
                || JUnitMockitoTestGenerator.isUnmockableValueType(field.getFieldType())) return null;
        String invocation = call.clone().removeScope().toString();
        if (!field.getCallExpressions().contains(invocation)) return null;
        String type = returnType(method, field, invocation, symbols).orElse("");
        return suppliedResult(method, symbols, new ArrayList<>(), type,
                field.getFieldName() + "." + call.getNameAsString() + "(" + token + ")");
    }

    private static BranchMockPlan suppliedResult(MethodModel method, ProjectSymbolSnapshot symbols, List<String> stubs,
                                                 String type, String invocation) {
        if (type.isBlank() || type.contains("<") || type.endsWith("[]")
                || method.getReturnType() == null || !sourceName(method, type).equals(sourceName(method, method.getReturnType())))
            return null;
        String answer = suppliedValue(type, method, symbols, stubs);
        if (answer == null) return null;
        stubs.add("when(" + invocation + ").thenReturn(" + answer + ");");
        return new BranchMockPlan(List.copyOf(stubs), Optional.of(answer), javax.lang.model.SourceVersion.isName(answer));
    }

    static String suppliedValue(String type, MethodModel method, ProjectSymbolSnapshot symbols, List<String> stubs) {
        return switch (type) {
            case "int", "Integer", "java.lang.Integer" -> "37";
            case "long", "Long", "java.lang.Long" -> "37L";
            case "boolean", "Boolean", "java.lang.Boolean" -> "true";
            case "String", "java.lang.String" -> "\"stubResult\"";
            default -> mockValue(type, method, symbols, stubs);
        };
    }

    /** Only consecutive top-level early exits. Stop at assignments, unknown calls and nested control flow. */
    private static Path inspect(MethodModel method) {
        var none = new Path(List.of(), null);
        if (method == null || method.getDependencies().isEmpty() || method.getMethodBodyText() == null
                || method.getBranches().isEmpty() && !method.getMethodBodyText().contains("return")) return none;
        try {
            var guards = new ArrayList<Guard>();
            var seen = new HashSet<String>();
            var body = StaticJavaParser.parseBlock(method.getMethodBodyText()).getStatements().stream()
                    .filter(statement -> !statement.isEmptyStmt()).toList();
            for (int i = 0; i < body.size(); i++) {
                var statement = body.get(i);
                Local local = null;
                if (statement instanceof ExpressionStmt expr && expr.getExpression() instanceof VariableDeclarationExpr vars) {
                    // A single assignment immediately followed by its guard and a final return.
                    // No aliases, reassignments, callbacks or intervening uses of the local.
                    if (body.size() != i + 3 || !(body.get(i + 2) instanceof ReturnStmt returned)) break;
                    local = localBinding(method, vars);
                    if (local == null || !safeExit(method, local, returned)) break;
                    statement = body.get(++i);
                }
                if (!(statement instanceof IfStmt condition) || condition.getElseStmt().isPresent()
                        || guards.size() >= method.getBranches().size()) return new Path(guards, statement);
                var exit = condition.getThenStmt();
                if (exit instanceof BlockStmt block && block.getStatements().size() == 1) exit = block.getStatement(0);
                var branch = method.getBranches().get(guards.size());
                if (!(exit.isReturnStmt() || exit.isThrowStmt())
                        || !condition.getCondition().toString().equals(branch.getCondition())
                        || !(exit.isThrowStmt() ? "throw" : "return").equals(branch.getAction())) break;
                if (local != null && !safeExit(method, local, exit)) break;
                var call = directCall(method, condition.getCondition(), local);
                if (call == null) break;
                // Two calls to the same method could receive equal values after argument generation.
                if (!seen.add(call.dependency().getFieldName() + "." + call.name())) return none;
                guards.add(new Guard(branch, call, exit, local));
            }
            return new Path(guards, null);
        } catch (ParseProblemException invalid) {
            return none;
        }
    }

    private static Local localBinding(MethodModel method, VariableDeclarationExpr variables) {
        if (variables.getVariables().size() != 1) return null;
        var declaration = variables.getVariable(0);
        var initializer = declaration.getInitializer().map(BranchMockPlan::unwrap).orElse(null);
        if (!(initializer instanceof MethodCallExpr query)) return null;
        String type = declaration.getTypeAsString();
        String name = declaration.getNameAsString();
        if (type.contains("<") || type.contains("[") || type.startsWith("Optional") || type.startsWith("java.util.Optional")
                || method.getParameters().stream().anyMatch(p -> p.getName().equals(name))
                || method.getDependencies().stream().anyMatch(d -> name.equals(d.getFieldName()))) return null;
        return new Local(name, type, query);
    }

    private static boolean matchesLocalType(MethodModel method, Local local, String actual, boolean nullCheck) {
        // The declaration can widen the query's result, so its type alone cannot authorize thenReturn.
        if (actual.isBlank() || actual.contains("<") || actual.startsWith("Optional")
                || actual.startsWith("java.util.Optional")) return false;
        if ("var".equals(local.type())) return true;
        if (!nullCheck && BOOLEAN.contains(local.type()) && BOOLEAN.contains(actual)) return true;
        return sourceName(method, local.type()).equals(sourceName(method, actual));
    }

    private static boolean safeExit(MethodModel method, Local local, Statement exit) {
        if (exit instanceof ThrowStmt thrown && thrown.getExpression() instanceof ObjectCreationExpr error)
            return error.getScope().isEmpty() && error.getAnonymousClassBody().isEmpty()
                    && error.getArguments().stream().allMatch(arg -> literalOrParameter(method, unwrap(arg)));
        if (!(exit instanceof ReturnStmt returned)) return false;
        var result = returned.getExpression().map(BranchMockPlan::unwrap).orElse(null);
        if (result instanceof UnaryExpr unary) {
            var input = unwrap(unary.getExpression());
            return unary.getOperator() == UnaryExpr.Operator.MINUS && input.isLiteralExpr()
                    || unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT && isLocal(input, local);
        }
        return isLocal(result, local) || result != null && literalOrParameter(method, result);
    }

    private static boolean literalOrParameter(MethodModel method, Expression value) {
        return value.isLiteralExpr() || value instanceof NameExpr name && method.getParameters().stream()
                .anyMatch(parameter -> parameter.getName().equals(name.getNameAsString()));
    }

    private static boolean isLocal(Expression expression, Local local) {
        return local != null && expression instanceof NameExpr name && local.name().equals(name.getNameAsString());
    }

    private static Call directCall(MethodModel method, Expression expression, Local local) {
        var test = unwrap(expression);
        boolean positive = true;
        boolean nullCheck = false;
        while (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            positive = !positive;
            test = unwrap(unary.getExpression());
        }
        if (test instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            var left = unwrap(binary.getLeft());
            var right = unwrap(binary.getRight());
            test = left.isMethodCallExpr() || isLocal(left, local) ? left : right;
            var literal = test == left ? right : left;
            if (literal.isNullLiteralExpr()) nullCheck = true;
            else if (literal instanceof BooleanLiteralExpr bool) positive = positive == bool.getValue();
            else return null;
            if (binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS) positive = !positive;
        }
        if (local != null) {
            if (!isLocal(test, local)) return null;
            test = local.query();
        }
        return test instanceof MethodCallExpr call ? collaborator(method, call, nullCheck, positive) : null;
    }

    private static Call collaborator(MethodModel method, MethodCallExpr call, boolean nullCheck, boolean positive) {
        if (OBJECT_METHODS.contains(call.getNameAsString())
                || call.getArguments().stream().anyMatch(Expression::isTextBlockLiteralExpr))
            return null;
        var direct = DirectOptionalDelegation.resolve(method, call).orElse(null);
        if (direct == null || method.isStaticMethod() && !direct.dependency().isMethodParameter()) return null;
        String type = direct.dependency().getFieldType();
        if (type == null || type.endsWith("[]") || JUnitMockitoTestGenerator.isUnmockableValueType(type)) return null;
        if (method.getDependencies().stream()
                .filter(d -> direct.dependency().getFieldName().equals(d.getFieldName())).count() != 1) return null;
        return new Call(direct.dependency(), direct.call(), call.getNameAsString(), call.getArguments().size(), nullCheck, positive);
    }

    private static Expression unwrap(Expression e) {
        while (e instanceof EnclosedExpr enclosed) e = enclosed.getInner();
        return e;
    }

    private static String nonNullValue(String type, MethodModel method, ProjectSymbolSnapshot symbols, List<String> stubs) {
        return switch (type) {
            case "String", "java.lang.String" -> "\"value\"";
            case "Integer", "java.lang.Integer" -> "1";
            case "Long", "java.lang.Long" -> "1L";
            case "Boolean", "java.lang.Boolean" -> "true";
            default -> type.startsWith("java.util.Optional<") ? "java.util.Optional.empty()" : mockValue(type, method, symbols, stubs);
        };
    }

    /** Create a domain object before when(...), never start a second mock while a stub is unfinished. */
    private static String mockValue(String type, MethodModel method, ProjectSymbolSnapshot symbols, List<String> stubs) {
        if (symbols == null || !javax.lang.model.SourceVersion.isName(type)
                || JUnitMockitoTestGenerator.isUnmockableValueType(type)) return null;
        var matches = ProjectTypeLookup.candidates(method, symbols, type);
        if (matches.size() != 1) return null;
        var selected = matches.get(0);
        String qualified = selected.getQualifiedName();
        if (selected.isFinalType() || selected.isSealedType() || !Set.of("class", "interface").contains(selected.getKind())
                || qualified.startsWith("java.") || qualified.startsWith("javax.") || qualified.startsWith("jdk.")
                || !javax.lang.model.SourceVersion.isName(qualified)) return null;
        var names = new HashSet<String>();
        method.getParameters().forEach(p -> names.add(p.getName()));
        method.getDependencies().forEach(d -> names.add(d.getFieldName()));
        String subject = com.casc.unittestagent.util.StringUtils.lowerCamel(method.getClassName());
        String base = "branchValue";
        if (subject != null && subject.startsWith(base)) base = "mockBranchValue";
        int index = 1;
        while (names.contains(base + index) || declares(stubs, base + index)) index++;
        String name = base + index;
        stubs.add(qualified + " " + name + " = mock(" + qualified + ".class);");
        return name;
    }

    private static boolean declares(List<String> stubs, String name) {
        return stubs.stream().anyMatch(row -> row.contains(" " + name + " = "));
    }

    private record Evidence(String type, boolean invalid, List<List<String>> declarations) {}
    private static final Evidence INVALID = new Evidence("", true, List.of());

    /** An unresolved overload may declare a narrower checked exception. Require agreement. */
    static boolean permitsChecked(MethodModel method, DirectOptionalDelegation direct, ProjectSymbolSnapshot symbols,
                                  Predicate<String> accepts) {
        var call = StaticJavaParser.parseExpression(direct.call()).asMethodCallExpr();
        var evidence = resolve(method, direct.dependency(), direct.call(), call.getNameAsString(), call.getArguments().size(), symbols);
        return !evidence.invalid() && !evidence.declarations().isEmpty()
                && evidence.declarations().stream().allMatch(types -> types.stream().anyMatch(accepts));
    }

    /** Resolve the precise call when PSI provides it. Never guess between different overload return types. */
    static Optional<String> returnType(MethodModel method, DependencyModel dependency, String invocation,
                                       ProjectSymbolSnapshot symbols) {
        MethodCallExpr call;
        try {
            var parsed = StaticJavaParser.parseExpression(invocation);
            if (!(parsed instanceof MethodCallExpr direct)) return Optional.empty();
            call = direct;
        } catch (ParseProblemException invalid) {
            return Optional.empty();
        }
        var answer = resolve(method, dependency, invocation, call.getNameAsString(), call.getArguments().size(), symbols);
        return answer.invalid() || answer.type().isBlank() ? Optional.empty() : Optional.of(answer.type());
    }

    private static Evidence resolve(MethodModel method, DependencyModel dependency, String invocation,
                                    String methodName, int argumentCount, ProjectSymbolSnapshot symbols) {
        String fullCall = dependency.getFieldName() + "." + invocation;
        var expressions = dependency.isMethodParameter() ? Set.of(fullCall) : Set.of(fullCall, "this." + fullCall);
        var returns = new LinkedHashSet<String>();
        var declarations = new ArrayList<List<String>>();
        for (var context : method.getCallContexts()) {
            if (context.getExpression() == null || !expressions.contains(context.getExpression())) continue;
            if ("STATIC_CALL".equals(context.getKind()) || "UNMOCKABLE_CALL".equals(context.getKind())) return INVALID;
            if (context.getReturnType() != null && !context.getReturnType().isBlank()) {
                returns.add(context.getReturnType());
                declarations.add(context.getDeclaredThrows());
            }
        }
        if (symbols != null) {
            var ids = new HashSet<String>();
            for (String fact : symbols.getResolvedCalls()) {
                int separator = fact.lastIndexOf(" -> ");
                if (separator > 0 && expressions.contains(fact.substring(0, separator))) ids.add(fact.substring(separator + 4));
            }
            if (ids.size() > 1) return INVALID;
            String owner = dependency.getFieldType().replaceFirst("<.*", "").trim();
            var receivers = ProjectTypeLookup.candidates(method, symbols, owner);
            if (receivers.size() > 1) return INVALID;
            var owners = receivers;
            if (!ids.isEmpty()) {
                String id = ids.iterator().next();
                owners = symbols.getTypes().stream().filter(t -> id.startsWith(t.getQualifiedName() + "#")).toList();
                if (owners.size() != 1 || receivers.size() != 1) return INVALID;
                var receiver = receivers.get(0);
                String declaring = owners.get(0).getQualifiedName();
                if (!declaring.equals(receiver.getQualifiedName()) && receiver.getSuperTypes().stream()
                        .noneMatch(parent -> parent.equals(declaring) || parent.startsWith(declaring + "<"))) return INVALID;
            }
            for (var type : owners) for (var member : type.getMethods()) {
                if (!member.getName().equals(methodName) || member.isConstructor()) continue;
                if (!ids.isEmpty() && !ids.contains(member.getId())) continue;
                int arity = member.getParameterTypes().size();
                if (member.isVarArgs() ? argumentCount < arity - 1 : argumentCount != arity) continue;
                if (member.isStaticMethod() || member.isFinalMethod() || !member.isResolved()
                        || "private".equals(member.getVisibility())) return INVALID;
                declarations.add(member.getThrownTypes());
                if (!member.getReturnType().isBlank()) returns.add(member.getReturnType());
            }
        }
        if (returns.stream().map(t -> sourceName(method, t)).distinct().count() > 1)
            return INVALID;
        return new Evidence(returns.stream().max(Comparator.comparingInt(String::length)).orElse(""), false, declarations);
    }

    /** Compare local declarations such as Optional<Order> with fully qualified PSI signatures. */
    static String sourceName(MethodModel method, String type) {
        return QUALIFIED_NAME.matcher(type.replace(" ", "")).replaceAll(match -> {
            String name = match.group();
            int dot = name.lastIndexOf('.');
            String owner = name.substring(0, dot);
            boolean visible = owner.equals("java.lang") || owner.equals(method.getPackageName())
                    || method.getImports().contains(name) || method.getImports().contains(owner + ".*");
            return Matcher.quoteReplacement(visible ? name.substring(dot + 1) : name);
        });
    }
}
