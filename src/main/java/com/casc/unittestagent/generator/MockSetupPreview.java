package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.GenerationResult;

import java.util.ArrayList;
import java.util.function.Predicate;

/** Read-only explanation of the current choices, recomputed when the preview is opened. */
public final class MockSetupPreview {
    private MockSetupPreview() {}

    public static String describe(GenerationResult result) {
        return describe(result, false);
    }

    /** The model receives only selected setup evidence, not the UI's guidance or an additional request. */
    public static String generationNotes(GenerationResult result) {
        String notes = describe(result, true);
        if (notes.isBlank()) return "";
        if (notes.length() > 2400) {
            int lastLine = notes.lastIndexOf('\n', 2400);
            if (lastLine <= 0) return "";
            notes = notes.substring(0, lastLine);
        }
        return "\n当前静态策略的装配及路径证据，结合依赖签名核对，仅为实际到达的调用打桩。"
                + "样例值需按业务调整，优先遵守用户选择。\n" + notes;
    }

    private static String describe(GenerationResult result, boolean generation) {
        if (result == null || result.getMethodModel() == null || result.getMockStrategy() == null)
            return generation ? "" : "完成静态分析并选择场景后，可在这里检查 Mock 装配。";
        var method = result.getMethodModel();
        String problem = MockCallSupport.accessProblem(method);
        if (!problem.isEmpty()) return generation ? "" : problem;
        var strategy = result.getMockStrategy();
        var symbols = result.getSymbolSnapshot();
        var lines = new ArrayList<String>();
        Predicate<DependencyModel> selected = d -> JUnitMockitoTestGenerator.suppliesMock(d, strategy);
        var construction = ExplicitMockConstruction.expression(method,
                d -> JUnitMockitoTestGenerator.shouldGenerateFieldMock(d, strategy));
        construction.ifPresent(code -> lines.add("初始化 Mock 后显式构造被测对象，避免同类型依赖混用或配置值为空。请核对样例值。\n" + code));
        if (!generation) for (var dependency : method.getDependencies()) {
            if (dependency.isInternallyOwned()) {
                lines.add(dependency.getFieldName() + " 由被测类自行维护，应通过公开入口准备数据。");
            } else if (selected.test(dependency)) {
                String name = dependency.getFieldName();
                String usage = dependency.getCallExpressions().stream().limit(4).map(call -> name + "." + call)
                        .collect(java.util.stream.Collectors.joining("、"));
                String role = dependency.isMethodParameter() ? "作为方法参数传入" :
                        construction.isPresent() ? "按构造参数绑定" : "核对 @InjectMocks 注入的实例";
                lines.add(name + "  ·  " + role + (usage.isBlank() ? "" : "\n源码调用  " + usage));
            }
        }
        var lookup = OptionalLookup.find(method, symbols).orElse(null);
        var delegation = DirectOptionalDelegation.find(method).orElse(null);
        var planner = BranchMockPlan.prepare(method);
        var interactions = InteractionPlan.find(method, symbols);
        var validation = SpringValidationPlan.find(method, symbols);
        var cursor = CursorInputPlan.find(method, symbols);
        var textPlan = construction.isEmpty() ? null : DelimitedTextPlan.find(method, symbols)
                .filter(p -> selected.test(p.callback())).orElse(null);
        int planned = 0;
        for (var scenario : result.getScenarios()) {
            if (!scenario.isEnabled() || scenario.isRequiresModelPlanning() || scenario.getType() == null
                    || scenario.getType().endsWith("_REASON")) continue;
            Predicate<DependencyModel> available = selected.and(d -> !JUnitMockitoTestGenerator.explicitlyNull(d, scenario));
            String detail;
            if (SpringValidationPlan.applies(scenario)) {
                var example = validation.flatMap(p -> p.match(scenario, strategy)).orElse(null);
                if (example == null && generation) continue;
                detail = describeInteraction(example);
            } else if (InteractionPlan.applies(scenario)) {
                var example = interactions.flatMap(p -> p.match(scenario, available)).orElse(null);
                if (example == null && generation) continue;
                detail = describeInteraction(example);
            } else if (CursorInputPlan.applies(scenario)) {
                var example = cursor.flatMap(p -> p.match(scenario, available)).orElse(null);
                if (example == null) {
                    if (generation) continue;
                    detail = "工厂未启用、签名缺失或输入已变化，请重新规划此场景。";
                } else {
                    String input = method.getCursorInput().parameter();
                    detail = "使用真实输入保留读取位置，" + input + " = " + example.inputs().get(input)
                            + "\n" + (example.answer().stubs().isEmpty() ? "此路径不打桩。" : String.join("\n", example.answer().stubs()))
                            + "\n" + String.join("\n", scenario.getExpectedAssertions());
                }
            } else if (DelimitedTextPlan.applies(scenario)) {
                var example = textPlan == null ? null : textPlan.match(scenario).orElse(null);
                if (example == null) {
                    if (generation) continue;
                    detail = "回调未启用或输入已变化，请核对依赖和分隔符场景。";
                } else {
                    detail = textPlan.parameter() + " = " + example.input() + "\n"
                            + (example.stubs().isEmpty() ? "此路径不打桩。" : String.join("\n", example.stubs()))
                            + "\n预期返回 " + example.expected();
                }
            } else if (OptionalLookup.applies(scenario) && lookup != null && !lookup.matchesInputs(scenario)) {
                if (generation) continue;
                detail = "当前查询键与已选路径冲突，请核对输入后重新生成。";
            } else if (OptionalLookup.BYPASS.equals(scenario.getOracleEvidence()) && lookup != null && lookup.nullPath() != null) {
                detail = lookup.nullPath().parameter() + " = null，直接返回，此路径不打桩。";
            } else if (OptionalLookup.applies(scenario) || JUnitMockitoTestGenerator.isEvidenceBackedOptionalScenario(scenario)) {
                var query = OptionalLookup.applies(scenario) ? (lookup == null ? null : lookup.query()) : delegation;
                if (query == null || !available.test(query.dependency())) {
                    if (generation) continue;
                    detail = "查询依赖未启用或签名无法确认，此场景不会生成。";
                } else {
                    String response = "NORMAL".equals(scenario.getType()) ? "Optional.of(预期对象)" : "Optional.empty()";
                    detail = query.dependency().getFieldName() + "." + query.call() + " 应返回 " + response;
                }
            } else {
                var plan = planner.plan(scenario, scenario.getInputValues(), available, symbols);
                if (plan.stubs().isEmpty() && (generation || !BranchMockPlan.requiresStub(scenario))) continue;
                detail = plan.stubs().isEmpty() ? "缺少启用的依赖或返回类型证据，无法安全打桩。" : String.join("\n", plan.stubs());
            }
            lines.add(scenario.getDisplayNameCn() + "  ·  " + scenario.getMethodNameEn() + "\n" + detail);
            planned++;
        }
        if (generation) return String.join("\n", lines);
        if (planned == 0) lines.add("当前场景没有可确定的自动打桩。若调用结果影响分支，请补充具体参数、预期返回值或异常。");
        lines.add("此预览按静态策略推导。生成时还会检查项目的 Mockito 依赖。只有业务明确要求交互次数时才添加 verify。");
        return String.join("\n\n", lines);
    }

    private static String describeInteraction(MockInteraction example) {
        if (example == null) return "缺少启用的依赖，或输入与交互签名已变化，请核实后重新规划。";
        var statements = new ArrayList<>(example.stubs());
        if (!example.exceptionType().isEmpty()) statements.add("预期抛出 " + example.exceptionType());
        if (!example.expectedValue().isEmpty()) statements.add((example.exceptionType().isEmpty()
                ? "预期返回 " : "预期透传异常实例 ") + example.expectedValue());
        statements.add("调用被测方法后核对下列交互，次数依据当前实现，需按业务契约审阅。");
        statements.addAll(example.checks());
        return String.join("\n", statements);
    }
}
