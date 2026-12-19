package com.casc.unittestagent.validation;

import com.casc.unittestagent.model.*;
import junit.framework.TestCase;
import java.util.*;

public class JUnitExecutionEvidenceTest extends TestCase {
    private static final String CODE = "import org.junit.jupiter.api.Test; class T { @Test void exercise() {} }";

    public void testAggregateSuccessWithoutTestRecordsCannotAuthorizeWrite() {
        var run = passing("T#exercise()"); run.getTestCases().clear();
        JUnitExecutionEvidence.requireDeclaredTests(CODE, run);
        assertTrue(run.isSuccessful()); assertEquals(0, run.getExitCode());
        assertFalse(run.isFullySuccessful()); assertFalse(run.getEvidenceFailures().isEmpty());
        var report = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED);
        report.setCodeHash("test"); report.setSourceHash("source"); report.setFinalExecution(run);
        assertFalse(report.isPassedFor("test", "source"));
    }
    public void testUndiscoveredMethodRejectsEvidenceWithoutInventingProcessFailure() {
        var run = passing("T#exercise()");
        JUnitExecutionEvidence.requireDeclaredTests(CODE.replace("} }", "} @Test private void ignored() {} }"), run);
        assertEquals(0, run.getExitCode()); assertTrue(run.isSuccessful()); assertFalse(run.isFullySuccessful());
        assertEquals("JUnitUndiscoveredTests", run.getDiagnostics().get(0).getExceptionType());
    }
    public void testRecordFailureCannotHideBehindGreenCounters() {
        var run = passing("T#exercise()"); run.getTestCases().get(0).setSuccessful(false);
        assertTrue(run.isSuccessful()); assertFalse(run.isFullySuccessful());
    }
    public void testEqualTotalsDoNotProveSameInvocationInventory() {
        var baseline = passing("T#exercise()[1]", "T#exercise()[2]");
        var measured = passing("T#exercise()[1]", "T#exercise()[3]");
        assertFalse(JUnitExecutionEvidence.sameInventory(baseline, measured));
        JUnitExecutionEvidence.requireSameInventory(baseline, measured);
        assertEquals(0, measured.getExitCode()); assertFalse(measured.isFullySuccessful());
        assertEquals("JUnitInventoryChanged", measured.getDiagnostics().get(0).getExceptionType());
    }
    public void testInvocationMultiplicityMattersButOrderingDoesNot() {
        var baseline = passing("T#exercise()[1]", "T#exercise()[1]", "T#exercise()[2]");
        assertTrue(JUnitExecutionEvidence.sameInventory(baseline,
                passing("T#exercise()[2]", "T#exercise()[1]", "T#exercise()[1]")));
        assertFalse(JUnitExecutionEvidence.sameInventory(baseline,
                passing("T#exercise()[2]", "T#exercise()[2]", "T#exercise()[1]")));
    }
    public void testInventoryBindingHandlesNestedTypesAndOverloads() {
        String code = "import org.junit.jupiter.api.Test; class T { class Nested { @Test void exercise(String s) {} @Test void exercise(int s) {} } }";
        var missing = JUnitExecutionEvidence.unexecutedMethods(code, passing("T$Nested#exercise(java.lang.String)"));
        assertEquals(Set.of("T.Nested#exercise(int)"), missing.keySet());
    }
    public void testInheritedPassingOverloadCannotSupplyEvidenceForUndiscoveredLocalTest() {
        String code = "import org.junit.jupiter.api.Test; class SubjectTest extends Base { "
                + "@Test private void exercise(String ignored) {} }";
        // Jupiter reports inherited tests with the selected subclass as their classname.
        for (String inherited : List.of("SubjectTest#exercise()", "SubjectTest#exercise(int)")) {
            var run = passing(inherited);
            JUnitExecutionEvidence.requireDeclaredTests(code, run);
            assertFalse(inherited, run.isFullySuccessful());
            assertEquals("JUnitUndiscoveredTests", run.getDiagnostics().get(0).getExceptionType());
        }
    }
    public void testReportedSignaturesMatchGenericErasureAndLegacyNoArgumentNames() {
        String code = "import org.junit.jupiter.params.ParameterizedTest; class T<X extends CharSequence> {"
                + "@ParameterizedTest <Y extends X> void value(Y... input) {} "
                + "@ParameterizedTest <Z> void unbounded(Z input) {} "
                + "@org.junit.Test public void legacy() {} }";
        var run = passing("T#value(CharSequence[])[1]", "T#unbounded(Object)[2]", "T#legacy[0: input(3)]");
        JUnitExecutionEvidence.requireDeclaredTests(code, run);
        assertTrue(run.getEvidenceFailures().toString(), run.isFullySuccessful());
    }
    public void testFullyQualifiedOverloadsRemainDistinctAfterTypeErasure() {
        String code = "import java.util.Date; class T { @org.junit.jupiter.params.ParameterizedTest "
                + "void value(Date value) {} @org.junit.jupiter.params.ParameterizedTest void value(java.sql.Date value) {} }";
        var partial = passing("T#value(java.sql.Date)[1]");
        assertEquals(Set.of("T#value(Date)"), JUnitExecutionEvidence.unexecutedMethods(code, partial).keySet());
        var complete = passing("T#value(java.util.Date)[1]", "T#value(java.sql.Date)[1]");
        JUnitExecutionEvidence.requireDeclaredTests(code, complete);
        assertTrue(complete.getEvidenceFailures().toString(), complete.isFullySuccessful());
    }
    public void testJava17TestInventoryStillRequiresEveryDeclaredTestToRun() {
        String code = """
                import org.junit.jupiter.api.Test;
                class T {
                    record Input(int value) {}
                    @Test void exercise() {
                        Object input = new Input(1);
                        int value = input instanceof Input item ? item.value() : 0;
                        int expected = switch (value) { case 1 -> 1; default -> 0; };
                        org.junit.jupiter.api.Assertions.assertEquals(1, expected);
                    }
                    @Test void another() {}
                }
                """;
        var complete = passing("T#exercise()", "T#another()");
        JUnitExecutionEvidence.requireDeclaredTests(code, complete);
        assertTrue(complete.isFullySuccessful());
        var incomplete = passing("T#exercise()");
        JUnitExecutionEvidence.requireDeclaredTests(code, incomplete);
        assertFalse(incomplete.isFullySuccessful());
        assertEquals("JUnitUndiscoveredTests", incomplete.getDiagnostics().get(0).getExceptionType());
    }
    private static TestExecutionSummary passing(String... ids) {
        var run = new TestExecutionSummary(); run.setFound(ids.length); run.setSucceeded(ids.length); run.setExitCode(0);
        run.setTestCases(new ArrayList<>(Arrays.stream(ids).map(id -> new TestCaseExecution(id, true, false)).toList()));
        return run;
    }
}
