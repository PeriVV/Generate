package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ParameterModel;
import com.casc.unittestagent.model.TestDataRangeConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * 为方法参数补充普通值、边界值和非法值。
 * 该类连接参数模型与随机数据生成器，使场景规划阶段可以直接复用已计算的测试数据。
 * 它与同包内的模型、生成器或 UI 组件协作，但自身只保留当前层级需要承担的职责。
 */
public class TestDataGenerator {
    private final RandomTestDataGenerator generator = new RandomTestDataGenerator();

    /**
     * 为方法参数填充测试数据候选值。
     * 普通值、边界值和非法值在这里集中计算，后续场景规划和代码生成只消费结果。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param methodModel 源码分析得到的被测方法模型
     */
    public void enrich(MethodModel methodModel) {
        if (methodModel == null || methodModel.getParameters() == null) {
            return;
        }

        for (ParameterModel parameter : methodModel.getParameters()) {
            var minimum = methodModel.getExecutionPaths().parameterMinimums().stream()
                    .filter(bound -> bound.parameterName().equals(parameter.getName())).findFirst();
            if (minimum.isPresent()) {
                int limit = minimum.get().minimum();
                parameter.setNormalValues(List.of(Integer.toString(limit)));
                parameter.setBoundaryValues(List.of(Integer.toString(limit)));
                parameter.setInvalidValues(List.of(Integer.toString(limit - 1)));
                continue;
            }
            var samples = generator.forParameter(methodModel, parameter);
            String type = parameter.getType();
            parameter.setNormalValues(List.of(samples.generateValidValueExpression(type)));
            List<String> boundaryValues = new ArrayList<>();
            List<String> invalidValues = new ArrayList<>();
            if (TestDataRangeConfigManager.findByType(type).filter(this::hasNumericBoundary).isPresent()) {
                String min = samples.minValueExpression(type);
                String max = samples.maxValueExpression(type);
                boundaryValues.add(min);
                if (!max.equals(min)) boundaryValues.add(max);
                if (!parameter.isNullable()) {
                    String below = samples.belowMinValueExpression(type);
                    if (!below.equals(min)) invalidValues.add(below);
                }
            }
            parameter.setBoundaryValues(boundaryValues);
            parameter.setInvalidValues(invalidValues);
        }
    }

    private boolean hasNumericBoundary(TestDataRangeConfig config) {
        return config != null && !config.isCandidateType()
                && config.getMinValue() != null && config.getMaxValue() != null;
    }
}
