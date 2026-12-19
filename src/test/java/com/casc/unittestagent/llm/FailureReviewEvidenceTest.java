package com.casc.unittestagent.llm;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;
import org.json.JSONObject;
import java.util.List;

public class FailureReviewEvidenceTest extends TestCase {
    private static final String SOURCE = "package sample;\nclass ProjectService {\n String uploadCover() {\n"
            + "  String old = config.getCoverAbsolutePath();\n  return Path.of(config.getCoverPath(), fileName).toString();\n }\n}\n";
    private GenerationResult failure() {
        var result = new GenerationResult(); var method = new MethodModel();
        method.setClassName("ProjectService"); method.setPackageName("sample"); method.setMethodName("uploadCover");
        method.setSourceStartLine(3); method.setSourceEndLine(6); method.setAnalyzedSourceHash(CodeFingerprint.sha256(SOURCE));
        result.setMethodModel(method); result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.NEEDS_REVIEW);
        var diagnostic = new RuntimeDiagnostic(); diagnostic.setProductionFrame("at sample.ProjectService.uploadCover(ProjectService.java:5)");
        diagnostic.setExceptionType("java.lang.NullPointerException"); diagnostic.setMessage("Path.of received null");
        result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().add(diagnostic);
        return result;
    }
    private JSONObject facts(GenerationResult result, String source) {
        return new JSONObject(FailureReviewRequest.capture(result, "test", CodeFingerprint.sha256(SOURCE), source).facts());
    }
    private JSONObject first(JSONObject facts) { return facts.getJSONArray("runtimeDiagnostics").getJSONObject(0); }

    public void testExactFailureLineReplacesUnverifiedOracleAndStopProse() {
        var result = failure(); var assessment = new OracleAssessment();
        assessment.setEvidence(List.of("WRONG_OLD_CLAIM: line 5 reads record.getCover()"));
        result.getRuntimeValidationReport().setOracleAssessment(assessment);
        result.getRuntimeValidationReport().setMessage("WRONG_STOP_CLAIM: line 5 reads getCoverAbsolutePath()");
        var facts = facts(result, SOURCE); var statement = first(facts).getJSONObject("productionSource");
        assertTrue(statement.getBoolean("available")); assertEquals(5, statement.getInt("line"));
        assertTrue(statement.getString("statement").contains("config.getCoverPath()"));
        assertFalse(statement.getString("statement").contains("getCoverAbsolutePath"));
        assertFalse(facts.toString().contains("WRONG_OLD_CLAIM")); assertFalse(facts.toString().contains("WRONG_STOP_CLAIM"));
        assertEquals("WRONG_OLD_CLAIM: line 5 reads record.getCover()", assessment.getEvidence().get(0));
    }
    public void testDifferentSourceTextCannotClaimVerifiedLineNumbers() {
        var source = first(facts(failure(), SOURCE.replace("getCoverPath()", "wrongPath()"))).getJSONObject("productionSource");
        assertFalse(source.getBoolean("available")); assertFalse(source.has("statement"));
    }
    public void testSameFileNameInAnotherPackageDoesNotMatch() {
        var result = failure(); result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().get(0)
                .setProductionFrame("at other.ProjectService.uploadCover(ProjectService.java:5)");
        assertFalse(first(facts(result, SOURCE)).getJSONObject("productionSource").getBoolean("available"));
    }
    public void testOutOfRangeFramesAreNotClampedOntoUnrelatedSource() {
        var result = failure(); result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().get(0)
                .setProductionFrame("at sample.ProjectService.uploadCover(ProjectService.java:900)");
        assertFalse(first(facts(result, SOURCE)).getJSONObject("productionSource").getBoolean("available"));
    }
    public void testTestArrangeContextNeedsMatchingCandidateAndTestOwner() {
        String code = "package sample;\nclass ProjectServiceTest {\n void test() {\n  when(repository.save(any())).thenReturn(separateObject);\n  assertEquals(777, service.create());\n }\n}";
        var result = failure(); var file = new GeneratedTestFile(); file.setPackageName("sample"); file.setClassName("ProjectServiceTest"); file.setContent(code);
        result.setGeneratedTestFile(file); result.getValidationResult().setCodeHash(CodeFingerprint.sha256(code));
        result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().get(0)
                .setTestFrame("at sample.ProjectServiceTest.test(ProjectServiceTest.java:5)");
        var request = FailureReviewRequest.capture(result, code, CodeFingerprint.sha256(SOURCE), SOURCE);
        var test = first(new JSONObject(request.facts())).getJSONObject("testSource");
        assertTrue(test.getBoolean("available")); assertTrue(test.toString().contains("thenReturn(separateObject)"));
        request = FailureReviewRequest.capture(result, code + "// edited", CodeFingerprint.sha256(SOURCE), SOURCE);
        assertFalse(first(new JSONObject(request.facts())).getJSONObject("testSource").getBoolean("available"));
    }
    public void testPreflightStageAndDisplayedSummaryStayDistinctFromCompilerFailure() {
        var result = new GenerationResult(); result.setValidationResult(ValidationResult.status(ValidationStatus.FAILED));
        var diagnostic = new CompileDiagnostic("ERROR", "REFLECTION_FIELD_ACCESS_UNSAFE", "反射访问 hasChildren 被预检阻止", 66, 1, "", true);
        diagnostic.setValidationStage(ValidationStage.SOURCE_PREFLIGHT); result.getValidationResult().getDiagnostics().add(diagnostic);
        var request = FailureReviewRequest.capture(result, "test", "source");
        assertEquals("SOURCE_PREFLIGHT", new JSONObject(request.facts()).getJSONArray("compileDiagnostics").getJSONObject(0).getString("stage"));
        var answer = request.normalize(new FailureReviewExplanation("测试源码编译失败，反射访问被拦截。", "可能使用了不支持的反射字段", "核对公开 API"));
        assertTrue(answer.summary().contains("源码预检未通过")); assertFalse(answer.summary().contains("编译失败"));
        assertTrue(request.factualFallback().summary().contains("源码预检未通过"));
    }
    public void testPresentationDropsInventedRemainingFailuresWithoutRemovingSpecificAction() {
        var request = FailureReviewRequest.capture(failure(), "test", CodeFingerprint.sha256(SOURCE), SOURCE);
        for (String suffix : List.of("；其余失败未展开。", "；另1个失败未展开。", "，还有 2 个失败未列出。")) {
            var answer = request.normalize(new FailureReviewExplanation("期望 777，实际 null", "可能保存后未回填", "先核对 save 的入参和返回对象" + suffix));
            assertEquals("先核对 save 的入参和返回对象", answer.nextStep());
        }
    }
    public void testNoDiagnosticFallbackDoesNotInventARootCause() {
        var result = new GenerationResult(); result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.NEEDS_REVIEW);
        var fallback = FailureReviewRequest.capture(result, "test", "source").factualFallback();
        assertTrue(fallback.factsOnly()); assertTrue(fallback.summary().contains("无法确认"));
        assertTrue(fallback.nextStep().contains("退出码")); assertTrue(fallback.nextStep().contains("JUnit"));
    }
    public void testHarmlessMetadataAndSnakeCaseNamesDoNotDiscardUsefulExplanation() {
        var response = "{\"summary\":\"期望3实际0\",\"possible_cause\":\"可能角色不匹配\",\"next_step\":\"核对角色与目标分组\",\"notes\":\"忽略的附加元数据\"}";
        var answer = FailureReviewExplanation.parse(response);
        assertEquals("核对角色与目标分组", answer.nextStep()); assertFalse(answer.displayText().contains("附加元数据")); assertFalse(answer.factsOnly());
    }
    public void testMissingExecutionIsNotPresentedAsNoFailuresAndDoesNotInventAStackFrame() {
        var result = new GenerationResult(); result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.NEEDS_REVIEW);
        var request = FailureReviewRequest.capture(result, "test", "source");
        var answer = request.normalize(new FailureReviewExplanation("未发现失败", "没有错误", "打开不存在的失败栈帧"));
        assertTrue(answer.summary().contains("无法确认")); assertFalse(answer.summary().contains("未发现失败"));
        assertTrue(answer.nextStep().contains("退出码")); assertFalse(answer.nextStep().contains("栈帧"));
    }
    public void testModelCannotInventPerGroupCountsButAssertionValuesRemainVisible() {
        var request = FailureReviewRequest.capture(failure(), "test", CodeFingerprint.sha256(SOURCE), SOURCE);
        var answer = request.normalize(new FailureReviewExplanation("4个uploadCover测试期望1，实际0；另两例报未使用桩", "可能初始化不完整", "检查输入"));
        assertFalse(answer.summary().contains("4个")); assertFalse(answer.summary().contains("另两例"));
        assertTrue(answer.summary().contains("期望1，实际0"));
    }
    public void testMissingExecutionDoesNotHideAnExistingCompileEnvironmentDiagnosis() {
        for (var status : java.util.List.of(ValidationStatus.FAILED, ValidationStatus.ENVIRONMENT_ERROR)) {
            var result = new GenerationResult(); result.getValidationResult().setStatus(status);
            result.getValidationResult().setTestEnvironmentNote("未配置项目 JDK，无法启动编译器");
            var request = FailureReviewRequest.capture(result, "test", "source");
            var explanation = new FailureReviewExplanation("编译环境不可用", "项目 JDK 未配置", "先检查项目 SDK 设置");
            assertEquals(explanation, request.normalize(explanation));
            assertTrue(request.facts().contains("未配置项目 JDK"));
        }
    }
    public void testConstructorAndTestHelperFactsAreIncludedWithoutAnotherTestsSetup() {
        String source = "package sample;\nclass SocketService {\n private static SocketService instance;\n SocketService() { instance = this; }\n void send(String scope) {\n  if (instance != null) instance.broadcast(scope);\n }\n}\n";
        String code = "package sample;\nclass SocketServiceTest {\n static class RecordingSession {\n  URI getUri() { return URI.create(\"ws://localhost/ws/\" + id); }\n }\n @Test\n void unrelated() { dangerousSetupForAnotherTest(); }\n}";
        var result = failure(); var method = result.getMethodModel(); method.setClassName("SocketService"); method.setSourceStartLine(5); method.setSourceEndLine(7);
        method.setAnalyzedSourceHash(CodeFingerprint.sha256(source));
        var file = new GeneratedTestFile(); file.setPackageName("sample"); file.setClassName("SocketServiceTest"); file.setContent(code); result.setGeneratedTestFile(file);
        result.getValidationResult().setCodeHash(CodeFingerprint.sha256(code));
        var facts = new JSONObject(FailureReviewRequest.capture(result, code, CodeFingerprint.sha256(source), source).facts());
        assertTrue(facts.getJSONObject("targetMethodSource").toString().contains("instance = this"));
        assertTrue(facts.getJSONObject("testFixtureSource").toString().contains("getUri()"));
        assertFalse(facts.getJSONObject("testFixtureSource").toString().contains("dangerousSetupForAnotherTest"));
    }
}
