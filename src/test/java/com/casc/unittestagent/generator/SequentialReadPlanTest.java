package com.casc.unittestagent.generator;

import com.casc.unittestagent.evaluation.FixtureExecutor;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.intellij.openapi.util.io.FileUtil;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class SequentialReadPlanTest extends TestCase {
    private static final String SOURCE = """
            import java.io.*;
            class Fixture {
                static int decode(DataInput stream) throws IOException {
                    int token = stream.readUnsignedByte();
                    if (token != 0x41) return token;
                    token = stream.readUnsignedByte();
                    if (token != 42) throw new IOException("bad header " + Integer.toHexString(token));
                    return stream.readUnsignedByte();
                }
            }
            """;
    private static final String CLIENT = """
            class Fixture {
                static int decode(TokenClient client) {
                    int code = client.next();
                    if (code == -1) return code;
                    code = client.next();
                    if (23 != code) throw new IllegalStateException("unexpected token");
                    return client.next();
                }
            }
            interface TokenClient { int next(); }
            """;

    public void testReadPrefixesAndExceptionAtTheSecondRead() {
        var method = analyze(SOURCE);
        var plan = SequentialReadPlan.find(method, null).orElseThrow();
        var cases = plan.scenarios(method, TestStrategySelection.defaults());
        assertEquals(4, cases.size());
        var stubs = List.of("thenReturn(66)", "thenReturn(65, 67)", "thenReturn(65, 42, 68)",
                "thenReturn(65).thenThrow(new java.io.EOFException())");
        for (int i = 0; i < cases.size(); i++) {
            var scenario = cases.get(i);
            var example = plan.match(scenario, DependencyModel::isMethodParameter).orElseThrow();
            assertEquals(List.of("when(stream.readUnsignedByte())." + stubs.get(i) + ";"), example.stubs());
            int count = List.of(1, 2, 3, 2).get(i);
            assertEquals(List.of("verify(stream, times(" + count + ")).readUnsignedByte();"), example.checks());
            assertEquals(List.of("66", "", "68", "").get(i), example.expectedValue());
            assertEquals(List.of("", "IOException", "", "java.io.EOFException").get(i), example.exceptionType());
            assertFalse(example.identity());
            assertTrue(plan.match(scenario, d -> false).isEmpty());
            scenario.setEnabled(false);
            assertTrue(plan.match(scenario, d -> true).isEmpty());
            scenario.setEnabled(true);
            scenario.setInputValues(Map.of("stream", "null"));
            assertTrue(plan.match(scenario, d -> true).isEmpty());
            scenario.setInputValues(Map.of("stream", "other"));
            assertTrue(plan.match(scenario, d -> true).isEmpty());
            scenario.setInputValues(Map.of());
            scenario.setCoveredBranches(List.of());
            assertTrue(plan.match(scenario, d -> true).isEmpty());
        }
        assertEquals(3, plan.scenarios(method, only(TestStrategy.BRANCH_COVERAGE)).size());
        var exceptions = plan.scenarios(method, only(TestStrategy.EXCEPTION_PATHS));
        assertEquals(2, exceptions.size());
        assertTrue(exceptions.stream().allMatch(s -> s.getStrategies().equals(Set.of(TestStrategy.EXCEPTION_PATHS))));
        assertTrue(plan.scenarios(method, only(TestStrategy.BOUNDARY_VALUE)).isEmpty());
    }

    public void testPrimitiveClientUsesItsOwnSignatureAndNoJdkAssumptions() {
        var method = analyze(CLIENT);
        var plan = SequentialReadPlan.find(method, null).orElseThrow();
        var cases = plan.scenarios(method, TestStrategySelection.defaults());
        assertEquals(3, cases.size());
        assertEquals("-1", plan.match(cases.get(0), d -> true).orElseThrow().expectedValue());
        var complete = plan.match(cases.get(2), d -> true).orElseThrow();
        assertEquals(List.of("when(client.next()).thenReturn(65, 23, 67);"), complete.stubs());
        assertEquals("67", complete.expectedValue());
        assertEquals(List.of("verify(client, times(3)).next();"), complete.checks());
        assertEquals(1, plan.scenarios(method, only(TestStrategy.EXCEPTION_PATHS)).size());
    }

    public void testReplanningRejectsStaleOrEditedEvidence() {
        var method = analyze(SOURCE);
        var plan = SequentialReadPlan.find(method, null).orElseThrow();
        var scenario = plan.scenarios(method, TestStrategySelection.defaults()).get(1);
        var changed = analyze(SOURCE.replace("IOException(\"bad header", "EOFException(\"bad header"));
        assertTrue(SequentialReadPlan.find(changed, null).orElseThrow().match(scenario, d -> true).isEmpty());
        scenario.setTargetConditions(List.of("token == 42"));
        assertTrue(plan.match(scenario, d -> true).isEmpty());
        scenario.setTargetConditions(List.of());
        scenario.setRequiresModelPlanning(true);
        assertTrue(plan.match(scenario, d -> true).isEmpty());
    }

    public void testAbsentOrContradictoryEvidencePreventsSpeculativeStubs() {
        for (String source : List.of(
                CLIENT.replace("interface TokenClient { int next(); }", ""),
                CLIENT.replace("int next();", "Integer next();"),
                CLIENT.replace("interface TokenClient { int next(); }", "class TokenClient { final int next() { return 2; } }"),
                CLIENT.replace("code = client.next();\n        if (23", "code = client.peek();\n        if (23"),
                CLIENT.replace("return client.next();", "return code;"),
                CLIENT.replace("return code;", "return code + 1;"),
                CLIENT.replace("23 != code", "code >= 23"),
                SOURCE.replace("token = stream.readUnsignedByte();", "token = stream.readUnsignedByte() + 1;"),
                SOURCE.replace("42", "256"),
                SOURCE.replace("Integer.toHexString(token)", "stream.readUnsignedByte()"),
                SOURCE.replace("import java.io.*;", "import other.DataInput; import java.io.IOException;"),
                SOURCE.replace("class Fixture", "interface DataInput { int readUnsignedByte(); } class Fixture"),
                SOURCE.replace("class Fixture {", "class Fixture { private static class IOException extends RuntimeException {}"))) {
            assertTrue(source, SequentialReadPlan.find(analyze(source), null).isEmpty());
        }
        var method = analyze(SOURCE);
        var symbols = new ProjectSymbolSnapshot();
        var type = new TypeSymbol();
        type.setQualifiedName("java.io.DataInput");
        var read = new CallableSymbol();
        read.setName("readUnsignedByte");
        read.setReturnType("int");
        type.setMethods(List.of(read));
        symbols.setTypes(List.of(type));
        assertTrue(SequentialReadPlan.find(method, symbols).isPresent());
        read.setFinalMethod(true);
        assertTrue(SequentialReadPlan.find(method, symbols).isEmpty());
        read.setFinalMethod(false);
        read.setReturnType("long");
        assertTrue(SequentialReadPlan.find(method, symbols).isEmpty());
        assertTrue(SequentialReadPlan.find(analyze(SOURCE.replace("DataInput stream", "java.io.DataInput stream")), null).isPresent());
    }

    public void testGeneratedChecksDetectExtraReadAndWrongReturnValue() throws Exception {
        var method = analyze(SOURCE);
        var cases = new TestScenarioPlanner().plan(method, TestStrategySelection.defaults());
        var mocks = new MockStrategyPlanner().plan(method, cases);
        var generator = new JUnitMockitoTestGenerator();
        String code = generator.generate(method, cases, mocks).getContent();
        assertTrue(code, code.contains("when(stream.readUnsignedByte()).thenReturn(65, 42, 68);"));
        var original = execute(code, SOURCE);
        assertTrue(code + original.evidence(), original.green());
        assertEquals(4, original.passed());
        // Mockito repeats the last answer. An extra read can only be detected by checking the count.
        var changed = execute(code, SOURCE.replace("return token;", "return token + 1;")
                .replace("return stream.readUnsignedByte();", "stream.readUnsignedByte(); return stream.readUnsignedByte();"));
        assertEquals(changed.evidence(), 2, changed.failed());
        assertEquals(changed.evidence(), 2, changed.passed());
        mocks.getStrategyItems().stream().filter(i -> "stream".equals(i.getSource())).findFirst().orElseThrow().setGenerate(false);
        String disabled = generator.generate(method, cases, mocks).getContent();
        assertFalse(disabled, disabled.contains("@Test") || disabled.contains("when(") || disabled.contains("verify("));
    }

    private static MethodModel analyze(String source) {
        var method = new JavaSourceAnalyzer().analyze(source, "decode");
        new TestDataGenerator().enrich(method);
        return method;
    }

    private static TestStrategySelection only(TestStrategy strategy) {
        return new TestStrategySelection(Set.of(strategy));
    }

    private static FixtureExecutor.Execution execute(String code, String source) throws Exception {
        var dir = Files.createTempDirectory("unitmind-sequential-");
        try {
            return FixtureExecutor.run(code + "\n" + source.substring(source.indexOf("class Fixture")), dir);
        } finally {
            FileUtil.delete(dir.toFile());
        }
    }
}
