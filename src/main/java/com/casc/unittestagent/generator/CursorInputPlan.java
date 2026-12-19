package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;
import java.util.function.Predicate;

import static com.casc.unittestagent.model.TestStrategy.*;

/** A cursor has state: prepare real elements and stub only the downstream collaborator. */
record CursorInputPlan(String parameter, DependencyModel factory, List<Example> examples) {
    private static final String PREFIX = "SOURCE_CURSOR_";
    record Example(String id, String label, String type, Map<String, String> inputs, BranchMockPlan answer,
                   List<String> checks, String guard, String exception, Set<TestStrategy> strategies) {}

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence() != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    Optional<Example> match(TestScenario scenario, Predicate<DependencyModel> enabled) {
        return examples.stream().filter(e -> (PREFIX + e.id()).equals(scenario.getOracleEvidence())
                && e.inputs().equals(scenario.getInputValues()) && e.type().equals(scenario.getType())
                && (e.guard().isEmpty() || scenario.getCoveredBranches().equals(List.of(e.guard())))
                && (e.answer().stubs().isEmpty() || factory != null && enabled.test(factory))).findFirst();
    }

    List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        var plans = new ArrayList<TestScenario>();
        for (var example : examples) {
            var tags = EnumSet.copyOf(example.strategies());
            tags.retainAll(selection.strategies());
            if (tags.isEmpty()) continue;
            var scene = new TestScenario();
            String methodName = method.getMethodName();
            String name = "should" + example.id() + "When" + Character.toUpperCase(methodName.charAt(0))
                    + methodName.substring(1) + "Called";
            scene.setMethodNameEn(name);
            scene.setName(name);
            scene.setType(example.type());
            scene.setDisplayNameCn(example.label());
            scene.setDescription("使用实际可读取的输入，核对返回结果和读取位置。");
            scene.setInputValues(example.inputs());
            scene.setStrategies(tags);
            scene.setOracleEvidence(PREFIX + example.id());
            scene.setOracleKind(example.exception().isEmpty() ? "RETURN_VALUE" : "EXCEPTION");
            scene.setOracleConfidence("MEDIUM");
            if (!example.guard().isEmpty()) scene.setCoveredBranches(List.of(example.guard()));
            if ("EXCEPTION".equals(example.type()) && example.exception().isEmpty()) {
                scene.setRequiresModelPlanning(true);
                scene.setOracleConfidence("LOW");
                scene.setOracleKind("EXCEPTION");
                scene.setDescription("空输入对应的异常类型无法确认或在测试中不可见，请核对该路径。");
            } else {
                scene.getExpectedAssertions().add(example.answer().expected().map(v -> "返回 " + v)
                        .orElse("抛出 " + example.exception()));
            }
            scene.getExpectedAssertions().addAll(example.checks());
            plans.add(scene);
        }
        return plans;
    }

    static Optional<CursorInputPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        var source = method.getCursorInput();
        if (source == null || method.getBranches().isEmpty() || method.getMethodBodyText() == null) return Optional.empty();
        try {
            var statements = StaticJavaParser.parseBlock(method.getMethodBodyText()).getStatements();
            String cursor = source.parameter();
            String more = cursor + (source.iterator() ? ".hasNext()" : ".hasMoreTokens()");
            String next = cursor + (source.iterator() ? ".next()" : ".nextToken()");
            var guard = method.getBranches().get(0);
            if (statements.size() < 2 || !(statements.get(0) instanceof IfStmt first)
                    || first.getElseStmt().isPresent() || !first.getCondition().toString().equals("!" + more)
                    || !first.getCondition().toString().equals(guard.getCondition())) return Optional.empty();
            Statement empty = first.getThenStmt();
            if (empty instanceof BlockStmt block && block.getStatements().size() == 1) empty = block.getStatement(0);
            String exception = "";
            Optional<String> fallback = Optional.empty();
            if (empty instanceof ThrowStmt) {
                if (guard.isExceptionTypeResolved()) exception = guard.getExceptionType();
            }
            else if (empty instanceof ReturnStmt ret && ret.getExpression().filter(v ->
                    v.isStringLiteralExpr() || v.isNullLiteralExpr()).isPresent()) fallback = ret.getExpression().map(Object::toString);
            else return Optional.empty();

            var examples = new ArrayList<Example>();
            DependencyModel factory = null;
            if (statements.size() == 2 && statements.get(1) instanceof ReturnStmt ret
                    && ret.getExpression().orElse(null) instanceof MethodCallExpr call && validToken(source, "alpha")) {
                BranchMockPlan value;
                if (call.toString().equals(next) && Set.of("String", "java.lang.String").contains(method.getReturnType())) {
                    value = new BranchMockPlan(List.of(), Optional.of("\"alpha\""), false);
                } else {
                    if (method.isStaticMethod() || call.getArguments().size() != 1
                            || !call.getArgument(0).toString().equals(next)) return Optional.empty();
                    String receiver = call.getScope().map(Object::toString).orElse("").replaceFirst("^this\\.", "");
                    factory = method.getDependencies().stream().filter(d -> receiver.equals(d.getFieldName())).findFirst().orElse(null);
                    if (factory == null) return Optional.empty();
                    value = BranchMockPlan.cursorResult(method, symbols, factory, call, new StringLiteralExpr("alpha"));
                    if (value == null) return Optional.empty();
                }
                examples.add(single(method, "alpha", value, more));
                String separator = separator(source, "");
                if (source.iterator() || !separator.isEmpty() && !source.keepDelimiters() && validToken(source, "beta")) {
                    examples.add(new Example("PreserveNext", "只消费首项并保留下一项", "BOUNDARY",
                            inputs(method, "alpha" + separator + "beta", true), value, List.of("assertEquals(\"beta\", " + next + ");"),
                            "", "", Set.of(BOUNDARY_VALUE, BRANCH_COVERAGE)));
                }
            } else {
                var chain = factory(method, symbols, statements, next, more);
                if (chain == null) return Optional.empty();
                factory = chain.factory();
                examples.add(single(method, "java.lang.String", chain.answer("String"), more));
                if (!chain.separator().isEmpty()) {
                    String token = "java.lang.Integer", sep = chain.separator();
                    examples.add(new Example("LeaveSeparator", "把分隔符留给后续读取", "BOUNDARY",
                            inputs(method, token + sep + "java.lang.String", false), chain.answer("Integer"),
                            List.of("assertEquals(" + quote(sep) + ", " + next + ");",
                                    "assertEquals(\"java.lang.String\", " + next + ");"), "", "",
                            Set.of(BOUNDARY_VALUE, BRANCH_COVERAGE)));
                }
            }
            var tags = EnumSet.of(BOUNDARY_VALUE, BRANCH_COVERAGE);
            if (empty instanceof ThrowStmt) tags.add(EXCEPTION_PATHS);
            examples.add(new Example("HandleEmpty", "空输入在读取前退出", empty instanceof ThrowStmt ? "EXCEPTION" : "BOUNDARY",
                    inputs(method, "", false), new BranchMockPlan(List.of(), fallback, false), List.of(),
                    guard.getCondition(), exception, tags));
            return Optional.of(new CursorInputPlan(cursor, factory, List.copyOf(examples)));
        } catch (ParseProblemException unsupported) {
            return Optional.empty();
        }
    }

    private static Example single(MethodModel method, String text, BranchMockPlan answer, String more) {
        return new Example("ConsumeFirst", "读取首项后检查结果与剩余输入", "NORMAL", inputs(method, text, false),
                answer, List.of("assertFalse(" + more + ");"), "", "", Set.of(EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE));
    }

    private static Map<String, String> inputs(MethodModel method, String text, boolean pair) {
        var cursor = method.getCursorInput();
        String initializer;
        if (!cursor.iterator()) initializer = "new " + method.getParameters().get(0).getType() + "(" + quote(text) + ")";
        else if (text.isEmpty()) initializer = "java.util.Collections.<String>emptyList().iterator()";
        else if (pair) initializer = "java.util.Arrays.asList(\"alpha\", \"beta\").iterator()";
        else initializer = "java.util.Collections.singletonList(" + quote(text) + ").iterator()";
        var inputs = new LinkedHashMap<String, String>();
        inputs.put(cursor.parameter(), initializer);
        if (method.getParameters().size() == 2) inputs.put(method.getParameters().get(1).getName(), "1");
        return Map.copyOf(inputs);
    }

    private static String quote(String value) {
        return new StringLiteralExpr().setString(value).toString();
    }

    private static boolean validToken(MethodModel.CursorInput source, String token) {
        return token.chars().noneMatch(c -> source.delimiters().indexOf(c) >= 0);
    }

    private static String separator(MethodModel.CursorInput source, String excluded) {
        return List.of(",", ";", " ", "|", ">", ":").stream().filter(s -> !excluded.equals(s)
                && source.delimiters().contains(s)).findFirst().orElse("");
    }

    private record Factory(DependencyModel factory, String lookup, String build, String type, String variable,
                           String separator) {
        BranchMockPlan answer(String name) {
            String receiver = factory.getFieldName();
            var stubs = List.of(type + " " + variable + " = mock(" + type + ".class);",
                    "doReturn(" + name + ".class).when(" + receiver + ")." + lookup + "(\"java.lang." + name + "\");",
                    "when(" + receiver + "." + build + "(isNull(), eq(" + name + ".class), any())).thenReturn(" + variable + ");");
            return new BranchMockPlan(stubs, Optional.of(variable), true);
        }
    }

    /** A class token is resolved by a helper, then passed unchanged into a typed factory call.
     * The binding argument is created inside production code and must not be evaluated in the test. */
    private static Factory factory(MethodModel method, ProjectSymbolSnapshot symbols, List<Statement> body,
                                   String next, String more) {
        var source = method.getCursorInput();
        if (symbols == null || body.size() < 3 || body.size() > 4 || method.isStaticMethod()
                || source.helper().isEmpty() || !validToken(source, "java.lang.String")
                || !(body.get(1) instanceof ExpressionStmt s) || !(s.getExpression() instanceof VariableDeclarationExpr vars)
                || vars.getVariables().size() != 1 || !vars.getVariable(0).getTypeAsString().equals("Class<?>")
                || !(vars.getVariable(0).getInitializer().orElse(null) instanceof MethodCallExpr resolve)
                || resolve.getScope().isPresent() || !resolve.getNameAsString().equals(source.helper())
                || resolve.getArguments().isEmpty() || !resolve.getArgument(0).toString().equals(next)
                || resolve.getArguments().size() > 2 || resolve.getArguments().size() == 2
                && !resolve.getArgument(1).toString().equals(source.parameter())
                || !(body.get(body.size() - 1) instanceof ReturnStmt exit)
                || !(exit.getExpression().orElse(null) instanceof MethodCallExpr build)
                || !build.getScope().map(Object::toString).orElse("").equals(source.field())
                || build.getArguments().size() != 3 || !build.getArgument(0).isNullLiteralExpr()
                || !build.getArgument(1).toString().equals(vars.getVariable(0).getNameAsString())
                || !(build.getArgument(2) instanceof MethodCallExpr binding) || !binding.getArguments().isEmpty()
                || binding.getScope().isEmpty() || !binding.getScope().get().isNameExpr()) return null;

        String sep = "";
        if (body.size() == 4) {
            if (!(body.get(2) instanceof IfStmt condition) || !condition.getCondition().toString().equals(more)
                    || condition.getElseStmt().isPresent()) return null;
            sep = returnedSeparator(condition, source, next);
        }
        var dependency = method.getDependencies().stream().filter(d -> d.getFieldName().equals(source.field())
                && !d.isInternallyOwned() && !d.isMethodParameter()).findFirst().orElse(null);
        if (dependency == null || !dependency.getCallExpressions().contains(build.clone().removeScope().toString())) return null;
        var owner = symbol(method, symbols, dependency.getFieldType());
        var result = symbol(method, symbols, method.getReturnType());
        if (owner == null || result == null || result.isFinalType() || result.isSealedType()
                || !Set.of("class", "interface").contains(result.getKind())
                || JUnitMockitoTestGenerator.isUnmockableValueType(method.getReturnType())) return null;
        var lookup = member(owner, method, source.resolver(), 1);
        var terminal = member(owner, method, build.getNameAsString(), 3);
        if (lookup == null || terminal == null || !isClass(lookup.getReturnType())
                || !Set.of("String", "java.lang.String").contains(lookup.getParameterTypes().get(0))
                || !isClass(terminal.getParameterTypes().get(1))
                || !simple(terminal.getParameterTypes().get(2)).equals(binding.getScope().get().toString())
                || !(method.getReturnType().equals(terminal.getReturnType()) || result.getQualifiedName().equals(terminal.getReturnType()))) return null;
        String variable = "expectedType";
        var names = new HashSet<String>();
        names.add(com.casc.unittestagent.util.StringUtils.lowerCamel(method.getClassName()));
        method.getParameters().forEach(p -> names.add(p.getName()));
        method.getDependencies().forEach(d -> names.add(d.getFieldName()));
        while (names.contains(variable)) variable += "Value";
        return new Factory(dependency, lookup.getName(), terminal.getName(), result.getQualifiedName(), variable, sep);
    }

    private static String returnedSeparator(IfStmt condition, MethodModel.CursorInput source, String next) {
        if (!source.keepDelimiters() || source.pushBack().isEmpty() || !validToken(source, "java.lang.Integer")
                || !(condition.getThenStmt() instanceof BlockStmt block) || block.getStatements().size() != 3
                || !(block.getStatement(0) instanceof ExpressionStmt first)
                || !(first.getExpression() instanceof VariableDeclarationExpr vars) || vars.getVariables().size() != 1
                || !vars.getVariable(0).getInitializer().map(Object::toString).orElse("").equals(next)
                || !(block.getStatement(1) instanceof IfStmt special) || special.getElseStmt().isPresent()
                || !(special.getCondition() instanceof MethodCallExpr match) || !match.getNameAsString().equals("equals")
                || !(match.getScope().orElse(null) instanceof StringLiteralExpr specialToken)
                || match.getArguments().size() != 1 || !match.getArgument(0).toString().equals(vars.getVariable(0).getNameAsString())
                || !(block.getStatement(2) instanceof ExpressionStmt push)
                || !push.getExpression().toString().equals(source.parameter() + "." + source.pushBack()
                + "(" + vars.getVariable(0).getNameAsString() + ")")) return "";
        return separator(source, specialToken.asString());
    }

    private static TypeSymbol symbol(MethodModel method, ProjectSymbolSnapshot snapshot, String name) {
        var candidates = ProjectTypeLookup.candidates(method, snapshot, name);
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    private static CallableSymbol member(TypeSymbol owner, MethodModel method, String name, int count) {
        var matches = owner.getMethods().stream().filter(m -> m.getName().equals(name)
                && (m.isVarArgs() ? count >= m.getParameterTypes().size() - 1 : m.getParameterTypes().size() == count)).toList();
        if (matches.size() != 1) return null;
        var member = matches.get(0);
        boolean samePackage = owner.getQualifiedName().equals(method.getPackageName() + "." + simple(owner.getQualifiedName()));
        if (member.isStaticMethod() || member.isVarArgs() || !member.isResolved() || member.isConstructor()
                || "private".equals(member.getVisibility()) || !samePackage && !"public".equals(member.getVisibility())) return null;
        return member;
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static boolean isClass(String type) {
        return Set.of("Class<?>", "java.lang.Class<?>").contains(type);
    }
}
