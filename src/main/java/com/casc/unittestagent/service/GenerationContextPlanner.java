package com.casc.unittestagent.service;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.*;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import java.util.*;

/** Evidence is classified before generation. Source-derived drafts never become independent authority. */
public final class GenerationContextPlanner {
    private GenerationContextPlanner() { }
    public static void prepare(com.intellij.openapi.project.Project project, GenerationResult result, String source, String location, String environmentHash) {
        prepare(result,source,location,environmentHash);
        if (result.getFixturePlan()!=null) result.setFixturePlan(FixturePlanCache.reuse(project,result.getFixturePlan()));
    }
    public static void prepare(GenerationResult result, String source, String location, String environmentHash) {
        var method = result.getMethodModel(); if (method == null) return;
        String sourceHash = method.getAnalyzedSourceHash();
        String owner = result.getSymbolSnapshot() == null || result.getSymbolSnapshot().getTargetType() == null || result.getSymbolSnapshot().getTargetType().isBlank() ? method.getClassName() : result.getSymbolSnapshot().getTargetType();
        var constructors = new ArrayList<String>(); var fields = new ArrayList<String>(); var properties = new ArrayList<String>();
        if (result.getSymbolSnapshot() != null) result.getSymbolSnapshot().getTypes().stream()
                .filter(t -> t.getQualifiedName().equals(owner)).forEach(t -> t.getConstructors().forEach(c -> constructors.add(c.getId())));
        try {
            String simple = method.getClassName().replace('$', '.'); simple = simple.substring(simple.lastIndexOf('.') + 1);
            final String name = simple;
            JavaSourceParsing.parse(source).findAll(ClassOrInterfaceDeclaration.class).stream()
                    .filter(c -> c.getNameAsString().equals(name)).findFirst().ifPresent(c -> c.getFields().forEach(f -> {
                        String declaration=f.toString(); fields.add(declaration.substring(0,Math.min(1200,declaration.length())));
                        f.getAnnotations().stream().filter(a -> Set.of("Value", "ConfigurationProperties").contains(a.getName().getIdentifier()))
                                .forEach(a -> properties.add(a.toString()));
                    }));
        } catch (RuntimeException unavailable) { /* The existing parser/symbol diagnostics remain visible. */ }
        com.casc.unittestagent.coverage.SpringFixtureAnalyzer.properties(List.of(source==null?"":source))
                .forEach(binding -> properties.add(binding.toString()));
        result.setFixturePlan(new FixturePlan(owner, sourceHash, environmentHash, policyHash(result), constructors, fields, properties, "", ""));
        var names = new HashMap<String, Integer>();
        result.getScenarios().stream().filter(s -> s.isEnabled() && s.getType() != null && !s.getType().endsWith("_REASON"))
                .forEach(s -> names.merge(String.valueOf(s.getMethodNameEn()), 1, Integer::sum));
        for (var scenario : result.getScenarios()) {
            String id = CodeFingerprint.sha256(method.getMethodId() + "|" + sourceHash + "|" + scenario.getType()
                    + "|" + scenario.getMethodNameEn() + "|" + new TreeMap<>(scenario.getInputValues())
                    + "|" + scenario.getInputExpressions() + "|" + scenario.getTargetConditions() + "|" + scenario.getExpectedAssertions()
                    + (scenario.getType()!=null && scenario.getType().endsWith("_REASON")?"|"+scenario.getDescription():""));
            scenario.setScenarioId(id); scenario.setReadinessAssessed(true);
            boolean requirement = "USER_REQUIREMENT".equals(scenario.getOracleEvidence()) && !scenario.getExpectedAssertions().isEmpty();
            boolean sourceAvailable = source != null && !source.isBlank() && method.getMethodBodyText() != null
                    && !method.getMethodBodyText().isBlank() && !sourceHash.isBlank();
            boolean duplicate = names.getOrDefault(String.valueOf(scenario.getMethodNameEn()), 0) > 1;
            boolean invalidName = scenario.getMethodNameEn()==null || !scenario.getMethodNameEn().matches("[A-Za-z_$][A-Za-z0-9_$]*")
                    || !javax.lang.model.SourceVersion.isIdentifier(scenario.getMethodNameEn())
                    || javax.lang.model.SourceVersion.isKeyword(scenario.getMethodNameEn());
            var readiness = duplicate || invalidName ? ScenarioReadiness.NEEDS_CONFIRMATION : requirement ? ScenarioReadiness.CONTRACT_BACKED
                    : sourceAvailable ? ScenarioReadiness.IMPLEMENTATION_DERIVED : ScenarioReadiness.NEEDS_CONFIRMATION;
            scenario.setReadiness(readiness);
            scenario.setReadinessReason(duplicate || invalidName ? "请指定合法且唯一的英文测试方法名。" : requirement ? "用户提供了此场景的期望及适用范围。"
                    : sourceAvailable ? "依据当前实现生成行为回归草稿；运行通过不代表独立契约已确认。" : "缺少可核验实现或独立期望，请补充输入、期望和依据。");
            scenario.setEvidenceReferences(readiness == ScenarioReadiness.NEEDS_CONFIRMATION ? List.of() : List.of(new ScenarioEvidence(
                    (requirement ? "USER_REQUIREMENT:" : "IMPLEMENTATION:") + id, requirement ? "USER_REQUIREMENT" : "PRODUCTION_SOURCE",
                    location + ":" + method.getSourceStartLine() + "#" + method.getMethodId(), sourceHash, id, scenario.getExpectedAssertions())));
        }
    }
    public static String policyHash(GenerationResult result) {
        var strategy = result.isUseLlmMockStrategy() ? result.getLlmMockStrategy() : result.getMockStrategy();
        if (strategy == null) return CodeFingerprint.sha256("FORBIDDEN");
        String requirements = strategy.getUserRequirements();
        var rows = new ArrayList<String>();
        if (strategy.getStrategyItems() != null) for (var row : strategy.getStrategyItems())
            rows.add(row.isGenerate() + "|" + row.getDependencyType() + "|" + row.getObjectName() + "|" + row.getMethodName()
                    + "|" + row.getMockitoStrategy() + (requirements.isBlank() ? "" : "|" + row.getRemark()));
        return CodeFingerprint.sha256(strategy.getMockFields() + "|" + strategy.getWhenRules() + "|" + strategy.getVerifyRules()
                + "|" + strategy.getNeverRules() + "|" + rows + (requirements.isBlank() ? "" : "|" + requirements));
    }
}
