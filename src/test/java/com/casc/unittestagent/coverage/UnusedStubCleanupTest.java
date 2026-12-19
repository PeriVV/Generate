package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.RuntimeDiagnostic;
import junit.framework.TestCase;
import java.util.*;

public class UnusedStubCleanupTest extends TestCase {
    private static final String CODE = """
            package sample;
            import static org.mockito.Mockito.*;
            class SubjectTest {
                @org.mockito.Mock Repo repo;
                @org.junit.jupiter.api.Test void first() {
                    when(repo.name()).thenReturn("one");
                    subject.act();
                    org.junit.jupiter.api.Assertions.assertEquals(1, subject.value());
                }
                @org.junit.jupiter.api.Test void second() {
                    when(repo.name()).thenReturn("two");
                    org.junit.jupiter.api.Assertions.assertEquals(2, subject.other());
                }
            }
            """;
    private RuntimeDiagnostic diagnostic(String owner,String method,int line) {
        var d=new RuntimeDiagnostic(); d.setExceptionType("org.mockito.exceptions.misusing.UnnecessaryStubbingException");
        d.setMessage("Unnecessary stubbings detected.\n 1. -> at "+owner+"."+method+"(SubjectTest.java:"+line+")"); return d;
    }
    public void testAllReportedLocalStubsAreBatchedAndOraclesRemain() {
        var patch=UnusedStubCleanup.propose(CODE,List.of(diagnostic("sample.SubjectTest","first",6),diagnostic("sample.SubjectTest","second",11)),Set.of("first","second"));
        assertTrue(patch.available()); assertEquals(2,patch.tests().size()); assertEquals(2,patch.evidence().size());
        assertFalse(patch.code().contains("when(")); assertTrue(patch.code().contains("subject.act()"));
        assertTrue(patch.code().contains("assertEquals(1, subject.value())"));
    }
    public void testPassedTestsWrongOwnersUnreportedLinesAndUnknownExceptionsAreProtected() {
        assertFalse(UnusedStubCleanup.propose(CODE,List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("second")).available());
        assertFalse(UnusedStubCleanup.propose(CODE,List.of(diagnostic("other.SubjectTest","first",6)),Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(CODE,List.of(diagnostic("sample.SubjectTest","first",7)),Set.of("first")).available());
        var d=diagnostic("sample.SubjectTest","first",6);d.setExceptionType("java.lang.RuntimeException");
        assertFalse(UnusedStubCleanup.propose(CODE,List.of(d),Set.of("first")).available());
    }
    public void testDoesNotDeleteSpiesOrSideEffectsOrAHelperInsideAnOracle() {
        var ds=List.of(diagnostic("sample.SubjectTest","first",6));
        assertFalse(UnusedStubCleanup.propose(CODE.replace("@org.mockito.Mock","@org.mockito.Spy"),ds,Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(CODE.replace("@org.mockito.Mock","@org.mockito.Mock(answer=org.mockito.Answers.CALLS_REAL_METHODS)"),ds,Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(CODE.replace("thenReturn(\"one\")","thenReturn(updateState())"),ds,Set.of("first")).available());
        String helper=CODE.replace("@org.junit.jupiter.api.Test void first()", "Repo first()")
                .replace("subject.act();", "return repo;").replace("org.junit.jupiter.api.Assertions.assertEquals(2, subject.other());", "org.junit.jupiter.api.Assertions.assertNotNull(first());");
        assertFalse(UnusedStubCleanup.propose(helper,ds,Set.of("second")).available());
    }
    public void testMixedFailureKindsDoNotPreventProvenCleanupAndHelpersRequireFullRegression() {
        var other=new RuntimeDiagnostic();other.setExceptionType("org.opentest4j.AssertionFailedError");
        var patch=UnusedStubCleanup.propose(CODE,List.of(other,diagnostic("sample.SubjectTest","first",6)),Set.of("first","second"));
        assertTrue(patch.available());assertEquals(1,patch.evidence().size());assertTrue(patch.code().contains("thenReturn(\"two\")"));
        var helper=CODE.replace("@org.junit.jupiter.api.Test void first()", "void first()");
        // A helper that contains assertions cannot be edited.
        assertFalse(UnusedStubCleanup.propose(helper,List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("second")).available());
    }
    public void testTempDirectoryStringStubCanBeRemovedWithoutEvaluatingArbitraryMethods() {
        String code=CODE.replace("@org.mockito.Mock Repo repo;","@org.mockito.Mock Repo repo; @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;")
                .replace("thenReturn(\"one\")","thenReturn(temp.toString())");
        assertTrue(UnusedStubCleanup.propose(code,List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("@org.junit.jupiter.api.io.TempDir", ""),List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("first")).available());
        String derived=code.replace("temp.toString()","temp.resolve(\"images\").toString()");
        assertTrue(UnusedStubCleanup.propose(derived,List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(derived.replace("resolve(\"images\")","resolve(changingPath())"),List.of(diagnostic("sample.SubjectTest","first",6)),Set.of("first")).available());
    }
    public void testCleanupCannotTurnAStubOnlyTestIntoAnEmptyPassingTest() {
        String code="""
                package sample;
                import static org.mockito.Mockito.*;
                class SubjectTest {
                    @org.mockito.Mock Repo repo;
                    @org.junit.jupiter.api.Test void empty() {
                        when(repo.name()).thenReturn("one");
                    }
                }
                """;
        assertFalse(UnusedStubCleanup.propose(code,List.of(diagnostic("sample.SubjectTest","empty",6)),Set.of("empty")).available());
        String two=code.replace("when(repo.name()).thenReturn(\"one\");","when(repo.name()).thenReturn(\"one\");\n        when(repo.other()).thenReturn(\"two\");");
        assertFalse(UnusedStubCleanup.propose(two,List.of(diagnostic("sample.SubjectTest","empty",6),diagnostic("sample.SubjectTest","empty",7)),Set.of("empty")).available());
    }
    public void testKnownJdkListFactoriesArePureButArbitraryFactoriesRemainProtected() {
        var ds=List.of(diagnostic("sample.SubjectTest","first",6));
        String code=CODE.replace("import static org.mockito.Mockito.*;","import static org.mockito.Mockito.*; import java.util.List;")
                .replace("thenReturn(\"one\")","thenReturn(List.of(existing))");
        assertTrue(UnusedStubCleanup.propose(code,ds,Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("java.util.List","custom.List"),ds,Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("List.of(existing)","factory.create(existing)"),ds,Set.of("first")).available());
    }

    public void testCleanupRequiresKnownFactoriesAndMatchersInStubArguments() {
        var diagnostics = List.of(diagnostic("sample.SubjectTest", "first", 6));
        String code = CODE.replace("import static org.mockito.Mockito.*;",
                        "import static org.mockito.Mockito.*; import java.util.List; import java.util.Optional;")
                .replace("when(repo.name()).thenReturn(\"one\")",
                        "when(repo.find(eq(List.of(\"x\")))).thenReturn(Optional.empty())");
        assertTrue(UnusedStubCleanup.propose(code, diagnostics, Set.of("first")).available());
        assertTrue(UnusedStubCleanup.propose(code.replace("eq(List.of(\"x\"))", "java.util.List.of(\"x\")"),
                diagnostics, Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("java.util.List;", "custom.List;"),
                diagnostics, Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("List.of(\"x\")", "List.of(observe())"),
                diagnostics, Set.of("first")).available());
        assertFalse(UnusedStubCleanup.propose(code.replace("class SubjectTest {", "class SubjectTest { Object List;"),
                diagnostics, Set.of("first")).available());
    }
}
