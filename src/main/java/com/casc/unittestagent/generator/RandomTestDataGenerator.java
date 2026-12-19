package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ParameterModel;
import com.casc.unittestagent.model.TestDataRangeConfig;
import com.casc.unittestagent.util.CodeFingerprint;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;

/**
 * 根据 Java 类型和用户配置生成可写入测试源码的字面量表达式。
 * 该类把随机取值、边界值和非法值的生成规则集中在一起，避免生成器到处散落类型判断。
 * 它与同包内的模型、生成器或 UI 组件协作，但自身只保留当前层级需要承担的职责。
 */
public class RandomTestDataGenerator {
    /** 字符串测试数据允许使用的字符集，避免生成需要转义的复杂字符。 */
    private static final String ASCII = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_";

    private final Long seed;
    private final int slot;

    /** 无参入口仍用于用户主动请求的随机样本。 */
    public RandomTestDataGenerator() {
        this.seed = null;
        this.slot = 0;
    }

    private RandomTestDataGenerator(RandomTestDataGenerator source, long seed, int slot) {
        this.seed = seed;
        this.slot = slot;
        this.instantiabilityProbe = source.instantiabilityProbe;
        this.mockitoAvailable = source.mockitoAvailable;
    }

    public RandomTestDataGenerator forParameter(MethodModel method, ParameterModel parameter) {
        return forInput(method, parameter.getName(), parameter.getType());
    }

    /** Use the Java declaration identity only. Source positions, file paths and traversal order are irrelevant. */
    public RandomTestDataGenerator forInput(MethodModel method, String name, String javaType) {
        var parameters = method == null || method.getParameters() == null ? List.<ParameterModel>of() : method.getParameters();
        String identity = method == null ? "" : method.getMethodId();
        if (method != null && (identity == null || identity.isBlank())) {
            identity = method.getPackageName() + "." + method.getClassName() + "#" + method.getMethodName()
                    + parameters.stream().map(ParameterModel::getType).collect(Collectors.joining(",", "(", ")"));
        }
        // A canonical position also distinguishes peers when the configured domain is tiny (e.g. two booleans).
        var peers = parameters.stream().filter(p -> Objects.equals(javaType, p.getType()))
                .map(ParameterModel::getName).filter(Objects::nonNull).sorted().toList();
        int position = peers.indexOf(name);
        String key = identity + "\0" + javaType + "\0" + (position < 0 ? name : String.join("\0", peers));
        long value = Long.parseUnsignedLong(CodeFingerprint.sha256(key), 0, 16, 16);
        return new RandomTestDataGenerator(this, value, Math.max(position, 0));
    }

    private RandomGenerator random(int offset) {
        return seed == null ? ThreadLocalRandom.current() : new SplittableRandom(seed + offset);
    }

    /**
     * 可选的真实 classpath 可实例化探针。存在时优先于名称启发式：
     * 第三方接口（如 Spring 的 Errors）不在启发式后缀表内，new X() 必然编译失败。
     */
    private java.util.function.Predicate<String> instantiabilityProbe;

    /** 项目测试 classpath 是否可用 Mockito：不可用时参数兜底不得退 mock(...)。 */
    private boolean mockitoAvailable = true;

    public void setMockitoAvailable(boolean available) {
        this.mockitoAvailable = available;
    }

    /** 类型能否生成 new X()（探针优先，名称启发式兜底）——供生成器决定被测对象直构。 */
    public boolean canInstantiate(String type) {
        return canUseConstructor(type == null ? "" : simpleType(type));
    }

    /** 数组类型是否有可用的字面量构造。 */
    public boolean arrayLiteralAvailable(String type) {
        return arrayLiteral(simpleType(type)) != null;
    }

    /** 是否注入了真实 classpath 探针——直构被测对象必须有探针背书，名称启发式不足以托底。 */
    public boolean hasInstantiabilityProbe() {
        return instantiabilityProbe != null;
    }

    public void setTypeInstantiabilityProbe(java.util.function.Predicate<String> probe) {
        this.instantiabilityProbe = probe;
    }

    /**
     * 为指定 Java 类型生成普通测试值表达式。
     * 返回值是可直接写入 Java 测试源码的字面量或构造表达式。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 可直接写入 Java 测试源码的普通值表达式
     */
    public String generateValueExpression(String javaType) {
        String type = simpleType(javaType);
        // 泛型方法类型变量（T/V 等）无运行时类型：给字面量并让声明侧退 var，
        // 不得生成 mock(T.class)（编译失败）。
        if (JUnitMockitoTestGenerator.isTypeVariableType(type)) {
            return "\"sample\"";
        }
        switch (type) {
            case "byte":
            case "Byte":
                return String.valueOf(randomLong(type, false));
            case "short":
            case "Short":
                return String.valueOf(randomLong(type, false));
            case "int":
            case "Integer":
                return String.valueOf(randomLong(type, false));
            case "long":
            case "Long":
                return randomLong(type, false) + "L";
            case "float":
            case "Float":
                return randomDecimal(type, false) + "f";
            case "double":
            case "Double":
                return randomDecimal(type, false);
            case "boolean":
            case "Boolean":
                return randomCandidateLiteral(type, "true");
            case "char":
            case "Character":
                return randomCandidateLiteral(type, "'a'");
            case "String":
                return "\"" + randomAsciiString() + "\"";
            default:
                // 数组参数：字面量构造。数组无取值规则时退 null，被测方法首语句解引用
                // 即全场 NPE（commons-codec Hex/jackson NumberInput 实测 0 通过）。
                String arrayLiteral = arrayLiteral(type);
                if (arrayLiteral != null) return arrayLiteral;
                // 嵌套集合泛型（List<List<?>> 等）：单层 List.of(String) 与声明不兼容
                // （junit-pioneer cartesianProduct 实测编译失败），给同构嵌套字面量。
                if (javaType != null && javaType.matches("(?s).*List\\s*<\\s*List\\s*<.*")) {
                    return "List.of(List.of(\"a\"), List.of(\"b\"))";
                }
                if ("List".equals(type) || "Collection".equals(type)) {
                    return "List.of(\"test_" + inclusiveLong(1000, 9998) + "\")";
                }
                // 常见 JDK 接口/抽象类型无法 new，直接给兼容字面量，
                // 避免生成 `new CharSequence()` 这类必然编译失败的代码。
                switch (type) {
                    case "CharSequence":
                    case "Comparable":
                        return "\"" + randomAsciiString() + "\"";
                    case "Number":
                        return "0";
                    case "Appendable":
                        return "new StringBuilder(\"sample\")";
                    case "Readable":
                        return "new java.io.StringReader(\"sample\")";
                    case "Iterable":
                        return "java.util.List.of()";
                    default:
                        break;
                }
                // 常用 JDK 值类型固定构造，不依赖项目 classpath 探针
                // （探针只看项目依赖，Date/Object 这类 JDK 类型会被误判为不可构造而退 null）。
                String jdkLiteral = jdkValueExpression(type);
                if (jdkLiteral != null) return jdkLiteral;
                // 表达式必须用声明处的限定类型文本（如 TypeParser.MyTokenizer），
                // 简单名在同包上下文里解析不到内部类。
                String declared = rawDeclaredType(javaType);
                if (canUseConstructor(type)) return "new " + declared + "()";
                // 不可构造的类类型退 Mockito mock：比 null 更接近真实调用语义
                // （方法体解引用参数时 null 必然 NPE，mock 至少能走到业务分支）。
                return mockableTypeExpression(type) ? "mock(" + declared + ".class)" : "null";
        }
    }

    /**
     * 正常/边界场景的兜底取值：数值钳到非负区间。
     * 默认域（如 int -100..100）抽到负数会让“有效输入”场景随机命中 count<0 类守卫
     * （guava repeat 实测：valid 场景 count=-69 抛 IllegalArgumentException）。
     * 异常场景仍走 {@link #generateValueExpression} 取全域值。
     */
    public String generateValidValueExpression(String javaType) {
        String type = simpleType(javaType);
        if ("int".equals(type) || "Integer".equals(type) || "long".equals(type) || "Long".equals(type)
                || "short".equals(type) || "Short".equals(type) || "byte".equals(type) || "Byte".equals(type)) {
            return randomLong(type, true) + (isLong(type) ? "L" : "");
        }
        if (isFloating(type)) return randomDecimal(type, true) + (isFloat(type) ? "f" : "");
        return generateValueExpression(javaType);
    }

    /** 去掉泛型参数的声明类型文本；空输入退简单名。 */
    private String rawDeclaredType(String javaType) {
        String value = javaType == null || javaType.isBlank() ? simpleType(javaType) : javaType.strip();
        int generic = value.indexOf('<');
        return generic >= 0 ? value.substring(0, generic).strip() : value;
    }

    /**
     * 数组类型的字面量构造；非数组或二维以上返回 null。
     * 元素选解析器最普适的数字/安全字符（char[] 用偶数个 hex 数字，恰好满足
     * decodeHex 的奇偶与 toDigit 守卫）。
     */
    private String arrayLiteral(String type) {
        if (type == null || !type.endsWith("[]") || type.contains("[][]")) return null;
        String element = type.substring(0, type.length() - 2);
        // 类型变量数组（T[] items）：给 Object[] 字面量，raw 传参可编译（var 声明侧配合）。
        if (JUnitMockitoTestGenerator.isTypeVariableType(element)) {
            return "new Object[]{\"sample\", \"data\", \"a\", \"b\"}";
        }
        // 全部 4 元素：与生成器 alignArrayOffsetLength 的 len=4 保持单一来源一致，
        // 否则 off+len > data.length 守卫在 NORMAL 场景必触发越界。
        return switch (element) {
            case "char" -> "new char[]{'1', '2', '3', '4'}";
            case "byte" -> "new byte[]{1, 2, 3, 4}";
            case "short" -> "new short[]{1, 2, 3, 4}";
            case "int" -> "new int[]{1, 2, 3, 4}";
            case "long" -> "new long[]{1L, 2L, 3L, 4L}";
            case "float" -> "new float[]{1.0f, 2.0f, 3.0f, 4.0f}";
            case "double" -> "new double[]{1.0, 2.0, 3.0, 4.0}";
            case "boolean" -> "new boolean[]{true, false, true, false}";
            case "String" -> "new String[]{\"a\", \"b\", \"c\", \"d\"}";
            case "Object" -> "new Object[]{\"a\", \"b\", \"c\", \"d\"}";
            default -> null;
        };
    }

    /**
     * 常用 JDK 值类型的固定构造表达式；不在表内返回 null。
     */
    private String jdkValueExpression(String type) {
        return switch (type) {
            case "Object" -> "new Object()";
            case "Class" -> "java.lang.String.class";
            case "Date" -> "new java.util.Date(0L)";
            case "Locale" -> "java.util.Locale.ROOT";
            case "TimeZone" -> "java.util.TimeZone.getTimeZone(\"UTC\")";
            case "UUID" -> "java.util.UUID.fromString(\"00000000-0000-0000-0000-000000000001\")";
            case "BigInteger" -> "java.math.BigInteger.TEN";
            case "BigDecimal" -> "java.math.BigDecimal.TEN";
            case "Currency" -> "java.util.Currency.getInstance(\"USD\")";
            default -> null;
        };
    }

    /**
     * 是否值得退 mock：大写开头的裸类型名（非数组/泛型/基本类型），
     * 且不是 Mockito 禁止 mock 的值类型（String/包装类型/Class 等在更早分支已处理，
     * 这里再兜一道防止新增路径漏拦）。
     */
    private boolean mockableTypeExpression(String type) {
        return mockitoAvailable
                && type != null && !type.isBlank() && Character.isUpperCase(type.charAt(0))
                && !type.contains("[") && !type.contains("<")
                && !JUnitMockitoTestGenerator.isUnmockableValueType(type)
                && !JUnitMockitoTestGenerator.isTypeVariableType(type);
    }

    /**
     * 生成指定类型的最小边界值表达式。
     * 优先使用用户配置，缺失配置时退回普通值以保证生成流程不中断。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 可直接写入 Java 测试源码的最小边界值表达式
     */
    public String minValueExpression(String javaType) {
        Optional<TestDataRangeConfig> config = TestDataRangeConfigManager.findByType(javaType);
        if (config.isPresent() && config.get().isCandidateType()) {
            return candidateLiteralAt(javaType, 0);
        }
        if (config.isEmpty() || config.get().getMinValue() == null) {
            return generateValueExpression(javaType);
        }
        return literalFor(javaType, config.get().getMinValue());
    }

    /**
     * 生成指定类型的最大边界值表达式。
     * 优先使用用户配置，缺失配置时退回普通值以保证生成流程不中断。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 可直接写入 Java 测试源码的最大边界值表达式
     */
    public String maxValueExpression(String javaType) {
        Optional<TestDataRangeConfig> config = TestDataRangeConfigManager.findByType(javaType);
        if (config.isPresent() && config.get().isCandidateType()) {
            return candidateLiteralAt(javaType, -1);
        }
        if (config.isEmpty() || config.get().getMaxValue() == null) {
            return generateValueExpression(javaType);
        }
        return literalFor(javaType, config.get().getMaxValue());
    }

    /**
     * 生成低于最小边界的非法值表达式。
     * 该值用于非空基本类型的异常输入场景，以覆盖边界保护逻辑。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 可直接写入 Java 测试源码的低于最小值表达式
     */
    public String belowMinValueExpression(String javaType) {
        Optional<TestDataRangeConfig> config = TestDataRangeConfigManager.findByType(javaType);
        if (config.isPresent() && config.get().isCandidateType()) {
            return generateValueExpression(javaType);
        }
        if (config.isEmpty() || config.get().getMinValue() == null) {
            return generateValueExpression(javaType);
        }
        String type = simpleType(javaType);
        String minimum = config.get().getMinValue();
        if (isFloating(type)) {
            BigDecimal min = floatingBound(type, minimum);
            BigDecimal below = min.subtract(BigDecimal.ONE);
            if (isFloat(type) && below.floatValue() == min.floatValue()) {
                float next = Math.nextDown(min.floatValue());
                if (!Float.isFinite(next)) return minValueExpression(javaType);
                below = new BigDecimal(Float.toString(next));
            } else if (!isFloat(type) && below.doubleValue() == min.doubleValue()) {
                double next = Math.nextDown(min.doubleValue());
                if (!Double.isFinite(next)) return minValueExpression(javaType);
                below = BigDecimal.valueOf(next);
            }
            return literalFor(javaType, below.toString());
        }
        long min = Long.parseLong(minimum);
        // At the Java type minimum no lower literal exists. The caller omits this duplicate candidate.
        long floor = switch (type) {
            case "Byte", "byte" -> Byte.MIN_VALUE;
            case "Short", "short" -> Short.MIN_VALUE;
            case "Integer", "int" -> Integer.MIN_VALUE;
            default -> Long.MIN_VALUE;
        };
        return literalFor(javaType, Long.toString(min <= floor ? floor : min - 1));
    }

    /**
     * 生成参数关系比较中的低值。
     * 该方法封装关系用例的低边界选择，便于后续替换更复杂的策略。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 参数关系场景中代表低值一侧的表达式
     */
    public String relationLowValue(String javaType) {
        return minValueExpression(javaType);
    }

    /**
     * 生成参数关系比较中的高值。
     * 该方法封装关系用例的高边界选择，便于后续替换更复杂的策略。
     *
     * 异常情况：无主动抛出的受检异常；非法输入通常会通过空结果、告警或表格校验处理。
     *
     * @param javaType 需要生成测试值的 Java 类型名称
     * @return 参数关系场景中代表高值一侧的表达式
     */
    public String relationHighValue(String javaType) {
        return maxValueExpression(javaType);
    }

    private long randomLong(String javaType, boolean normal) {
        TestDataRangeConfig config = TestDataRangeConfigManager.findByType(javaType)
                .orElse(new TestDataRangeConfig(javaType, "0", "100", null, null));
        long min = Long.parseLong(config.getMinValue());
        long max = Long.parseLong(config.getMaxValue());
        if (normal && max >= 0) min = Math.max(0L, min);
        return inclusiveLong(min, max);
    }

    /** Shift the interval down one when max + 1 would overflow. The full long domain needs no bound. */
    private long inclusiveLong(long min, long max) {
        if (min == max) return min;
        var rng = random(0);
        long value;
        if (max != Long.MAX_VALUE) value = rng.nextLong(min, max + 1);
        else if (min != Long.MIN_VALUE) value = rng.nextLong(min - 1, max) + 1;
        else value = rng.nextLong();
        for (int i = 0; i < slot; i++) value = value == max ? min : value + 1;
        return value;
    }

    /**
     * 在配置范围内生成小数值。
     * 生成后按配置小数位四舍五入，保证写入测试源码的字面量稳定可读。
     */
    private String randomDecimal(String javaType, boolean normal) {
        TestDataRangeConfig config = TestDataRangeConfigManager.findByType(javaType)
                .orElse(new TestDataRangeConfig(javaType, "-100.0", "100.0", 2, null));
        BigDecimal min = floatingBound(javaType, config.getMinValue());
        BigDecimal max = floatingBound(javaType, config.getMaxValue());
        if (normal && max.signum() >= 0) min = min.max(BigDecimal.ZERO);
        int scale = config.getDecimalScale() == null ? 2 : config.getDecimalScale();
        var first = min.setScale(scale, RoundingMode.CEILING);
        var last = max.setScale(scale, RoundingMode.FLOOR);
        // When the interval is narrower than the configured precision, preserve an exact endpoint.
        if (first.compareTo(last) > 0) return formatDecimal(min, scale);
        var fraction = BigDecimal.valueOf(random(slot).nextDouble());
        var value = min.add(max.subtract(min).multiply(fraction)).setScale(scale, RoundingMode.HALF_UP);
        return formatDecimal(value.max(first).min(last), scale);
    }

    /** Plain decimal syntax is locale-independent. The decimal point keeps scale-zero Double assignments legal. */
    private String formatDecimal(BigDecimal value, int scale) {
        return value.setScale(Math.max(1, Math.max(scale, value.stripTrailingZeros().scale()))).toPlainString();
    }

    /** Share Java's suffix and hexadecimal syntax with the settings editor, then bound precision to the target type. */
    public static BigDecimal floatingBound(String type, String raw) {
        if (raw == null) throw new NumberFormatException("Missing floating-point bound");
        if ("float".equals(type) || "Float".equals(type) || "float / Float".equals(type)) {
            float value = Float.parseFloat(raw);
            if (!Float.isFinite(value)) throw new NumberFormatException("Non-finite float");
            return new BigDecimal(Float.toString(value));
        }
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value)) throw new NumberFormatException("Non-finite double");
        return BigDecimal.valueOf(value);
    }

    /**
     * 把原始配置值转换为 Java 字面量。
     * long 和 float 需要追加后缀，double 需要按配置小数位格式化。
     */
    private String literalFor(String javaType, String rawValue) {
        String type = simpleType(javaType);
        if (isFloating(type)) {
            return formatDecimal(floatingBound(type, rawValue), decimalScale(javaType)) + (isFloat(type) ? "f" : "");
        }
        return Long.parseLong(rawValue) + (isLong(type) ? "L" : "");
    }

    /**
     * 从候选值中随机选一个并转换为 Java 字面量。
     */
    private String randomCandidateLiteral(String javaType, String fallbackLiteral) {
        List<String> candidates = candidateValues(javaType);
        if (candidates.isEmpty()) {
            return fallbackLiteral;
        }
        return candidateLiteral(javaType, candidates.get((int) inclusiveLong(0, candidates.size() - 1)));
    }

    /**
     * 从候选值中读取指定位置的值。
     * index 为 -1 时返回最后一个候选值，便于边界值展示覆盖候选集合两端。
     */
    private String candidateLiteralAt(String javaType, int index) {
        List<String> candidates = candidateValues(javaType);
        if (candidates.isEmpty()) {
            return generateValueExpression(javaType);
        }
        int resolvedIndex = index < 0 ? candidates.size() - 1 : Math.min(index, candidates.size() - 1);
        return candidateLiteral(javaType, candidates.get(resolvedIndex));
    }

    /**
     * 读取并清理候选值配置。
     */
    private List<String> candidateValues(String javaType) {
        Optional<TestDataRangeConfig> config = TestDataRangeConfigManager.findByType(javaType);
        List<String> values = new ArrayList<>();
        if (config.isEmpty() || config.get().getCandidateValues() == null) {
            return values;
        }
        for (String rawValue : config.get().getCandidateValues().split(",")) {
            String value = rawValue.trim();
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        return values;
    }

    /**
     * 把候选值转换为 Java 字面量。
     */
    private String candidateLiteral(String javaType, String rawValue) {
        String type = simpleType(javaType);
        if ("boolean".equals(type) || "Boolean".equals(type)) {
            return String.valueOf(Boolean.parseBoolean(rawValue));
        }
        if ("char".equals(type) || "Character".equals(type)) {
            String value = normalizeCharCandidate(rawValue);
            if (value.isEmpty()) {
                return "'a'";
            }
            return "'" + escapeJavaChar(value.charAt(0)) + "'";
        }
        return rawValue;
    }

    /**
     * 去除 char 候选值外层单引号。
     */
    private String normalizeCharCandidate(String rawValue) {
        String value = rawValue == null ? "" : rawValue.trim();
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * 转义 char 字面量中必须转义的字符。
     */
    private String escapeJavaChar(char value) {
        if (value == '\\') {
            return "\\\\";
        }
        if (value == '\'') {
            return "\\'";
        }
        if (value == '\n') {
            return "\\n";
        }
        if (value == '\r') {
            return "\\r";
        }
        if (value == '\t') {
            return "\\t";
        }
        return String.valueOf(value);
    }

    /**
     * 读取浮点类型的小数位配置。
     * 缺失配置时使用 2 位小数，保证默认生成值不会过长。
     */
    private int decimalScale(String javaType) {
        return TestDataRangeConfigManager.findByType(javaType)
                .map(TestDataRangeConfig::getDecimalScale)
                .orElse(2);
    }

    /**
     * 生成简单 ASCII 字符串。
     * 限制字符集可以避免生成测试源码时出现额外转义问题。
     */
    private String randomAsciiString() {
        var rng = random(slot);
        int length = rng.nextInt(6, 13);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < length; i++) {
            builder.append(ASCII.charAt(rng.nextInt(ASCII.length())));
        }
        return builder.toString();
    }

    /**
     * 提取 Java 类型的简单名称。
     * 去除包名和泛型后再判断类型，提升配置匹配和生成规则复用率。
     */
    private String simpleType(String javaType) {
        if (javaType == null || javaType.isBlank()) {
            return "Object";
        }
        String type = javaType.trim();
        int genericStart = type.indexOf('<');
        if (genericStart >= 0) {
            type = type.substring(0, genericStart);
        }
        int dot = type.lastIndexOf('.');
        return dot >= 0 ? type.substring(dot + 1) : type;
    }

    private boolean isFloat(String type) {
        return "float".equals(type) || "Float".equals(type);
    }

    private boolean isLong(String type) {
        return "long".equals(type) || "Long".equals(type);
    }

    /**
     * 判断类型是否为浮点类型。
     * 浮点类型需要独立处理小数位和字面量后缀。
     */
    private boolean isFloating(String type) {
        return "float".equals(type) || "Float".equals(type) || "double".equals(type) || "Double".equals(type);
    }

    /**
     * 判断未知类型是否可以尝试无参构造。
     * 以大写开头的类型更可能是类名，生成 new 表达式比直接 null 更利于普通路径测试。
     * 提供 classpath 探针时以真实反射结果为准（接口/抽象/无公共无参构造都不可 new），
     * 名称启发式只作为无探针时的兜底。
     */
    private boolean canUseConstructor(String type) {
        if (type == null || type.isBlank() || !Character.isUpperCase(type.charAt(0))) {
            return false;
        }
        if (instantiabilityProbe != null) {
            return instantiabilityProbe.test(type);
        }
        return !looksLikeExternalInterface(type);
    }

    /**
     * 判断类型是否像外部接口或框架协作对象。
     * 这类类型通常应由 Mockito 提供 Mock，不能假设存在可调用的无参构造方法。
     */
    private boolean looksLikeExternalInterface(String type) {
        return "HttpServletRequest".equals(type)
                || "HttpServletResponse".equals(type)
                || type.endsWith("FilterChain")
                || type.endsWith("RestTemplate")
                || type.endsWith("WebClient")
                || type.endsWith("RedisTemplate")
                || type.endsWith("JdbcTemplate")
                || "ObjectMapper".equals(type)
                || "RuntimeDataSourceRegistry".equals(type)
                || type.endsWith("Mapper")
                || type.endsWith("Repository")
                || type.endsWith("Dao")
                || type.endsWith("Client")
                || type.endsWith("Service");
    }
}
