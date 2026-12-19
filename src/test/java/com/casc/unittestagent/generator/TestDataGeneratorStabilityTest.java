package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ParameterModel;
import com.casc.unittestagent.model.TestDataRangeConfig;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.ui.TestDataRangeTableModel;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class TestDataGeneratorStabilityTest extends TestCase {
    private static final String SOURCE = """
            package sample;
            class Service {
                void apply(String Aa, String BB, int first, int second, boolean one, boolean two,
                           char left, char right, java.util.List<String> names, double ratio, long count) {}
            }
            """;

    public void testStableBySignatureAndNameAcrossLineChangesAndTraversalOrders() {
        var original = analyze(SOURCE);
        var shifted = analyze("\n\n// moved\n" + SOURCE);
        Collections.reverse(shifted.getParameters());
        var generator = new TestDataGenerator();
        var baseline = enrich(generator, original);
        assertEquals(baseline, enrich(generator, shifted));
        assertEquals(baseline, enrich(generator, original));
        for (var pair : List.of(List.of("Aa", "BB"), List.of("first", "second"),
                List.of("one", "two"), List.of("left", "right"))) {
            assertFalse(pair.toString(), baseline.get(pair.get(0)).get(0).equals(baseline.get(pair.get(1)).get(0)));
        }
        var other = enrich(generator, analyze(SOURCE.replace("class Service", "class Other")));
        assertFalse(baseline.get("Aa").equals(other.get("Aa")));
        var overload = enrich(generator, analyze(SOURCE.replace("long count", "int count")));
        assertFalse(baseline.get("BB").equals(overload.get("BB")));
        for (var p : original.getParameters()) {
            var sample = new RandomTestDataGenerator().forParameter(original, p);
            assertEquals(p.getNormalValues().get(0), sample.generateValidValueExpression(p.getType()));
        }
    }

    public void testConcurrentEnrichmentAndInterleavedFallbackSamplingDoNotAdvanceSharedState() throws Exception {
        var method = analyze(SOURCE);
        var shared = new TestDataGenerator();
        var expected = enrich(shared, method);
        var root = new RandomTestDataGenerator();
        var fallback = root.forInput(method, "field", "String");
        String fixed = fallback.generateValueExpression("String");
        var executor = Executors.newFixedThreadPool(6);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 36; i++) futures.add(executor.submit(() -> {
                var fresh = analyze(SOURCE);
                root.generateValueExpression("String");
                fallback.generateValidValueExpression("double");
                assertEquals(fixed, fallback.generateValueExpression("String"));
                assertEquals(fixed, root.forInput(fresh, "field", "String").generateValueExpression("String"));
                assertEquals(expected, enrich(shared, fresh));
            }));
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    public void testScopedGeneratorRetainsMockitoAndClasspathSettings() {
        var root = new RandomTestDataGenerator();
        root.setTypeInstantiabilityProbe(type -> false);
        var method = analyze(SOURCE);
        var withMockito = root.forInput(method, "client", "Client");
        root.setMockitoAvailable(false);
        assertEquals("mock(Client.class)", withMockito.generateValidValueExpression("Client"));
        assertEquals("null", root.forInput(method, "client", "Client").generateValidValueExpression("Client"));
        assertTrue(withMockito.hasInstantiabilityProbe());
        assertFalse(withMockito.canInstantiate("Widget"));
    }

    public void testFullIntegerRangeAndSingletonMaximumNeverWrapOrEmitImpossibleLowerValues() {
        var saved = TestDataRangeConfigManager.getConfigs();
        try {
            var method = analyze("class Service { void apply(long a, Long b, byte c, Short d, int e) {} }");
            var generator = new TestDataGenerator();
            var longRange = range("long / Long", Long.MIN_VALUE, Long.MAX_VALUE);
            TestDataRangeConfigManager.updateConfigs(List.of(longRange,
                    range("byte", Byte.MIN_VALUE, Byte.MAX_VALUE), range("short / Short", Short.MIN_VALUE, Short.MAX_VALUE),
                    range("int", Integer.MIN_VALUE, Integer.MAX_VALUE)));
            generator.enrich(method);
            for (var p : method.getParameters()) {
                assertTrue(p.getType(), p.getInvalidValues().isEmpty());
                assertTrue(Long.parseLong(p.getNormalValues().get(0).replace("L", "")) >= 0);
            }
            assertEquals(List.of(Long.MIN_VALUE + "L", Long.MAX_VALUE + "L"), method.getParameters().get(0).getBoundaryValues());
            TestDataRangeConfigManager.updateConfigs(List.of(range("long / Long", Long.MAX_VALUE, Long.MAX_VALUE)));
            var data = new RandomTestDataGenerator();
            assertEquals(Long.MAX_VALUE + "L", data.generateValueExpression("long"));
            assertEquals(Long.MAX_VALUE + "L", data.generateValidValueExpression("java.lang.Long"));
            assertEquals((Long.MAX_VALUE - 1) + "L", data.belowMinValueExpression("Long"));
            TestDataRangeConfigManager.updateConfigs(List.of(range("long", -12, -1)));
            long negative = Long.parseLong(data.generateValidValueExpression("long").replace("L", ""));
            assertTrue(negative >= -12 && negative <= -1);
        } finally {
            TestDataRangeConfigManager.updateConfigs(saved);
        }
    }

    public void testNarrowDecimalsScaleZeroAndUserCandidatesCompileAsJavaLiterals() throws Exception {
        var saved = TestDataRangeConfigManager.getConfigs();
        var directory = Files.createTempDirectory("unitmind-inputs-");
        try {
            TestDataRangeConfigManager.updateConfigs(List.of(
                    new TestDataRangeConfig("Double", "0.001", "0.004", 2, null),
                    new TestDataRangeConfig("Float", "-0.5", "-0.5", 0, null),
                    new TestDataRangeConfig("char", null, null, null, null, "'x'"),
                    new TestDataRangeConfig("boolean", null, null, null, null, "false")));
            var method = analyze("class Service { void apply(Double a, Float b, char c, boolean d) {} }");
            new TestDataGenerator().enrich(method);
            var values = method.getParameters();
            double sample = Double.parseDouble(values.get(0).getNormalValues().get(0));
            assertTrue(sample >= 0.001 && sample <= 0.004);
            assertEquals(List.of("0.001", "0.004"), values.get(0).getBoundaryValues());
            assertEquals(List.of("-0.5f"), values.get(1).getNormalValues());
            assertEquals(List.of("'x'"), values.get(2).getNormalValues());
            assertEquals(List.of("false"), values.get(3).getNormalValues());
            var code = new StringBuilder("class FixtureTest { @org.junit.jupiter.api.Test void literals() {\n");
            int n = 0;
            for (var p : values) for (var group : List.of(p.getNormalValues(), p.getBoundaryValues(), p.getInvalidValues()))
                for (var value : group) code.append(p.getType()).append(" sample").append(n++).append(" = ").append(value).append(";\n");
            TestDataRangeConfigManager.updateConfigs(List.of(new TestDataRangeConfig("Double", "42", "42", 0, null)));
            code.append("Double zeroScale = ").append(new RandomTestDataGenerator().generateValueExpression("Double")).append("; }}");
            var execution = FixtureExecutor.run(code.toString(), directory);
            assertTrue(code + execution.evidence(), execution.green());
        } finally {
            TestDataRangeConfigManager.updateConfigs(saved);
            FileUtil.delete(directory.toFile());
        }
    }

    public void testRangeEditorValidatesExactPrimitiveLimitsIncludingAdjacentLongs() {
        var editor = new TestDataRangeTableModel(TestDataRangeConfigManager.getConfigs());
        assertTrue(editor.validateRows().toString(), editor.validateRows().isEmpty());
        for (var type : List.of("byte / Byte", "short / Short", "int / Integer", "long / Long")) {
            int bits = switch (type) {
                case "byte / Byte" -> 8;
                case "short / Short" -> 16;
                case "int / Integer" -> 32;
                default -> 64;
            };
            var limit = java.math.BigInteger.ONE.shiftLeft(bits - 1);
            var max = limit.subtract(java.math.BigInteger.ONE);
            editor.setConfigs(List.of(new TestDataRangeConfig(type, limit.negate().toString(), max.toString(), null, null)));
            assertTrue(type, editor.validateRows().isEmpty());
            editor.setValueAt(limit.toString(), 0, 2);
            assertFalse(type, editor.validateRows().isEmpty());
            editor.setValueAt(max.toString(), 0, 2);
            editor.setValueAt(limit.negate().subtract(java.math.BigInteger.ONE).toString(), 0, 1);
            assertFalse(type, editor.validateRows().isEmpty());
            editor.setValueAt("1.5", 0, 1);
            assertFalse(type, editor.validateRows().isEmpty());
            editor.setValueAt(max.toString(), 0, 1);
            editor.setValueAt(max.subtract(java.math.BigInteger.ONE).toString(), 0, 2);
            assertFalse(type, editor.validateRows().isEmpty());
        }
    }

    public void testEditorAndSamplerAgreeOnFloatingSyntaxAndRejectOverflow() {
        var saved = TestDataRangeConfigManager.getConfigs();
        try {
            for (String type : List.of("float / Float", "double / Double")) {
                boolean single = type.startsWith("float");
                var editor = new TestDataRangeTableModel(List.of(new TestDataRangeConfig(type, "0x1.0p-1", "1.5f", 2, null)));
                assertTrue(editor.validateRows().isEmpty());
                TestDataRangeConfigManager.updateConfigs(editor.getConfigs());
                var data = new RandomTestDataGenerator();
                String declared = single ? "Float" : "Double";
                assertEquals(single ? "0.50f" : "0.50", data.minValueExpression(declared));
                assertEquals(single ? "1.50f" : "1.50", data.maxValueExpression(declared));
                assertEquals(single ? "-0.50f" : "-0.50", data.belowMinValueExpression(declared));
                double sample = Double.parseDouble(data.generateValidValueExpression(declared));
                assertTrue(sample >= 0.5 && sample <= 1.5);
                for (String invalid : List.of("NaN", "Infinity", "-Infinity", single ? "1e39" : "1e309")) {
                    editor.setValueAt(invalid, 0, 2);
                    assertFalse(invalid, editor.validateRows().isEmpty());
                }
                editor.setValueAt(single ? Float.toString(Float.MAX_VALUE) : Double.toString(Double.MAX_VALUE), 0, 2);
                assertTrue(editor.validateRows().isEmpty());
            }
        } finally {
            TestDataRangeConfigManager.updateConfigs(saved);
        }
    }

    private static MethodModel analyze(String source) {
        return new JavaSourceAnalyzer().analyze(source, "apply");
    }

    private static TestDataRangeConfig range(String type, long min, long max) {
        return new TestDataRangeConfig(type, Long.toString(min), Long.toString(max), null, null);
    }

    private static Map<String, List<List<String>>> enrich(TestDataGenerator generator, MethodModel method) {
        generator.enrich(method);
        var result = new HashMap<String, List<List<String>>>();
        for (ParameterModel p : method.getParameters())
            result.put(p.getName(), List.of(p.getNormalValues(), p.getBoundaryValues(), p.getInvalidValues()));
        return result;
    }
}
