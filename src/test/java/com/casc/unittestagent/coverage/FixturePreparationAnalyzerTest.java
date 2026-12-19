package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import junit.framework.TestCase;
import java.util.List;

public class FixturePreparationAnalyzerTest extends TestCase {
    private static final String SUBJECT = """
            package sample; import infra.Json;
            public class Subject { public String run(String text) { return parse(text); }
                private String parse(String text) { try { return Json.parse(text); } catch (Exception ignored) { return null; } }
            }
            """;
    private static final String JSON = """
            package infra;
            public class Json {
                private static Json INSTANCE;
                public Json(Object mapper) {}
                public void afterPropertiesSet() { INSTANCE = this; }
                public static String parse(String text) { return INSTANCE.read(text); }
                public String read(String text) { return text; }
            }
            """;
    private static final String TEST = """
            package sample;
            class SubjectTest {
                @org.junit.jupiter.api.Test void run() { org.junit.jupiter.api.Assertions.assertEquals("ok", new Subject().run("ok")); }
            }
            """;
    public void testFindsSuppressedNullInitializationThroughPrivateHelperAndCrossPackageCall() {
        var proof = proof(TEST);
        assertTrue(proof.proven()); assertEquals("infra.Json", proof.requirements().get(0).owner());
        String fixed = TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeEach void initialize() { new infra.Json(new Object()).afterPropertiesSet(); }");
        FixturePreparationAnalyzer.validate(proof, TEST, fixed);
        assertFalse(proof(fixed).proven());
    }
    public void testMissingSourceOrNonNullMismatchDoesNotAuthorizeInitializationRepair() {
        var method = new JavaSourceAnalyzer().analyze(SUBJECT, "run");
        assertFalse(FixturePreparationAnalyzer.analyze(method, List.of(SUBJECT), TEST, List.of(diagnostic())).proven());
        var nonNull = diagnostic(); nonNull.setActualValue("other");
        assertFalse(FixturePreparationAnalyzer.analyze(method, List.of(SUBJECT, JSON), TEST, List.of(nonNull)).proven());
        assertFalse(FixturePreparationAnalyzer.analyze(method, List.of(SUBJECT, JSON.replace("INSTANCE = this;", "INSTANCE = this; throw new IllegalStateException();")), TEST, List.of(diagnostic())).proven());
        assertFalse(FixturePreparationAnalyzer.analyze(method, List.of(SUBJECT, JSON.replace("public Json(Object mapper) {}", "public Json(Object mapper) { INSTANCE = this; }")), TEST, List.of(diagnostic())).proven());
        assertFalse(proof(TEST.replace("class SubjectTest", "@org.springframework.boot.test.context.SpringBootTest class SubjectTest")).proven());
    }
    public void testRejectsAssertionChangeOrHelperChangeEvenWithValidInitialization() {
        var proof = proof(TEST);
        String fixed = TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeEach void initialize() { new infra.Json(new Object()).afterPropertiesSet(); }");
        rejected(() -> FixturePreparationAnalyzer.validate(proof, TEST, fixed.replace("assertEquals(\"ok\"", "assertEquals(null")));
        rejected(() -> FixturePreparationAnalyzer.validate(proof, TEST, fixed.replace("class SubjectTest {", "class SubjectTest { String helper() { return null; }")));
    }
    public void testUncalledOrWrongReceiverInitializationDoesNotHideMissingSetup() {
        assertTrue(proof(TEST.replace("class SubjectTest {", "class SubjectTest { void unused() { new infra.Json(new Object()).afterPropertiesSet(); }")).proven());
        assertTrue(proof(TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeEach void prepare() { unrelated.afterPropertiesSet(); }")).proven());
        assertFalse(proof(TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.BeforeEach void prepare() { initialize(); } void initialize() { new infra.Json(new Object()).afterPropertiesSet(); }")).proven());
    }
    public void testSetupMustPrecedeActAndUnrelatedClosedStaticMocksDoNotSuppressProof() {
        assertTrue(proof(TEST.replace("new Subject().run(\"ok\"));", "new Subject().run(\"ok\")); new infra.Json(new Object()).afterPropertiesSet();")).proven());
        assertFalse(proof(TEST.replace("void run() {", "void run() { new infra.Json(new Object()).afterPropertiesSet();")).proven());
        assertTrue(proof(TEST.replace("class SubjectTest {", "class SubjectTest { @org.junit.jupiter.api.Test void unrelated() { org.mockito.Mockito.mockStatic(infra.Json.class); }")).proven());
        assertTrue(proof(TEST.replace("void run() {", "void run() { try (var mock = org.mockito.Mockito.mockStatic(infra.Json.class)) {} ")).proven());
        assertTrue(proof(TEST.replace("void run() {", "void run() { try {").replace("new Subject().run(\"ok\")); }",
                "new Subject().run(\"ok\")); org.mockito.Mockito.mockStatic(infra.Json.class); } catch (Exception ignored) {} }")).proven());
        assertFalse(proof(TEST.replace("void run() {", "void run() { try (var mock = org.mockito.Mockito.mockStatic(infra.Json.class)) {")
                .replace("new Subject().run(\"ok\")); }", "new Subject().run(\"ok\")); } }")).proven());
    }
    public void testJava17PatternInReachableHelperStillProducesInitializationEvidence() {
        String pattern = SUBJECT.replace("private String parse(String text) { try { return Json.parse(text); } catch (Exception ignored) { return null; } }",
                "private String parse(String text) { Object input = text; if (input instanceof String value) return Json.parse(value); return null; }");
        var method = new JavaSourceAnalyzer().analyze(pattern, "run");
        assertTrue(FixturePreparationAnalyzer.analyze(method, List.of(pattern, JSON), TEST, List.of(diagnostic())).proven());
    }
    private FixturePreparationAnalyzer.Proof proof(String test) { return FixturePreparationAnalyzer.analyze(new JavaSourceAnalyzer().analyze(SUBJECT, "run"), List.of(SUBJECT, JSON), test, List.of(diagnostic())); }
    private RuntimeDiagnostic diagnostic() { var d = new RuntimeDiagnostic(); d.setTestId("sample.SubjectTest#run()"); d.setCategory("ASSERTION_VALUE_MISMATCH"); d.setActualValue("null"); return d; }
    private void rejected(Runnable action) { try { action.run(); fail("unauthorized edit"); } catch (RepairCandidateRejectedException expected) { } }
}
