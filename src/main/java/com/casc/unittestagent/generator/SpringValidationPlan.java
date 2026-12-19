package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.model.ValidationRules.Rule;
import com.casc.unittestagent.util.CodeFingerprint;

import java.util.*;

import static com.casc.unittestagent.model.TestStrategy.*;

/** Build isolated field failures from one valid bean. Only stub the getters reached by that case. */
record SpringValidationPlan(String bean, String errors, List<Path> examples) {
    private static final String PREFIX = "SOURCE_VALIDATION_";
    private record Path(String id, String title, String type, Set<TestStrategy> tags, List<String> conditions,
                        String evidence, MockInteraction example) {}
    private enum Change { NONE, MISSING, BLANK, LIMIT, EXCESS, BYPASS, ALL_MISSING }

    static boolean applies(TestScenario scenario) {
        return scenario.getOracleEvidence().startsWith(PREFIX);
    }

    static Optional<SpringValidationPlan> find(MethodModel method, ProjectSymbolSnapshot symbols) {
        var validation = method.getValidationRules();
        if (validation == null || symbols == null || method.getParameters().size() != 2
                || !validation.body().equals(method.getMethodBodyText()) || !"void".equals(method.getReturnType()))
            return Optional.empty();
        String prefix = method.getPackageName() == null || method.getPackageName().isEmpty() ? "" : method.getPackageName() + ".";
        if (!symbols.getTargetType().isBlank() && !symbols.getTargetType().equals(prefix + method.getClassName()))
            return Optional.empty();
        var owner = mockable(method, symbols, validation.beanType());
        if (owner == null) return Optional.empty();
        var valid = new LinkedHashMap<Rule, String>();
        for (var rule : validation.rules()) {
            String type = resultType(owner, symbols, rule.getter());
            if (!rule.gate().isEmpty() && !Set.of("boolean", "Boolean", "java.lang.Boolean")
                    .contains(resultType(owner, symbols, rule.gate()))) return Optional.empty();
            if (rule.text() && !Set.of("String", "java.lang.String").contains(type)) return Optional.empty();
            String value = switch (type) {
                case "String", "java.lang.String" -> "\"A\"";
                case "java.time.LocalDate" -> "java.time.LocalDate.of(2000, 1, 1)";
                case "java.time.LocalDateTime" -> "java.time.LocalDateTime.of(2000, 1, 1, 0, 0)";
                case "java.lang.Integer" -> "Integer.valueOf(7)";
                case "java.lang.Long" -> "Long.valueOf(7L)";
                default -> {
                    var result = mockable(method, symbols, type);
                    yield result == null ? null : "mock(" + reference(result, prefix) + ".class)";
                }
            };
            if (value == null) return Optional.empty();
            valid.put(rule, value);
        }
        var builder = new Builder(method, reference(owner, prefix), valid);
        builder.add("Valid", "有效输入不应报错", null, Change.NONE);
        for (var rule : valid.keySet()) {
            String suffix = rule.getter().replaceFirst("^(get|is|has)", "");
            String field = rule.missing().get(0);
            builder.add("Missing" + suffix, field + " 为空", rule, Change.MISSING);
            if (rule.text()) builder.add("Blank" + suffix, field + " 仅有空白", rule, Change.BLANK);
            if (rule.maximum() > 0) {
                builder.add("Limit" + suffix, field + " 恰好达到长度上限 " + rule.maximum(), rule, Change.LIMIT);
                builder.add("Excess" + suffix, field + " 超出长度上限一位", rule, Change.EXCESS);
            }
            if (!rule.gate().isEmpty())
                builder.add("Skip" + suffix, rule.gate() + "() 为假时跳过 " + field, rule, Change.BYPASS);
        }
        if (valid.size() > 1) builder.add("AllMissing", "多个必填项同时缺失", null, Change.ALL_MISSING);
        return Optional.of(new SpringValidationPlan(builder.bean, builder.sink, List.copyOf(builder.paths)));
    }

    private static String reference(TypeSymbol type, String prefix) {
        String full = type.getQualifiedName();
        return full.startsWith(prefix) && full.indexOf('.', prefix.length()) < 0 ? full.substring(prefix.length()) : full;
    }

    private static TypeSymbol mockable(MethodModel method, ProjectSymbolSnapshot symbols, String type) {
        var types = ProjectTypeLookup.candidates(method, symbols, type);
        if (types.size() != 1 || JUnitMockitoTestGenerator.isUnmockableValueType(type)) return null;
        var t = types.get(0);
        return !t.isFinalType() && !t.isSealedType() && Set.of("class", "interface").contains(t.getKind())
                && !t.getQualifiedName().startsWith("java.") ? t : null;
    }

    /** PSI may index an inherited getter under its declaring class. Prefer the most specific declaration. */
    private static String resultType(TypeSymbol owner, ProjectSymbolSnapshot symbols, String getter) {
        var level = List.of(owner);
        var seen = new HashSet<String>();
        while (!level.isEmpty()) {
            var matches = level.stream().flatMap(t -> t.getMethods().stream())
                    .filter(m -> m.getName().equals(getter) && m.getParameterTypes().isEmpty()).toList();
            if (!matches.isEmpty()) {
                if (matches.size() > 1) return "";
                var member = matches.get(0);
                return member.isResolved() && "public".equals(member.getVisibility()) && !member.isStaticMethod()
                        && !member.isFinalMethod() && !member.isConstructor() ? member.getReturnType() : "";
            }
            var names = new HashSet<String>();
            for (var t : level) if (seen.add(t.getQualifiedName())) names.addAll(t.getSuperTypes());
            level = symbols.getTypes().stream().filter(t -> names.contains(t.getQualifiedName())).toList();
        }
        return "";
    }

    List<TestScenario> scenarios(MethodModel method, TestStrategySelection selection) {
        var result = new ArrayList<TestScenario>();
        for (var path : examples) {
            var tags = EnumSet.copyOf(path.tags);
            tags.retainAll(selection.strategies());
            if (tags.isEmpty()) continue;
            var scene = new TestScenario();
            String target = method.getMethodName();
            String name = "shouldCheck" + path.id + "For" + Character.toUpperCase(target.charAt(0)) + target.substring(1);
            scene.setName(name);
            scene.setMethodNameEn(name);
            scene.setDisplayNameCn(path.title);
            scene.setDescription(path.title + "，核对错误字段、错误码和消息，防止漏报或多报。");
            scene.setStrategies(tags);
            scene.setType(path.type);
            scene.setTargetConditions(path.conditions);
            scene.setOracleKind("INTERACTION");
            scene.setOracleEvidence(path.evidence);
            scene.setOracleConfidence("MEDIUM");
            scene.getExpectedAssertions().addAll(path.example.checks());
            result.add(scene);
        }
        return result;
    }

    Optional<MockInteraction> match(TestScenario scene, MockStrategy strategy) {
        if (!enabled(strategy, bean) || !enabled(strategy, errors) || !scene.getInputValues().isEmpty()
                || !scene.getCoveredBranches().isEmpty() || !scene.getInputExpressions().isEmpty()) return Optional.empty();
        return examples.stream().filter(p -> p.evidence.equals(scene.getOracleEvidence())
                && p.type.equals(scene.getType()) && p.conditions.equals(scene.getTargetConditions()))
                .map(Path::example).findFirst();
    }

    private boolean enabled(MockStrategy strategy, String name) {
        return strategy != null && strategy.getStrategyItems().stream().anyMatch(item -> name.equals(item.getSource())
                && item.isGenerate() && "localMock".equalsIgnoreCase(item.getMockitoStrategy()));
    }

    private static final class Builder {
        private final List<Path> paths = new ArrayList<>();
        private final Map<Rule, String> valid;
        private final String bean, sink, beanType, errorsType;
        private final String concrete;
        private final boolean cast;

        Builder(MethodModel method, String beanType, Map<Rule, String> valid) {
            this.bean = method.getParameters().get(0).getName();
            this.sink = method.getParameters().get(1).getName();
            this.beanType = beanType;
            this.errorsType = method.getParameters().get(1).getType();
            this.valid = valid;
            cast = Set.of("Object", "java.lang.Object").contains(method.getParameters().get(0).getType());
            String subject = com.casc.unittestagent.util.StringUtils.lowerCamel(method.getClassName());
            this.concrete = cast ? JUnitMockitoTestGenerator.availableName(method, "validatedBean", subject) : bean;
        }

        void add(String id, String title, Rule changed, Change change) {
            var setup = new ArrayList<String>();
            var checks = new ArrayList<String>();
            var conditions = new ArrayList<String>();
            setup.add(beanType + " " + concrete + " = mock(" + beanType + ".class);");
            if (cast) setup.add("Object " + bean + " = " + concrete + ";");
            setup.add(errorsType + " " + sink + " = mock(" + errorsType + ".class);");
            for (var rule : valid.keySet()) {
                Change current = rule == changed || change == Change.ALL_MISSING ? change : Change.NONE;
                if (!rule.gate().isEmpty()) {
                    boolean enter = current != Change.BYPASS;
                    stub(setup, conditions, concrete, rule.gate(), Boolean.toString(enter));
                    if (!enter) continue;
                }
                String value = switch (current) {
                    case ALL_MISSING, MISSING -> "null";
                    case BLANK -> "\"   \"";
                    case LIMIT, EXCESS -> "\"" + "a".repeat(rule.maximum() + (current == Change.EXCESS ? 1 : 0)) + "\"";
                    default -> valid.get(rule);
                };
                stub(setup, conditions, concrete, rule.getter(), value);
                var rejection = switch (current) {
                    case ALL_MISSING, MISSING, BLANK -> rule.missing();
                    case EXCESS -> rule.tooLong();
                    default -> List.<String>of();
                };
                if (!rejection.isEmpty())
                    checks.add("verify(" + sink + ").rejectValue(" + String.join(", ", rejection) + ");");
            }
            checks.add("verifyNoMoreInteractions(" + sink + ");");
            boolean boundary = change != Change.NONE && change != Change.ALL_MISSING && change != Change.BYPASS;
            var tags = EnumSet.of(BRANCH_COVERAGE);
            if (boundary) tags.add(BOUNDARY_VALUE);
            if (change != Change.LIMIT) tags.add(EQUIVALENCE_PARTITIONING);
            String proof = PREFIX + id + "_" + CodeFingerprint.sha256(setup + "\n" + checks);
            paths.add(new Path(id, title, boundary ? "BOUNDARY" : "NORMAL", tags, List.copyOf(conditions), proof,
                    new MockInteraction(setup, checks, "")));
        }

        private static void stub(List<String> setup, List<String> conditions, String bean, String getter, String value) {
            String call = bean + "." + getter + "()";
            // Construct a mock answer before starting a new stubbing operation.
            if (value.startsWith("mock(")) setup.add("doReturn(" + value + ").when(" + bean + ")." + getter + "();");
            else setup.add("when(" + call + ").thenReturn(" + value + ");");
            conditions.add(call + " → " + value);
        }
    }
}
