package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.service.batch.BatchTargetCollector;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import javax.swing.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

public class BatchToolWindowPanelTest extends LightJavaCodeInsightFixtureTestCase {
    private BatchToolWindowPanel panel;
    private BatchSession session;

    @Override protected void tearDown() throws Exception {
        try {
            if (session != null) session.close();
            if (panel != null) panel.dispose();
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        } finally { super.tearDown(); }
    }

    public void testCompletedResultCanBeReviewedWhileAnotherMethodIsStillRunning() throws Exception {
        var source = myFixture.addFileToProject("Immediate.java", "class Immediate {static int a(int n){return n+1;} static int b(int n){return n+2;}}");
        var targets = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        var release = new java.util.concurrent.Semaphore(0); var reviewed = new java.util.concurrent.atomic.AtomicInteger();
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> reviewed.incrementAndGet());
        session = new BatchSession(targets, 2, TestStrategySelection.defaults(), "", (target, guide, strategies, stop) -> {
            if (target.methodSignature().contains("#b(")) release.acquire();
            return compiled(guide);
        }, snapshot -> {});
        panel.attachSession(session); session.start();
        try {
            await(() -> session.snapshot().completedCount() == 1);
            panel.showSnapshot(session.snapshot()); table(panel).setRowSelectionInterval(0, 0);
            assertEquals(BatchStatus.RUNNING, session.snapshot().status());
            assertTrue(button(panel, "审阅所选结果").isEnabled());
            button(panel, "审阅所选结果").doClick(); assertEquals(1, reviewed.get());
        } finally { release.release(); }
    }

    public void testValidatingTheSameReviewedTextRefreshesInvocationCounts() throws Exception {
        var source = myFixture.addFileToProject("Refresh.java", "class Refresh {static int f(int n){return n+1;}}");
        var targets = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        var store = new com.casc.unittestagent.service.batch.BatchReviewStore(java.nio.file.Files.createTempDirectory("unitmind-review-counters-"));
        com.intellij.openapi.util.Disposer.register(getTestRootDisposable(), store);
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {}); panel.setReviewStore(store);
        session = new BatchSession(targets, 1, TestStrategySelection.defaults(), "",
                (target, guide, strategies, cancelled) -> compiled(guide), snapshot -> {});
        panel.attachSession(session); session.start(); await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        var draft = session.result(targets.get(0).id()); var key = panel.reviewKey(targets.get(0));
        store.select(key, draft, false); panel.showSnapshot(session.snapshot());
        assertEquals("NOT_RUN", table(panel).getModel().getValueAt(0, 5));
        // The UI receives a new observed runtime result without any test text edit.
        var execution = new TestExecutionSummary(); execution.setFound(3); execution.setSucceeded(3);
        draft.getRuntimeValidationReport().setStatus(ClassJUnitStatus.PASSED);
        draft.getRuntimeValidationReport().setFinalExecution(execution);
        store.select(key, draft, false); panel.refreshReviewedDrafts();
        assertEquals("通过 3/3", table(panel).getModel().getValueAt(0, 5));
    }

    public void testCheckpointGuidanceContinuesPendingWorkAndSelectedRetryOnly() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        var targets = targets(3);
        session = new BatchSession(targets, 1, 2, TestStrategySelection.defaults(), "initial",
                (target, guidance, strategies, cancelled) -> { calls.add(target.id() + ":" + guidance); return compiled(guidance); }, snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.AWAITING_REVIEW);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        var table = table(panel); assertEquals("仅编译通过", table.getModel().getValueAt(0, 2));
        assertFalse(table.isCellEditable(2, 0)); assertTrue(button(panel, "应用指导并运行").isEnabled());
        button(panel, "全选当前列表").doClick();
        assertEquals(true, table.getValueAt(0, 0));
        assertEquals(true, table.getValueAt(1, 0));
        assertEquals(false, table.getValueAt(2, 0));
        button(panel, "取消全选当前列表").doClick();
        table.setValueAt(true, 0, 0); guidance(panel).setText("preserve expected values");
        assertTrue("before restart: " + session.snapshot(), button(panel, "应用指导并运行").isEnabled());
        button(panel, "应用指导并运行").doClick();
        assertTrue("restart: " + session.snapshot() + " calls=" + calls, session.snapshot().status() != BatchStatus.AWAITING_REVIEW);
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        assertTrue(calls.contains("job-0:preserve expected values"));
        assertTrue(calls.contains("job-2:preserve expected values"));
        assertFalse(calls.contains("job-1:preserve expected values"));
        assertEquals("initial", session.result("job-1").getGenerationGuidance());
        var latest = session.snapshot();
        var old = new BatchSnapshot(latest.id(), latest.revision()-1, BatchStatus.RUNNING, 0, 1, 1, 0, 1, 2,
                "", TestStrategySelection.defaults(), "", latest.items());
        panel.showSnapshot(old);
        assertEquals("仅编译通过", table.getModel().getValueAt(0, 2)); assertTrue(button(panel, "打开批次报告").isEnabled());
    }

    public void testSelectAllRespectsClassFilterAndUpdatesCoverageAction() throws Exception {
        var targets = new ArrayList<>(targets(2));
        var other = new BatchTarget("other", "/example/Other.java", "Other#f(int)", "source", "Other#f(int)");
        targets.add(other);
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        session = new BatchSession(targets, 1, TestStrategySelection.defaults(), "",
                (target, guide, strategies, cancelled) -> compiled(guide), snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        var table = table(panel);
        table.setRowSelectionInterval(0, 0);
        var measure = button(panel, "测量覆盖率");
        assertTrue(measure.isEnabled());
        assertTrue(measure.getToolTipText().contains("高亮行所属类"));
        table.setValueAt(true, 0, 0); // Other.java is the first row when all classes are shown.
        var field = BatchToolWindowPanel.class.getDeclaredField("classes");
        field.setAccessible(true);
        var filter = (JComboBox<?>) field.get(panel);
        filter.setSelectedItem(BatchToolWindowPanel.classKey(targets.get(0)));
        assertEquals(2, table.getRowCount());
        button(panel, "全选当前列表").doClick();
        assertEquals(true, table.getValueAt(0, 0));
        assertEquals(true, table.getValueAt(1, 0));
        assertEquals("测量覆盖率", measure.getText());
        assertTrue(measure.isEnabled());
        assertTrue(measure.getToolTipText().contains("测量已勾选方法"));
        button(panel, "取消全选当前列表").doClick();
        assertEquals(false, table.getValueAt(0, 0));
        assertEquals(false, table.getValueAt(1, 0));
        filter.setSelectedItem("全部类");
        assertEquals(true, table.getValueAt(0, 0));
        assertEquals(false, table.getValueAt(1, 0));
        assertEquals(false, table.getValueAt(2, 0));
    }

    public void testUncommittedSourceEditInvalidatesCompletedBatchAndBlocksReview() throws Exception {
        String original = "class Sample { int f(int n){return n+1;} int g(int n){return n*2;} }";
        var source = myFixture.addFileToProject("Sample.java", original);
        var targets = new BatchTargetCollector().collect(getProject(), List.of(source.getVirtualFile()), () -> false);
        assertEquals(2, targets.size());
        var reviewed = new java.util.concurrent.atomic.AtomicBoolean();
        panel = new BatchToolWindowPanel(getProject(), (selected, result) -> reviewed.set(true));
        session = new BatchSession(targets, 1, TestStrategySelection.defaults(), "",
                (selected, guidance, strategies, cancelled) -> compiled(""), snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive(); table(panel).setRowSelectionInterval(0, 0);
        assertTrue(button(panel, "审阅所选结果").isEnabled());
        table(panel).setValueAt(true, 0, 0);
        long revision = session.snapshot().revision();
        var document = FileDocumentManager.getInstance().getDocument(source.getVirtualFile()); assertNotNull(document);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> document.setText(original.replace("n+1", "n+2")));
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        assertEquals(revision + 1, session.snapshot().revision());
        assertTrue(session.snapshot().items().stream().allMatch(item -> item.status() == BatchItemStatus.STALE));
        panel.showSnapshot(session.snapshot()); awaitArchive();
        assertEquals(false, table(panel).getValueAt(0, 0)); assertFalse(table(panel).isCellEditable(0, 0));
        assertFalse(button(panel, "审阅所选结果").isEnabled()); assertFalse(reviewed.get());
    }

    public void testBatchChooserAndCompletedReviewRenderAtNarrowWidths() throws Exception {
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        panel.setTargets(targets(4));
        var report = button(panel, "打开批次报告");
        assertFalse(report.isVisible());
        assertNull(button(panel, "历史与存储"));
        assertNotNull(button(panel, "恢复审阅草稿"));
        render("ready-320", 320); render("ready-420", 420);
        session = new BatchSession(targets(4), 2, TestStrategySelection.defaults(), "",
                (target, guidance, strategies, cancelled) -> compiled(guidance), snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        for (int width : new int[]{320, 420}) {
            render("completed-" + width, width);
            for (Component component = report; component != panel; component = component.getParent()) {
                assertTrue("The batch report must be visible without opening the overflow menu", component.isVisible());
            }
            var bounds = SwingUtilities.convertRectangle(report.getParent(), report.getBounds(), panel);
            int tableTop = SwingUtilities.convertPoint(table(panel), 0, 0, panel).y;
            assertTrue(bounds.width >= report.getPreferredSize().width && bounds.height > 0);
            assertTrue(bounds.x >= 0 && bounds.x + bounds.width <= width);
            assertTrue(bounds.y >= 0 && bounds.y + bounds.height < tableTop);
        }
        var editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(getProject());
        report.doClick(0);
        var opened = Arrays.stream(editors.getOpenFiles()).filter(file -> file.getName().equals("report.md")
                && file.getParent().getName().equals(session.snapshot().id())).findFirst().orElse(null);
        assertNotNull("Open batch report must open the current batch's report file", opened);
        editors.closeFile(opened);
        assertTrue(button(panel, "应用指导并运行").isEnabled());
        assertNull(button(panel, "开始批量"));
    }

    public void testSelectingSourcesLetsUserSetGoalBeforeStartingWholeBatch() throws Exception {
        var code = new StringBuilder("class Automatic {");
        for (int i = 0; i < 14; i++) code.append("static int f").append(i).append("(int n){return n+1;}");
        code.append('}');
        var source = myFixture.addFileToProject("Automatic.java", code.toString());
        var gate = new java.util.concurrent.Semaphore(0);
        var entered = new java.util.concurrent.CountDownLatch(2);
        var calls = new CopyOnWriteArrayList<String>();
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {}, config ->
                (target, guide, strategies, cancelled) -> {
                    assertEquals("检查返回值与边界", guide); assertEquals(TestStrategySelection.defaults(), strategies);
                    calls.add(target.id()); entered.countDown(); gate.acquire();
                    if (target.methodSignature().contains("#f5(")) throw new IllegalArgumentException("one target failed");
                    return compiled(guide);
                });
        assertTrue(guidance(panel).isEnabled()); assertFalse(button(panel, "应用指导并运行").isEnabled());
        panel.loadSources(List.of(source.getVirtualFile()));
        await(() -> button(panel,"开始批量生成").isEnabled());
        assertTrue(calls.isEmpty()); guidance(panel).setText("检查返回值与边界"); button(panel,"开始批量生成").doClick();
        await(() -> entered.getCount() == 0);
        var field = BatchToolWindowPanel.class.getDeclaredField("session"); field.setAccessible(true);
        session = (BatchSession)field.get(panel);
        assertEquals(2, calls.size()); assertEquals(BatchStatus.RUNNING, session.snapshot().status());
        assertTrue(guidance(panel).isEnabled()); assertFalse(button(panel, "审阅所选结果").isEnabled());
        assertFalse(table(panel).isCellEditable(0, 0));
        gate.release(14);
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        awaitArchive();
        assertEquals(14, calls.size()); assertEquals(14, session.snapshot().completedCount());
        assertEquals(1L, session.snapshot().items().stream().filter(item -> item.status() == BatchItemStatus.FAILED).count());
        assertTrue(guidance(panel).isEnabled()); assertTrue(button(panel, "应用指导并运行").isEnabled());
    }

    public void testRuntimeStageProgressDoesNotTurnCompilationIntoSuccessfulExecution() throws Exception {
        var source = myFixture.addFileToProject("Progress.java", "class Progress {static int f(int n){return n+1;}}");
        var entered = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.Semaphore(0);
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {}, config -> new BatchProcessor() {
            @Override public GenerationResult process(BatchTarget target, String guide, TestStrategySelection strategies, BooleanSupplier cancelled) {
                return compiled(guide);
            }
            @Override public GenerationResult process(BatchTarget target, String guide, TestStrategySelection strategies,
                    BooleanSupplier cancelled, java.util.function.Consumer<BatchTaskProgress> progress) throws Exception {
                progress.accept(BatchTaskProgress.stage(BatchTaskPhase.EXECUTING, "执行隔离JUnit"));
                entered.countDown(); release.acquire();
                progress.accept(new BatchTaskProgress(BatchTaskPhase.MEASURING, CoverageStatus.PASSED, 1d, 1d, 1, 1, "进度不能代替执行证据"));
                return compiled(guide);
            }
        });
        panel.loadSources(List.of(source.getVirtualFile()));
        await(() -> button(panel,"开始批量生成").isEnabled()); button(panel,"开始批量生成").doClick();
        await(() -> entered.getCount() == 0 && "运行测试".equals(table(panel).getModel().getValueAt(0, 2)));
        assertFalse(button(panel, "应用指导并运行").isEnabled());
        render("executing-320", 320);
        release.release();
        awaitArchive();
        var field = BatchToolWindowPanel.class.getDeclaredField("session"); field.setAccessible(true);
        session = (BatchSession)field.get(panel);
        assertEquals(BatchStatus.COMPLETED, session.snapshot().status());
        assertEquals(BatchItemStatus.COMPILED, session.snapshot().items().get(0).status());
        assertEquals(CoverageStatus.NOT_RUN, session.snapshot().items().get(0).coverageStatus());
        assertNull(session.snapshot().items().get(0).lineCoverage());
        assertEquals("仅编译通过", table(panel).getModel().getValueAt(0, 2));
        assertEquals("NOT_RUN", table(panel).getModel().getValueAt(0, 5));
    }

    private void awaitArchive() throws Exception {
        var active = BatchToolWindowPanel.class.getDeclaredField("archiving"); active.setAccessible(true);
        await(() -> {
            try { return !active.getBoolean(panel) && button(panel, "打开批次报告").isEnabled()
                    && button(panel, "应用指导并运行").isEnabled(); }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
    }

    public void testSearchAndColumnModeKeepHiddenChecksAndEvidence() throws Exception {
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        session = new BatchSession(targets(3), 1, TestStrategySelection.defaults(), "",
                (target, guide, strategies, cancelled) -> compiled(guide), snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        var table = table(panel);
        table.setValueAt(true, 0, 0);
        var searchField = BatchToolWindowPanel.class.getDeclaredField("search"); searchField.setAccessible(true);
        var search = (JTextField) searchField.get(panel);
        search.setText("f1");
        assertEquals(1, table.getRowCount());
        assertEquals("Sample#f1(int)", table.getModel().getValueAt(0, 1));
        button(panel, "全选当前列表").doClick();
        search.setText("no matches"); assertEquals(0, table.getRowCount());
        search.setText("");
        assertEquals(3, table.getRowCount());
        assertEquals(true, table.getValueAt(0, 0));
        assertEquals(true, table.getValueAt(1, 0));
        assertEquals(false, table.getValueAt(2, 0));
        assertEquals(3, table.getColumnCount());
        button(panel, "显示完整列").doClick();
        assertEquals(10, table.getColumnCount());
        assertEquals(JTable.AUTO_RESIZE_OFF, table.getAutoResizeMode());
        assertEquals("NOT_RUN", table.getModel().getValueAt(0, 5));
        button(panel, "切换精简列表").doClick();
        assertEquals(3, table.getColumnCount());
        assertEquals(true, table.getValueAt(0, 0));
    }

    public void testBatchEmptyStateAndCompletionDoNotExposeUnrelatedActions() throws Exception {
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        assertFalse(button(panel, "开始批量生成").isVisible());
        assertFalse(button(panel, "暂停").isVisible());
        render("empty-320", 320);
        panel.setTargets(targets(2));
        assertTrue(button(panel, "开始批量生成").isVisible());
        var field = BatchToolWindowPanel.class.getDeclaredField("guidancePanel"); field.setAccessible(true);
        var disclosure = (com.casc.unittestagent.ui.component.ReportDisclosurePanel) field.get(panel);
        assertFalse(disclosure.isExpanded());
        session = new BatchSession(targets(2), 1, TestStrategySelection.defaults(), "",
                (target, guide, strategies, cancelled) -> compiled(guide), snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        assertFalse("完成批次不应自动展开重跑表单", disclosure.isExpanded());
        assertFalse(button(panel, "取消").isVisible());
    }

    public void testRetryUsesAllCheckedMethodsEvenWhenSearchHidesThem() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        panel = new BatchToolWindowPanel(getProject(), (target, result) -> {});
        session = new BatchSession(targets(3), 1, TestStrategySelection.defaults(), "initial",
                (target, guide, strategies, cancelled) -> { calls.add(target.id() + ":" + guide); return compiled(guide); }, snapshot -> {});
        panel.attachSession(session); session.start();
        await(() -> session.snapshot().status() == BatchStatus.COMPLETED);
        panel.showSnapshot(session.snapshot()); awaitArchive();
        table(panel).setValueAt(true, 0, 0); table(panel).setValueAt(true, 1, 0);
        var field = BatchToolWindowPanel.class.getDeclaredField("search"); field.setAccessible(true);
        ((JTextField) field.get(panel)).setText("f2");
        assertEquals(1, table(panel).getRowCount());
        guidance(panel).setText("updated"); button(panel, "应用指导并运行").doClick();
        await(() -> calls.size() == 5 && session.snapshot().status() == BatchStatus.COMPLETED);
        assertTrue(calls.contains("job-0:updated")); assertTrue(calls.contains("job-1:updated"));
        assertFalse(calls.contains("job-2:updated"));
    }
    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(10);
        }
        assertTrue("等待状态转换超时", condition.getAsBoolean());
    }
    private GenerationResult compiled(String guide) {
        var result = new GenerationResult(); result.setGenerationGuidance(guide);
        var file = new GeneratedTestFile(); file.setFileName("SampleTest.java"); file.setClassName("SampleTest");
        file.setContent("class SampleTest {}"); result.setGeneratedTestFile(file);
        var validation = ValidationResult.status(ValidationStatus.PASSED); validation.setCodeHash(CodeFingerprint.sha256(file.getContent()));
        result.setValidationResult(validation); return result;
    }
    private List<BatchTarget> targets(int count) {
        var result = new ArrayList<BatchTarget>();
        for (int i = 0; i < count; i++) result.add(new BatchTarget("job-"+i, "/example/Sample.java", "Sample#f"+i+"(int)", "source", "Sample#f"+i+"(int)"));
        return result;
    }
    private void render(String name, int width) throws Exception {
        panel.setSize(width, 700); for (int i = 0; i < 4; i++) layout(panel);
        var image = new java.awt.image.BufferedImage(width, 700, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics(); graphics.setColor(com.intellij.util.ui.UIUtil.getPanelBackground());
        graphics.fillRect(0, 0, width, 700); panel.printAll(graphics); graphics.dispose();
        var directory = java.nio.file.Path.of(System.getProperty("unitmind.test.reportRoot"), "ui-design-quality-1.0.68");
        java.nio.file.Files.createDirectories(directory); javax.imageio.ImageIO.write(image, "png", directory.resolve(name + ".png").toFile());
    }
    private void layout(Container parent) { parent.doLayout(); for (var child : parent.getComponents()) if (child instanceof Container c) layout(c); }
    private JButton button(Container parent, String text) {
        for (var c : parent.getComponents()) { if (c instanceof JButton b && text.equals(b.getText())) return b;
            if (c instanceof Container p) { var result = button(p, text); if (result != null) return result; } } return null;
    }
    private JTable table(Container parent) {
        for (var c : parent.getComponents()) { if (c instanceof JTable t) return t;
            if (c instanceof Container p) { var result = table(p); if (result != null) return result; } } return null;
    }
    private JTextArea guidance(Container parent) {
        for (var c : parent.getComponents()) { if (c instanceof JTextArea a && a.isEditable()) return a;
            if (c instanceof Container p) { var result = guidance(p); if (result != null) return result; } } return null;
    }
}
