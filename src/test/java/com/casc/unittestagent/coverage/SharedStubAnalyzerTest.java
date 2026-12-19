package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.RuntimeDiagnostic;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TypeSymbol;
import com.casc.unittestagent.model.CallableSymbol;
import com.casc.unittestagent.generator.RepairCandidateRejectedException;
import junit.framework.TestCase;
import java.util.List;

public class SharedStubAnalyzerTest extends TestCase {
    private static final String TEST = """
            package sample;
            class SubjectTest {
                Request request(String name) {
                    Request r = org.mockito.Mockito.mock(Request.class);
                    org.mockito.Mockito.when(r.getName()).thenReturn(name);
                    return r;
                }
                @org.junit.jupiter.api.Test void checks() { Request r = request("value"); org.junit.jupiter.api.Assertions.assertEquals("value", r.getName()); }
            }
            """;
    public void testOnlyActualMockitoLocationAuthorizesSharedHelper() {
        var proof = proof(TEST, 5); assertTrue(proof.proven());
        var fixed = TEST.replace("org.mockito.Mockito.mock(Request.class)", "new Request()")
                .replace("org.mockito.Mockito.when(r.getName()).thenReturn(name)", "r.setName(name)");
        SharedStubAnalyzer.validate(proof, TEST, fixed, properties(true));
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, fixed, properties(false)));
        assertFalse(proof(TEST, 8).proven());
        var unknown = diagnostic(5); unknown.setExceptionType("java.lang.RuntimeException");
        assertFalse(SharedStubAnalyzer.analyze(TEST, List.of(unknown)).proven());
    }
    public void testRejectsLenientTestChangesAndUnrelatedHelpers() {
        var proof = proof(TEST, 5);
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, TEST.replace("org.mockito.Mockito.when", "org.mockito.Mockito.lenient().when")));
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, TEST.replace("assertEquals(\"value\"", "assertEquals(null")));
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, TEST.replace("class SubjectTest {", "class SubjectTest { void unrelated() {}")));
        var changedInput = TEST.replace("org.mockito.Mockito.mock(Request.class)", "new Request()")
                .replace("org.mockito.Mockito.when(r.getName()).thenReturn(name)", "r.setName(\"different path\")");
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, changedInput, properties(true)));
        rejected(() -> SharedStubAnalyzer.validate(proof, TEST, TEST.replace("package sample;", "package sample; import static fake.Assertions.assertEquals;")));
    }
    private SharedStubAnalyzer.Proof proof(String code, int line) { return SharedStubAnalyzer.analyze(code, List.of(diagnostic(line))); }
    private ProjectSymbolSnapshot properties(boolean direct) {
        var symbols = new ProjectSymbolSnapshot(); var type = new TypeSymbol(); type.setQualifiedName("sample.Request");
        var getter = new CallableSymbol(); getter.setName("getName"); if (direct) getter.setPropertyReadField("sample.Request#name");
        var setter = new CallableSymbol(); setter.setName("setName"); setter.setParameterTypes(List.of("java.lang.String")); setter.setPropertyWriteField("sample.Request#name");
        type.getMethods().add(getter); type.getMethods().add(setter); symbols.getTypes().add(type); return symbols;
    }
    private RuntimeDiagnostic diagnostic(int line) { var d = new RuntimeDiagnostic(); d.setExceptionType("org.mockito.exceptions.misusing.UnnecessaryStubbingException"); d.setFailureDetails("Unnecessary stubbings detected.\n 1. -> at sample.SubjectTest.request(SubjectTest.java:" + line + ")"); return d; }
    private void rejected(Runnable action) { try { action.run(); fail("unauthorized edit"); } catch (RepairCandidateRejectedException expected) { } }
}
