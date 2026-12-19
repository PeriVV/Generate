package com.casc.unittestagent.ui;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.ui.component.UnitMindStepperPanel;
import com.casc.unittestagent.ui.step.TestCodeStepPanel;
import com.intellij.testFramework.LightPlatformTestCase;
import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

public class WorkspaceUiTest extends LightPlatformTestCase {
    public void testStepperResizesAndSupportsKeyboardNavigationWithoutLosingStatus() throws Exception {
        var selected = new AtomicInteger(-1);
        var steps = new UnitMindStepperPanel(new String[]{"静态分析结果", "策略与场景", "Mock策略", "测试代码", "写入测试文件"}, selected::set);
        steps.update(0, new StepStatus[]{StepStatus.SUCCESS, StepStatus.WARNING, StepStatus.NOT_STARTED,
                StepStatus.NOT_STARTED, StepStatus.NOT_STARTED});
        steps.setSize(900, 46); steps.doLayout();
        var first = (JToggleButton) steps.getComponent(0);
        assertTrue(first.getText().contains("静态分析结果"));
        steps.setSize(320, 46); steps.doLayout();
        assertEquals("1 分析", first.getText());
        assertTrue(first.isFocusable());
        first.getActionMap().get("unitmind.step.1").actionPerformed(new ActionEvent(first, 0, "right"));
        assertEquals(1, selected.get());
        assertTrue(((JToggleButton) steps.getComponent(1)).getToolTipText().contains(StepStatus.WARNING.getDisplayText()));
        for (var child : steps.getComponents()) {
            assertTrue(child.getX() >= 0 && child.getX() + child.getWidth() <= 320);
            assertEquals(steps.getComponent(0).getY(), child.getY());
        }
        render(steps, "steps-320", 320, 46, false);
    }

    public void testEditorAndActionsRemainUsableInNarrowWorkspace() throws Exception {
        String code = "import org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.*;\n\n"
                + "class PriceServiceTest {\n    @Test\n    void rejectsNegativeQuantity() {\n"
                + "        PriceService service = new PriceService();\n"
                + "        assertThrows(IllegalArgumentException.class,\n"
                + "                () -> service.total(-1));\n    }\n}\n";
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED);
        runtime.getFinalExecution().setFound(1); runtime.getFinalExecution().setSucceeded(1);
        var panel = new TestCodeStepPanel(getProject(), GenerationStatus.SUCCESS, code, code, "", "",
                ValidationResult.status(ValidationStatus.PASSED), new CoverageReport(), runtime,
                false, true, true, false, ignored -> {}, () -> {}, ignored -> {}, () -> {}, () -> {}, ignored -> {}, 0);
        for (int width : new int[]{320, 420}) {
            render(panel, "code-" + width, width, 760, true);
            assertEquals(code, panel.getCode());
        }
    }

    public void testSettingsGroupsFitWithoutHidingConnectionOrCoverageControls() throws Exception {
        var dialog = new UnitMindSettingsDialog(getProject());
        try {
            var content = dialog.getContentPanel();
            if (content == null) content = dialog.createCenterPanel();
            var tabs = find(content, JTabbedPane.class);
            assertNotNull(tabs); assertEquals(2, tabs.getTabCount());
            tabs.setUI(new javax.swing.plaf.basic.BasicTabbedPaneUI());
            for (int tab = 0; tab < tabs.getTabCount(); tab++) {
                tabs.setSelectedIndex(tab);
                render(content, "settings-" + tab, 680, 540, false);
                var page = (JScrollPane) tabs.getComponentAt(tab);
                assertEquals(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER, page.getHorizontalScrollBarPolicy());
                assertTrue(page.getViewport().getHeight() > 300);
            }
        } finally {
            dialog.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE);
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        }
    }

    public void testReviewHistorySearchIncludesDraftsBeyondTheFirstTwoPages() {
        var reviews = java.util.stream.IntStream.range(0, 105).mapToObj(i -> {
            var key = new com.casc.unittestagent.service.batch.BatchReviewStore.Key("batch-" + i, "target-" + i, "source");
            var target = new com.casc.unittestagent.batch.BatchTarget(key.targetId(), "/sample/Example" + i + ".java",
                    "Example" + i + "#check()", "source", "Example" + i + "#check");
            return new com.casc.unittestagent.service.batch.BatchReviewStore.SavedReview(key, target);
        }).toList();
        var dialog = new ReviewHistoryDialog(getProject(), reviews);
        try {
            assertEquals(reviews.get(0), dialog.selected());
            var content = dialog.getContentPanel();
            JButton next = button(content == null ? dialog.createCenterPanel() : content, "下一页");
            assertNotNull(next);
            next.doClick(0);
            next.doClick(0);
            assertEquals(reviews.get(100), dialog.selected());
            assertFalse(next.isEnabled());
            var search = (JTextField) dialog.getPreferredFocusedComponent();
            search.setText("BATCH-104 example104");
            assertEquals(reviews.get(104), dialog.selected());
            search.setText("missing");
            assertNull(dialog.selected());
        } finally {
            dialog.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE);
        }
    }

    public void testHumanReviewKeepsEvidenceCollapsedAndCodeReadableAtNarrowWidths() throws Exception {
        String code = "class AlertRecordServiceTest {\n" + "    // 测试代码与原始断言保留\n".repeat(30) + "}\n";
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.NEEDS_REVIEW);
        runtime.setStopReason(ClassJUnitStopReason.ORACLE_INCONCLUSIVE);
        var oracle = new OracleAssessment(); oracle.setRootCauseCategory("ASSERTION_VALUE_MISMATCH"); runtime.setOracleAssessment(oracle);
        var diagnostic = new RuntimeDiagnostic(); diagnostic.setTestId("com.casc.platform.governance.service.AlertRecordServiceTest#shouldExerciseGetUnreadCountSourcePath5()");
        diagnostic.setTestFrame("at com.casc.platform.governance.service.AlertRecordServiceTest.shouldExerciseGetUnreadCountSourcePath5(AlertRecordServiceTest.java:175)");
        diagnostic.setCategory("ASSERTION_VALUE_MISMATCH"); diagnostic.setFailurePhase(RuntimeFailurePhase.TEST_BODY);
        diagnostic.setExpectedValue("3"); diagnostic.setActualValue("0"); runtime.getFinalExecution().getDiagnostics().add(diagnostic);
        runtime.getFinalExecution().setFound(14); runtime.getFinalExecution().setSucceeded(13); runtime.getFinalExecution().setFailed(1);
        var panel = new TestCodeStepPanel(getProject(), GenerationStatus.SUCCESS, code, code, "", "",
                ValidationResult.status(ValidationStatus.PASSED), new CoverageReport(), runtime,
                false, true, true, false, ignored -> {}, () -> {}, ignored -> {}, () -> {}, () -> {}, ignored -> {}, 0);
        panel.showFailureReview(new com.casc.unittestagent.service.FailureReviewController.State(
                com.casc.unittestagent.service.FailureReviewController.Phase.READY,
                new com.casc.unittestagent.llm.FailureReviewExplanation("测试期望未读数为 3，实际返回 0。",
                        "可能是测试准备的角色或查询结果没有命中预期分支。", "先核对传入角色、分组查询结果，以及期望值 3 的业务依据。"), ""), () -> {}, () -> {});
        for (int width : new int[]{320, 420}) {
            render(panel, "human-review-" + width, width, 760, true);
            var split = find(panel, com.intellij.ui.OnePixelSplitter.class);
            assertTrue("code area must remain useful", split.getSecondComponent().getHeight() > 300);
            assertEquals(code, panel.getCode());
            var explanation = named(panel, "failureReviewExplanation");
            assertNotNull(explanation);
            assertTrue("all three explanation paragraphs must fit", explanation.getHeight() >= explanation.getPreferredSize().height - 2);
        }
        assertFalse(disclosure(panel, "reportDisclosure.generation.feedback").isExpanded());
        panel.showFailureReview(new com.casc.unittestagent.service.FailureReviewController.State(
                com.casc.unittestagent.service.FailureReviewController.Phase.READY,
                new com.casc.unittestagent.llm.FailureReviewExplanation("运行失败：期望 3，实际 0。",
                        "模型未提供格式完整的解读，暂不能确认根因；此处仅列出运行事实。", "先定位失败测试，核对实际执行的输入和语句。", true), ""), () -> {}, () -> {});
        for (int width : new int[]{320, 420}) {
            render(panel, "human-review-fallback-" + width, width, 760, true);
            var explanation = named(panel, "failureReviewExplanation");
            assertTrue("fallback paragraphs must fit", explanation.getHeight() >= explanation.getPreferredSize().height - 2);
            assertEquals(code, panel.getCode());
        }
    }
    private com.casc.unittestagent.ui.component.ReportDisclosurePanel disclosure(Container parent, String name) {
        if (name.equals(parent.getName())) return (com.casc.unittestagent.ui.component.ReportDisclosurePanel) parent;
        for (var child : parent.getComponents()) if (child instanceof Container nested) {
            var found = disclosure(nested, name); if (found != null) return found;
        }
        return null;
    }
    private JComponent named(Container parent, String name) {
        if (name.equals(parent.getName())) return (JComponent) parent;
        for (var child : parent.getComponents()) if (child instanceof Container nested) {
            var found = named(nested, name); if (found != null) return found;
        }
        return null;
    }

    public void testHistoryStoragePreviewsInBackgroundAndPolicyChangesInvalidateDeletion() throws Exception {
        var directory = Files.createTempDirectory("history-dialog-");
        var archive = Files.createDirectory(directory.resolve("archives"));
        var drafts = Files.createDirectory(directory.resolve("reviews"));
        var writer = new com.casc.unittestagent.service.batch.BatchReviewStore(drafts);
        var key = new com.casc.unittestagent.service.batch.BatchReviewStore.Key("completed-batch", "target", "source");
        var result = new GenerationResult(); var file = new GeneratedTestFile(); file.setContent("class ExampleTest {}");
        result.setGeneratedTestFile(file); writer.select(key, result, false);
        writer.committed(key, com.casc.unittestagent.util.CodeFingerprint.sha256(file.getContent())); writer.dispose();
        try (var paths = Files.list(drafts)) {
            for (var path : paths.toList()) Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(86400L * 200)));
        }
        var store = new com.casc.unittestagent.service.batch.BatchReviewStore(drafts);
        var originalPolicy = com.casc.unittestagent.service.batch.HistoryRetentionPolicy.load(getProject());
        var dialog = new HistoryStorageDialog(getProject(), store, archive);
        try {
            var content = dialog.getContentPanel();
            if (content == null) content = dialog.createCenterPanel();
            var preview = button(content, "保存策略并预览清理");
            var clean = button(content, "清理预览中的记录");
            awaitEnabled(preview); assertFalse(clean.isEnabled());
            var days = find(content, JSpinner.class); days.setValue(90);
            preview.doClick(); awaitEnabled(preview);
            assertTrue(clean.isEnabled());
            var table = find(content, JTable.class); assertEquals(1, table.getRowCount());
            assertEquals("completed-batch", table.getValueAt(0, 0));
            render(content, "history-storage", 660, 480, false);
            days.setValue(365); assertFalse(clean.isEnabled()); assertEquals(0, table.getRowCount());
        } finally {
            dialog.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE);
            originalPolicy.save(getProject()); store.dispose();
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        }
    }
    private void awaitEnabled(JButton button) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!button.isEnabled() && System.nanoTime() < deadline) {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(10);
        }
        assertTrue("Background storage operation did not complete", button.isEnabled());
    }
    private JButton button(Container parent, String label) {
        for (var child : parent.getComponents()) {
            if (child instanceof JButton button && label.equals(button.getText())) return button;
            if (child instanceof Container nested) { var match = button(nested, label); if (match != null) return match; }
        }
        return null;
    }

    private <T> T find(Container parent, Class<T> type) {
        if (type.isInstance(parent)) return type.cast(parent);
        for (var child : parent.getComponents()) if (child instanceof Container nested) {
            var match = find(nested, type); if (match != null) return match;
        }
        return null;
    }

    private void render(JComponent component, String name, int width, int height, boolean attachEditor) throws Exception {
        var root = new JRootPane(); root.setContentPane(component); root.setSize(width, height);
        var host = new JPanel(new BorderLayout()); host.add(root, BorderLayout.CENTER);
        root.setGlassPane(new com.intellij.openapi.wm.impl.IdeGlassPaneImpl(root));
        try {
            if (attachEditor) root.addNotify();
            for (int i = 0; i < 4; i++) layout(root);
            var image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            root.printAll(graphics); graphics.dispose();
            var directory = Path.of(System.getProperty("unitmind.test.reportRoot"), "ui-refresh");
            Files.createDirectories(directory);
            javax.imageio.ImageIO.write(image, "png", directory.resolve(name + ".png").toFile());
        } finally { if (attachEditor) root.removeNotify(); }
    }

    private void layout(Container parent) {
        parent.doLayout();
        for (var child : parent.getComponents()) if (child instanceof Container nested) layout(nested);
    }
}
