package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import javax.lang.model.SourceVersion;
import java.util.*;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Match a name lookup with an integer fallback. Never load the project's enum in the IDE. */
record EnumLookupPlan(String input, String owner, String getter, List<String> constants, String onNull) {
    private static final String PREFIX = "SOURCE_ENUM_LOOKUP_";
    private static final String INVALID = "IllegalArgumentException";
    record Example(String id, String title, String type, String value, Optional<String> expected,
                   String exceptionType, Set<TestStrategy> strategies) {}

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence() != null && scenario.getOracleEvidence().startsWith(PREFIX);
    }

    /** The only expressions allowed into generated tests are the ones rebuilt from current source and symbols. */
    Optional<Example> match(TestScenario scenario) {
        if (!applies(scenario)) return Optional.empty();
        return examples().stream().filter(example ->
                (PREFIX + example.id).equals(scenario.getOracleEvidence()) && example.type.equals(scenario.getType())
                        && Map.of(input, example.value).equals(scenario.getInputValues())).findFirst();
    }

    static List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection, ProjectSymbolSnapshot symbols) {
        var plan = find(method, symbols).orElse(null);
        if (plan == null) return List.of();
        var scenarios = new ArrayList<TestScenario>();
        for (var example : plan.examples()) {
            var tags = EnumSet.copyOf(example.strategies);
            tags.retainAll(selection.strategies());
            if (tags.isEmpty()) continue;
            String target = method.getMethodName();
            String name = "shouldHandle" + example.id + "For" + Character.toUpperCase(target.charAt(0)) + target.substring(1);
            String outcome = example.expected.map(value -> "返回 " + value).orElse("抛出 " + example.exceptionType);
            var scenario = new TestScenario();
            scenario.setName(name);
            scenario.setMethodNameEn(name);
            scenario.setDisplayNameCn(example.title);
            scenario.setDescription(example.title + "，预期" + outcome + "。");
            scenario.setType(example.type);
            scenario.setStrategies(tags);
            scenario.setInputValues(Map.of(plan.input, example.value));
            scenario.setOracleKind(example.expected.isPresent() ? "RETURN_VALUE" : "EXCEPTION");
            scenario.setOracleEvidence(PREFIX + example.id);
            scenario.setOracleConfidence("HIGH");
            scenario.getExpectedAssertions().add(outcome);
            scenarios.add(scenario);
        }
        return scenarios;
    }

    private List<Example> examples() {
        String first = constants.get(0);
        String byName = owner + "." + first + "." + getter + "()";
        String byNumber = owner + "." + constants.get(constants.size() - 1) + "." + getter + "()";
        var normal = Set.of(EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE);
        var invalid = Set.of(EQUIVALENCE_PARTITIONING, BRANCH_COVERAGE, EXCEPTION_PATHS);
        var cases = new ArrayList<Example>();
        cases.add(new Example("EnumName", "按枚举名称 " + first + " 查找", "NORMAL", "\"" + first + "\"",
                Optional.of(byName), "", normal));
        cases.add(new Example("NumericCode", "按枚举代码的数字字符串查找", "NORMAL", "Integer.toString(" + byNumber + ")",
                Optional.of(byNumber), "", normal));
        cases.add(new Example("NullName", "输入为 null 时使用默认值", "BOUNDARY", "null", Optional.of(onNull), "",
                Set.of(BOUNDARY_VALUE, BRANCH_COVERAGE)));
        cases.add(new Example("InvalidName", "输入既非枚举名也非整数", "EXCEPTION", "\"!\"", Optional.empty(), INVALID, invalid));
        if (constants.size() < TypeSymbol.ENUM_SAMPLE_LIMIT) {
            // n codes cannot fill [0, n]. Keep only the n smaller candidates to bound memory even for extreme IDs.
            String entry = "item".equals(input) ? "enumItem" : "item";
            String id = "code".equals(input) ? "candidate" : "code";
            String absent = "Integer.toString(java.util.Arrays.stream(" + owner + ".values())"
                    + ".mapToInt(" + entry + " -> " + entry + "." + getter + "())"
                    + ".filter(" + id + " -> " + id + " >= 0 && " + id + " < " + constants.size() + ")"
                    + ".collect(java.util.BitSet::new, java.util.BitSet::set, java.util.BitSet::or).nextClearBit(0))";
            cases.add(new Example("UnknownCode", "数字不匹配任一枚举代码", "EXCEPTION", absent, Optional.empty(), INVALID, invalid));
        }
        return cases;
    }

    static Optional<EnumLookupPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        if (symbols == null || method == null || method.getMethodName() == null || method.getMethodName().isEmpty()
                || !"int".equals(method.getReturnType()) || method.getParameters().size() != 1
                || !Set.of("String", "java.lang.String").contains(method.getParameters().get(0).getType())) return Optional.empty();
        String body = method.getMethodBodyText(), input = method.getParameters().get(0).getName();
        if (body == null || !body.contains("valueOf") || !body.contains("parseInt") || !body.contains("values")
                || !SourceVersion.isName(input) || input.contains(".") || "java".equals(input)) return Optional.empty();
        try {
            var block = StaticJavaParser.parseBlock(body);
            if (block.getStatements().size() != 2 || !(block.getStatement(0) instanceof IfStmt guard)
                    || guard.getElseStmt().isPresent() || !(guard.getCondition() instanceof BinaryExpr test)
                    || !(test.getLeft().isNullLiteralExpr() && test.getRight().toString().equals(input)
                    || test.getRight().isNullLiteralExpr() && test.getLeft().toString().equals(input))) return Optional.empty();
            boolean earlyNull = test.getOperator() == BinaryExpr.Operator.EQUALS;
            if (!earlyNull && test.getOperator() != BinaryExpr.Operator.NOT_EQUALS) return Optional.empty();
            String fallback = returned(earlyNull ? guard.getThenStmt() : block.getStatement(1));
            if (!fallback.matches("0|-?[1-9][0-9]{0,9}")) return Optional.empty();
            String onNull = Integer.toString(Integer.parseInt(fallback));
            if (!(single(earlyNull ? block.getStatement(1) : guard.getThenStmt()) instanceof TryStmt names)
                    || !handles(names, INVALID) || !(single(names.getCatchClauses().get(0).getBody()) instanceof TryStmt numbers)
                    || !handles(numbers, "NumberFormatException")) return Optional.empty();
            var read = nameLookup(names.getTryBlock(), input, method);
            if (read == null || !numericLookup(numbers, input, read)) return Optional.empty();
            return resolve(method, symbols, read, input, onNull);
        } catch (ParseProblemException | NumberFormatException unsupported) {
            return Optional.empty();
        }
    }

    private record Read(String type, String getter) {}

    private static Read nameLookup(BlockStmt body, String input, MethodModel method) {
        int count = body.getStatements().size();
        if (count < 1 || count > 2 || !(body.getStatement(count - 1) instanceof ReturnStmt exit)
                || !(exit.getExpression().orElse(null) instanceof MethodCallExpr getter) || !getter.getArguments().isEmpty()
                || !(getter.getScope().orElse(null) instanceof MethodCallExpr lookup) || !lookup.getNameAsString().equals("valueOf")
                || lookup.getArguments().size() != 1 || !(lookup.getScope().orElse(null) instanceof NameExpr owner)) return null;
        Expression normalized = lookup.getArgument(0);
        if (count == 2) {
            var local = binding(body.getStatement(0), "String");
            if (local == null || !local.getNameAsString().equals(normalized.toString())) return null;
            normalized = local.getInitializer().orElse(null);
        }
        if (!(normalized instanceof MethodCallExpr upper) || !upper.getNameAsString().equals("toUpperCase")
                || !upper.getScope().map(Object::toString).orElse("").equals(input) || upper.getArguments().size() != 1) return null;
        String locale = upper.getArgument(0).toString();
        if (locale.startsWith("Locale.") && (method.getImports().contains("java.util.Locale")
                || method.getImports().contains("java.util.*"))) locale = "java.util." + locale;
        if (!Set.of("java.util.Locale.ENGLISH", "java.util.Locale.ROOT").contains(locale)) return null;
        return new Read(owner.getNameAsString(), getter.getNameAsString());
    }

    private static boolean numericLookup(TryStmt numbers, String input, Read read) {
        var statements = numbers.getTryBlock().getStatements();
        if (statements.size() != 3 || !(statements.get(1) instanceof ForEachStmt loop)
                || !(single(loop.getBody()) instanceof IfStmt guard) || guard.getElseStmt().isPresent()
                || !(guard.getCondition() instanceof BinaryExpr comparison) || comparison.getOperator() != BinaryExpr.Operator.EQUALS
                || !loop.getIterable().toString().equals(read.type + ".values()")
                || !Set.of("var", read.type).contains(loop.getVariableDeclarator().getType().asString())) return false;
        var number = binding(statements.get(0), "int");
        if (number == null || !number.getInitializer().map(Object::toString).orElse("").equals("Integer.parseInt(" + input + ")"))
            return false;
        String code = loop.getVariableDeclarator().getNameAsString() + "." + read.getter + "()";
        String parsed = number.getNameAsString();
        String left = comparison.getLeft().toString(), right = comparison.getRight().toString();
        var rejected = numbers.getCatchClauses().get(0);
        return (left.equals(code) && right.equals(parsed) || right.equals(code) && left.equals(parsed))
                && Set.of(parsed, code).contains(returned(guard.getThenStmt()))
                && rejects(statements.get(2), input, "") && rejects(single(rejected.getBody()), input, rejected.getParameter().getNameAsString());
    }

    private static boolean rejects(Statement statement, String input, String cause) {
        if (!(statement instanceof ThrowStmt thrown) || !(thrown.getExpression() instanceof ObjectCreationExpr error)
                || error.getScope().isPresent() || error.getAnonymousClassBody().isPresent()
                || !INVALID.equals(error.getType().asString())) return false;
        return error.getArguments().stream().allMatch(arg -> message(arg, input, cause));
    }

    private static boolean message(Expression arg, String input, String cause) {
        if (arg instanceof NameExpr name) return input.equals(name.getNameAsString()) || cause.equals(name.getNameAsString());
        return arg.isStringLiteralExpr() || arg instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS
                && message(sum.getLeft(), input, cause) && message(sum.getRight(), input, cause);
    }

    private static Optional<EnumLookupPlan> resolve(MethodModel method, ProjectSymbolSnapshot symbols,
                                                     Read read, String input, String onNull) {
        String prefix = method.getPackageName() == null || method.getPackageName().isEmpty() ? "" : method.getPackageName() + ".";
        if (!symbols.getTargetType().isBlank() && !symbols.getTargetType().equals(prefix + method.getClassName()))
            return Optional.empty();
        for (String name : List.of("String", "Integer", INVALID, "NumberFormatException", "Locale", read.type)) {
            if (name.equals(input) || name.equals(method.getClassName())
                    || method.getMemberClasses().stream().anyMatch(c -> name.equals(c.name()))
                    || method.getDependencies().stream().anyMatch(d -> name.equals(d.getFieldName()))) return Optional.empty();
            String jdk = ("Locale".equals(name) ? "java.util." : "java.lang.") + name;
            if (!name.equals(read.type) && method.getImports().stream().anyMatch(i -> i.endsWith("." + name) && !i.equals(jdk)))
                return Optional.empty();
        }
        var types = ProjectTypeLookup.candidates(method, symbols, read.type);
        if (types.size() != 1 || !"enum".equals(types.get(0).getKind()) || !types.get(0).isFinalType()) return Optional.empty();
        String qualified = types.get(0).getQualifiedName();
        String reference = qualified.equals(prefix + read.type) ? read.type : qualified;
        if (!SourceVersion.isName(qualified) || reference.startsWith(input + ".")) return Optional.empty();
        var type = types.get(0);
        var names = type.getEnumConstants();
        if (names.isEmpty() || names.stream().anyMatch(name -> !name.matches("[A-Z][A-Z_0-9]*"))
                || new HashSet<>(names).size() != names.size()) return Optional.empty();
        var getters = type.getMethods().stream().filter(m -> read.getter.equals(m.getName()) && m.getParameterTypes().isEmpty()).toList();
        if (getters.size() != 1) return Optional.empty();
        var getter = getters.get(0);
        if (!getter.isResolved() || getter.isStaticMethod() || getter.isAbstractMethod() || getter.isConstructor()
                || !getter.getThrownTypes().isEmpty() || !"int".equals(getter.getReturnType())
                || !"public".equals(getter.getVisibility()) || !qualified.equals(getter.getOwnerQualifiedName())
                || getter.getPropertyReadField() == null || !getter.getPropertyReadField().startsWith(qualified + "#"))
            return Optional.empty();
        return Optional.of(new EnumLookupPlan(input, reference, read.getter, names, onNull));
    }

    private static boolean handles(TryStmt statement, String type) {
        return statement.getResources().isEmpty() && statement.getFinallyBlock().isEmpty()
                && statement.getCatchClauses().size() == 1 && type.equals(statement.getCatchClauses().get(0).getParameter().getType().asString());
    }

    private static VariableDeclarator binding(Statement statement, String type) {
        if (!(statement instanceof ExpressionStmt expr) || !(expr.getExpression() instanceof VariableDeclarationExpr local)
                || local.getVariables().size() != 1) return null;
        var variable = local.getVariable(0);
        return Set.of("var", type).contains(variable.getType().asString()) ? variable : null;
    }

    private static String returned(Statement statement) {
        return single(statement) instanceof ReturnStmt exit ? exit.getExpression().map(Object::toString).orElse("") : "";
    }

    private static Statement single(Statement statement) {
        return statement instanceof BlockStmt block && block.getStatements().size() == 1 ? block.getStatement(0) : statement;
    }
}
