package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.ui.step.TestCodeStepPanel;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.testFramework.PlatformTestUtil;
import java.awt.Container;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.*;

public class FailureReviewWorkflowTest extends LightJavaCodeInsightFixtureTestCase {
    public void testHumanInterventionAutomaticallyGetsOneExplanationWithoutChangingProof() throws Exception {
        var previous = LlmConfigManager.loadSettings(); boolean consent = LlmConfigManager.isPrivacyConfirmed();
        var settings = previous.copy(); settings.setEnabled(true); LlmConfigManager.save(settings, null); LlmConfigManager.setPrivacyConfirmed(true);
        var calls = new AtomicInteger();
        var panel = new UnitMindToolWindowPanel(getProject(), (request, config, cancelled) -> {
            calls.incrementAndGet(); assertFalse(SwingUtilities.isEventDispatchThread());
            var source = new org.json.JSONObject(request.facts()).getJSONArray("runtimeDiagnostics").getJSONObject(0).getJSONObject("productionSource");
            assertTrue(source.getBoolean("available")); assertTrue(source.getString("statement").contains("return 0"));
            return new FailureReviewExplanation("期望返回 3，实际返回 0", "测试准备可能没有命中目标分支", "先核对角色和查询结果");
        });
        try {
            var source = myFixture.configureByText("AlertRecordService.java", "class AlertRecordService { int count(){ return 0; } }");
            var result = new GenerationResult(); var method = new MethodModel(); method.setClassName("AlertRecordService"); method.setMethodName("count");
            method.setAnalyzedSourceHash(CodeFingerprint.sha256(source.getText())); result.setMethodModel(method);
            var file = new GeneratedTestFile(); file.setClassName("AlertRecordServiceTest"); file.setContent("class AlertRecordServiceTest {}"); result.setGeneratedTestFile(file);
            result.setValidationResult(ValidationResult.status(ValidationStatus.PASSED));
            result.getValidationResult().setCodeHash(CodeFingerprint.sha256(file.getContent()));
            result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.TEST_FAILED);
            var failure = new RuntimeDiagnostic(); failure.setTestId("AlertRecordServiceTest#shouldReturnUnreadCount"); failure.setExpectedValue("3"); failure.setActualValue("0");
            failure.setProductionFrame("at AlertRecordService.count(AlertRecordService.java:1)");
            result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().add(failure);
            panel.openBatchResult(source, result);
            PlatformTestUtil.waitWithEventsDispatching("readable failure explanation", () -> text(panel).contains("先核对角色和查询结果"), 10);
            assertEquals(1, calls.get()); assertFalse(text(panel).contains("测试有效性")); assertFalse(text(panel).contains("证据提示"));
            var refresh = UnitMindToolWindowPanel.class.getDeclaredMethod("rebuildSteps"); refresh.setAccessible(true);
            refresh.invoke(panel); refresh.invoke(panel); assertEquals(1, calls.get());
            assertEquals(ClassJUnitStatus.TEST_FAILED, panel.snapshotForDelivery().getRuntimeValidationReport().getStatus());
            assertEquals("class AlertRecordServiceTest {}", panel.snapshotForDelivery().getGeneratedTestFile().getContent());
            component(panel, TestCodeStepPanel.class).setCode("class AlertRecordServiceTest { int manualEdit; }");
            assertFalse(text(panel).contains("先核对角色和查询结果"));
            assertEquals(ClassJUnitStatus.STALE, panel.snapshotForDelivery().getRuntimeValidationReport().getStatus());
        } finally { panel.dispose(); LlmConfigManager.save(previous, null); LlmConfigManager.setPrivacyConfirmed(consent); }
    }
    private static String text(Container parent) {
        var out = new StringBuilder();
        if (parent instanceof javax.swing.text.JTextComponent area) out.append(area.getText()).append('\n');
        if (parent instanceof AbstractButton button) out.append(button.getText()).append('\n');
        if (parent instanceof JLabel label) out.append(label.getText()).append('\n');
        for (var child : parent.getComponents()) if (child instanceof Container nested) out.append(text(nested));
        return out.toString();
    }
    private static <T> T component(Container parent, Class<T> type) {
        if (type.isInstance(parent)) return type.cast(parent);
        for (var child : parent.getComponents()) if (child instanceof Container nested) {
            var found = component(nested, type); if (found != null) return found;
        }
        return null;
    }
}
