package com.casc.unittestagent.llm;

import com.casc.unittestagent.model.*;
import junit.framework.TestCase;
import org.json.JSONObject;

public class FailureReviewRequestTest extends TestCase {
    public void testCapturedFactsAreBoundedAndNeverIncludeEntireCodeOrProcessLog() {
        var result = failed();
        for (int i = 0; i < 100; i++) {
            var diagnostic = new RuntimeDiagnostic(); diagnostic.setTestId("sample.Test#case" + i);
            diagnostic.setMessage("x".repeat(20000)); diagnostic.setExpectedValue("3"); diagnostic.setActualValue("0");
            diagnostic.setFailureDetails("y".repeat(20000)); result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().add(diagnostic);
        }
        result.getRuntimeValidationReport().getFinalExecution().setOutput("FULL-PROCESS-LOG");
        var request = FailureReviewRequest.capture(result, "WHOLE-TEST-CODE", "source");
        assertNotNull(request); assertTrue(request.facts().length() <= 32000);
        assertFalse(request.facts().contains("FULL-PROCESS-LOG")); assertFalse(request.facts().contains("WHOLE-TEST-CODE"));
        var json = new JSONObject(request.facts()); assertEquals(100, json.getInt("totalRuntimeDiagnostics"));
        assertTrue(json.getJSONArray("runtimeDiagnostics").length() > 0);
        assertTrue(json.getJSONArray("runtimeDiagnostics").length() <= 8);
        assertEquals(100 - json.getJSONArray("runtimeDiagnostics").length(), json.getInt("omittedRuntimeDiagnostics"));
        assertEquals("3", json.getJSONArray("runtimeDiagnostics").getJSONObject(0).getString("expected"));
        assertEquals(ClassJUnitStatus.TEST_FAILED, result.getRuntimeValidationReport().getStatus());
    }
    public void testSuccessfulStaleAndChangedSourceResultsDoNotRequestExplanation() {
        var result = new GenerationResult(); assertNull(FailureReviewRequest.capture(result, "code", "source"));
        result = failed(); var method = new MethodModel(); method.setAnalyzedSourceHash("old-source"); result.setMethodModel(method);
        assertNull(FailureReviewRequest.capture(result, "code", "new-source"));
        result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.STALE);
        assertNull(FailureReviewRequest.capture(result, "code", "old-source"));
        result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.PASSED);
        assertNull(FailureReviewRequest.capture(result, "code", "old-source"));
    }
    public void testCandidateOrDiagnosticChangesInvalidateTheFingerprint() {
        var result = failed(); var request = FailureReviewRequest.capture(result, "before", "source");
        assertFalse(request.fingerprint().equals(FailureReviewRequest.capture(result, "after", "source").fingerprint()));
        result.getRuntimeValidationReport().getFinalExecution().setFailed(2);
        assertFalse(request.fingerprint().equals(FailureReviewRequest.capture(result, "before", "source").fingerprint()));
    }
    public void testExplanationProtocolRejectsCodeAndOversizedConclusions() {
        var good = "{\"summary\":\"期望 3，实际 0\",\"possibleCause\":\"可能未命中目标分支\",\"nextStep\":\"核对传入角色和查询结果\"}";
        assertTrue(FailureReviewExplanation.parse(good).displayText().contains("期望 3"));
        for (String invalid : new String[]{new JSONObject(good).put("testCode", "class Rewritten {}").toString(),
                new JSONObject(good).put("summary", "x".repeat(401)).toString(), "{\"summary\":\"missing fields\"}"}) {
            try { FailureReviewExplanation.parse(invalid); fail("Invalid response accepted"); }
            catch (LlmResponseFormatException expected) { }
        }
    }
    private GenerationResult failed() {
        var result = new GenerationResult(); result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.TEST_FAILED); return result;
    }
}
