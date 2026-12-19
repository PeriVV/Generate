package com.casc.unittestagent.ui;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.ui.component.*;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.json.JSONObject;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** User interactions that can silently corrupt localization: row sorting, filtering and stale documents. */
public class ReportDetailsInteractionTest extends LightJavaCodeInsightFixtureTestCase {
    public void testAllGapsRemainAccessibleAndSortedSelectionTargetsTheRightGap() {
        var selected = new AtomicReference<List<CoverageGap>>();
        var gaps = gaps(80);
        var panel = new CoverageGapPanel(gaps, ReportNavigation.NONE, true, "", selected::set);
        var table = component(panel, JTable.class);
        assertEquals(80, table.getRowCount());
        assertEquals(1, table.getValueAt(0, 0));
        table.getRowSorter().setSortKeys(List.of(new RowSorter.SortKey(0, SortOrder.DESCENDING)));
        table.setRowSelectionInterval(0, 0);
        assertTrue(text(panel), text(panel).contains("source80"));
        button(panel, "针对所选缺口补测").doClick();
        assertEquals(80, selected.get().get(0).getLineNumber());
        component(panel, JTextField.class).setText("source7");
        assertEquals(11, table.getRowCount());
        table.setRowSelectionInterval(0, 1);
        button(panel, "针对所选缺口补测").doClick();
        assertEquals(79, selected.get().get(0).getLineNumber());
        assertEquals(78, selected.get().get(1).getLineNumber());
        component(panel, JTextField.class).setText("[");
        assertEquals(0, table.getRowCount()); // literal search, not an invalid regular expression
    }

    public void testGapKindsAndUnknownBranchDirectionStayDistinct() {
        var line = gap(4);
        var allMissed = gap(4); allMissed.setKind(CoverageGap.Kind.BRANCH);
        allMissed.setMissedCount(2); allMissed.setTotalCount(2);
        var oneMissed = gap(6); oneMissed.setKind(CoverageGap.Kind.BRANCH);
        oneMissed.setMissedCount(1); oneMissed.setTotalCount(2); oneMissed.setPredicate("value == null");
        var panel = new CoverageGapPanel(List.of(line, allMissed, oneMissed), ReportNavigation.NONE, true, "", null);
        var table = component(panel, JTable.class);
        assertEquals("未执行行", table.getValueAt(0, 1));
        assertEquals("—", table.getValueAt(0, 2));
        assertTrue(text(panel).contains("这行的任何指令被执行"));
        component(panel, JComboBox.class).setSelectedIndex(2);
        assertEquals(2, table.getRowCount());
        assertEquals(4, table.getValueAt(0, 0));
        assertEquals("未覆盖分支", table.getValueAt(0, 1));
        assertEquals("2/2", table.getValueAt(0, 2));
        table.setRowSelectionInterval(1, 1);
        assertEquals("1/2", table.getValueAt(1, 2));
        assertTrue(text(panel).contains("本次有 1/2 个分支未走到"));
        assertTrue(text(panel).contains("未知，需结合条件和运行证据确认"));
        assertTrue(text(panel).contains("未执行 1 行 · 2 处有未覆盖分支"));
    }

    public void testSourceChangePreventsTargetedGenerationAndNavigationFromOldLineNumbers() throws Exception {
        var path = java.nio.file.Files.createTempFile("unitmind-report-source-", ".java");
        java.nio.file.Files.writeString(path, "class Sample {\n int value() { return 1; }\n}\n");
        var file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        try {
        var document = FileDocumentManager.getInstance().getDocument(file);
        String hash = com.casc.unittestagent.util.CodeFingerprint.sha256(document.getText());
        var nav = new ReportNavigation(getProject(), file.getPath(), "Sample", "Sample#value()", "SampleTest", ignored -> { });
        assertTrue("source fingerprint", nav.sourceMatches(hash)); assertTrue("source navigation", nav.openSource(2));
        var invoked = new java.util.concurrent.atomic.AtomicBoolean();
        var panel = new CoverageGapPanel(List.of(gap(2)), nav, true, hash, ignored -> invoked.set(true));
        WriteCommandAction.runWriteCommandAction(getProject(), () -> document.insertString(0, "// changed\n"));
        assertFalse(nav.sourceMatches(hash));
        button(panel, "针对所选缺口补测").doClick();
        assertFalse(invoked.get()); assertTrue(text(panel).contains("结果已失效"));
        var stale = new CoverageGapPanel(List.of(gap(2)), nav, false, hash, ignored -> invoked.set(true));
        assertFalse(button(stale, "定位源码").isEnabled());
        assertFalse(button(stale, "针对所选缺口补测").isEnabled());
        } finally {
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(getProject()).closeFile(file);
            FileDocumentManager.getInstance().reloadFromDisk(FileDocumentManager.getInstance().getDocument(file));
            java.nio.file.Files.deleteIfExists(path);
        }
    }

    public void testFrameNavigationUsesQualifiedClassIdentityAndSupportsUnsavedPreview() {
        var line = new java.util.concurrent.atomic.AtomicInteger();
        var nav = new ReportNavigation(getProject(), "", "sample.Service", "run()", "sample.ServiceTest", line::set);
        assertTrue(nav.openFrame("at plugin/module/sample.ServiceTest$Nested.run(ServiceTest.java:42)"));
        assertEquals(42, line.get());
        assertFalse(nav.openFrame("at other.ServiceTest.run(ServiceTest.java:55)"));
        assertEquals(42, line.get());
        assertNull(ReportNavigation.parseFrame("at sample.Service.run(Unknown Source)"));
    }

    public void testExportRetainsAllRowsChineseQuotesAndBranchEvidence() {
        var gaps = gaps(80); gaps.get(0).setSource("return \"中文,a\";"); gaps.get(0).setContext("line1\nline2");
        gaps.get(0).setPredicate("x > 1"); gaps.get(0).setPathConstraints(List.of("x != null"));
        var nav = new ReportNavigation(null, "/src/中文.java", "Sample", "Sample#value()", "", null);
        var exported = new JSONObject(CoverageGapPanel.json(gaps, nav, false, "snapshot"));
        assertEquals(80, exported.getJSONArray("gaps").length()); assertFalse(exported.getBoolean("current"));
        assertEquals("snapshot", exported.getString("sourceHash"));
        assertEquals("x != null", exported.getJSONArray("gaps").getJSONObject(0).getJSONArray("pathConstraints").getString(0));
        String csv = CoverageGapPanel.csv(gaps, nav);
        assertTrue(csv.contains("\"return \"\"中文,a\"\";\"")); assertTrue(csv.contains("\"line1\nline2\"")); assertTrue(csv.contains("source79"));
        gaps.get(0).setSource("=HYPERLINK(\"example\")");
        assertTrue(CoverageGapPanel.csv(gaps, nav).contains("\"'=HYPERLINK"));
    }

    public void testAllFailuresCanBeFilteredAndEachShowsFactsExpectedActualAndActions() {
        var execution = new TestExecutionSummary();
        for (int i = 0; i < 25; i++) execution.getDiagnostics().add(failure("test" + i));
        var panel = new RuntimeDiagnosticPanel(execution, ReportNavigation.NONE);
        var table = component(panel, JTable.class); assertEquals(25, table.getRowCount());
        component(panel, JTextField.class).setText("test24"); assertEquals(1, table.getRowCount());
        String visible = text(panel);
        for (String expected : List.of("test24", "发生阶段：测试方法", "断言期望：3", "实际结果：2", "测试触发位置", "业务代码位置", "下一步"))
            assertTrue(visible, visible.contains(expected));
        assertFalse(visible, visible.contains("ASSERTION_VALUE_MISMATCH"));
    }

    public void testSharedContextShowsPrimaryCauseEvenWhenSecondaryFailureArrivesFirst() {
        var primary = failure("initial"); primary.setSharedContextFailure(true); primary.setContextKey("context1");
        primary.setRootCauseType("java.lang.ClassNotFoundException"); primary.setRootCauseMessage("missing.Driver");
        var secondary = failure("later"); secondary.setSharedContextFailure(true); secondary.setContextKey("context1"); secondary.setContextFailureSecondary(true);
        var unrelated = failure("independent");
        var groups = RuntimeDiagnosticPanel.group(List.of(secondary, primary, unrelated));
        assertEquals(2, groups.size());
        String detail = RuntimeDiagnosticPanel.detailText(groups.get(0));
        assertTrue(detail.startsWith("失败测试：SampleTest#initial()"));
        assertTrue(detail.contains("missing.Driver")); assertTrue(detail.contains("later"));
        assertEquals(1, groups.get(1).size());
    }

    public void testMultipleFirstFailuresInSameContextAreNotSilentlyConflated() {
        var first = failure("first"); first.setSharedContextFailure(true); first.setContextKey("same");
        var other = failure("other"); other.setSharedContextFailure(true); other.setContextKey("same");
        var secondary = failure("secondary"); secondary.setSharedContextFailure(true); secondary.setContextKey("same");
        secondary.setContextFailureSecondary(true); secondary.setPrimaryFailureTestId(other.getTestId());
        var groups = RuntimeDiagnosticPanel.group(List.of(first, other, secondary));
        assertEquals(2, groups.size()); assertEquals(1, groups.get(0).size()); assertEquals(2, groups.get(1).size());
        assertTrue(RuntimeDiagnosticPanel.detailText(groups.get(1)).startsWith("失败测试：SampleTest#other()"));
    }

    public void testDisclosureStateSurvivesLiveReportReplacement() {
        var report = measuredReport(); var state = new ReportDisclosurePanel.State();
        var panel = new CoverageReportPanel(report, ReportNavigation.NONE, null, state);
        var history = disclosure(panel, "coverage.execution"); var context = disclosure(panel, "coverage.context");
        assertFalse(history.isExpanded()); assertFalse(context.isExpanded());
        history.setExpanded(true); context.setExpanded(true);
        var replacement = new CoverageReportPanel(report.snapshotForDisplay(), ReportNavigation.NONE, null, state);
        assertTrue(disclosure(replacement, "coverage.execution").isExpanded());
        assertTrue(disclosure(replacement, "coverage.context").isExpanded());
    }

    public void testSingleFailureKeepsSummaryVisibleAndRawEvidenceAvailableOnDemand() {
        var execution = new TestExecutionSummary(); var d = failure("value"); d.setFailureDetails("RAW-FAILURE-EVIDENCE");
        execution.getDiagnostics().add(d);
        var panel = new RuntimeDiagnosticPanel(execution, ReportNavigation.NONE);
        assertFalse(visible(component(panel, JTable.class)));
        assertTrue(visibleText(panel).contains("期望：3 · 实际：2"));
        assertFalse(visibleText(panel).contains("运行事实"));
        var details = disclosure(panel, "runtime.details"); assertFalse(details.isExpanded());
        details.setExpanded(true); assertTrue(visibleText(panel).contains("运行事实"));
        button(panel, "查看完整运行异常").doClick();
        assertTrue(visibleText(panel).contains("RAW-FAILURE-EVIDENCE"));
    }

    public void testOverflowMenuPreservesCallbacksAndCurrentDisabledState() {
        var calls = new java.util.concurrent.atomic.AtomicInteger(); var actions = new JPanel();
        var source = new JButton("操作"); source.addActionListener(event -> calls.incrementAndGet()); actions.add(source);
        var more = new ReportActionsButton("更多", actions);
        ((JMenuItem)more.menu().getComponent(0)).doClick(); assertEquals(1, calls.get());
        source.setEnabled(false); var disabled = (JMenuItem)more.menu().getComponent(0);
        assertFalse(disabled.isEnabled()); disabled.doClick(); assertEquals(1, calls.get());
    }

    public void testEmptyGapReportDoesNotReserveTableOrActionSpace() {
        var panel = new CoverageGapPanel(List.of(), ReportNavigation.NONE, true, "", null);
        assertTrue(visibleText(panel).contains("无缺口")); assertFalse(visible(component(panel, JTable.class)));
        assertFalse(visible(button(panel, "定位源码")));
    }

    public void testCompactHeaderRetainsDependencyControlsAndFullPathTooltip() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var header = new UnitMindHeaderPanel(() -> {}, () -> {}, calls::incrementAndGet);
        header.updateContext("OrderService#save(Order)", "/very/long/workspace/src/service/OrderService.java");
        render(header, "header", 420, 140);
        assertTrue(visibleText(header).contains("service/OrderService.java"));
        assertFalse(visibleText(header).contains("/very/long/workspace"));
        assertTrue(header.getPreferredSize().height < 110);
        header.setDependenciesEnabled(false);
        var more = component(header, ReportActionsButton.class);
        var item = (JMenuItem)more.menu().getComponent(1); assertEquals("配置测试依赖", item.getText()); assertFalse(item.isEnabled());
        header.setDependenciesEnabled(true); ((JMenuItem)more.menu().getComponent(1)).doClick(); assertEquals(1, calls.get());
    }

    public void testNarrowReportActionsWrapAndRenderWithoutClipping() throws Exception {
        var panel = new CoverageGapPanel(gaps(80), ReportNavigation.NONE, true, "", ignored -> { });
        render(panel, "coverage-gaps", 420, 540);
        var actions = button(panel, "针对所选缺口补测").getParent();
        for (var child : actions.getComponents()) {
            assertTrue("action outside width: " + child.getBounds(), child.getX() >= 0 && child.getX() + child.getWidth() <= actions.getWidth());
            assertTrue("action outside height: " + child.getBounds(), child.getY() + child.getHeight() <= actions.getHeight());
        }
        var execution = new TestExecutionSummary(); execution.getDiagnostics().add(failure("shouldReturnTheLargerValue"));
        render(new RuntimeDiagnosticPanel(execution, ReportNavigation.NONE), "runtime-diagnostic", 420, 820);
        render(new CoverageReportPanel(measuredReport()), "coverage-overview", 420, 900);
        render(new CoverageReportPanel(measuredReport()), "coverage-narrow", 320, 900);
    }

    private CoverageReport measuredReport() {
        var report = CoverageReport.status(CoverageStatus.BELOW_THRESHOLD);
        var snapshot = report.getGenerated(); snapshot.setAvailable(true); snapshot.setLine(new CoverageMetric(3, 1)); snapshot.setBranch(new CoverageMetric(1, 1));
        snapshot.getExecution().setFound(4); snapshot.getExecution().setSucceeded(4); snapshot.getExecution().setExitCode(0);
        report.setGaps(gaps(8)); return report;
    }
    private ReportDisclosurePanel disclosure(Container parent, String key) {
        for (var child : parent.getComponents()) {
            if (child instanceof ReportDisclosurePanel d && ("reportDisclosure." + key).equals(d.getName())) return d;
            if (child instanceof Container c) { var found = disclosure(c, key); if (found != null) return found; }
        }
        return null;
    }
    private boolean visible(Component component) {
        for (Component current = component; current != null; current = current.getParent()) if (!current.isVisible()) return false;
        return component != null;
    }
    private String visibleText(Container parent) {
        var text = new StringBuilder();
        for (var child : parent.getComponents()) if (child.isVisible()) {
            if (child instanceof JTextArea area) text.append(area.getText()).append('\n');
            if (child instanceof JLabel label) text.append(label.getText()).append('\n');
            if (child instanceof Container c) text.append(visibleText(c));
        }
        return text.toString();
    }

    private void render(JComponent panel, String name, int width, int height) throws Exception {
        panel.setSize(width, height);
        for (int i = 0; i < 4; i++) layout(panel);
        height = Math.min(height, panel.getPreferredSize().height);
        panel.setSize(width, height);
        for (int i = 0; i < 3; i++) layout(panel);
        var image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics(); graphics.setColor(com.intellij.util.ui.UIUtil.getPanelBackground());
        graphics.fillRect(0, 0, width, height); panel.printAll(graphics); graphics.dispose();
        var directory = java.nio.file.Path.of(System.getProperty("unitmind.test.reportRoot", "build/reports/unitmind"), "ui-compact-1.0.57");
        try {
            java.nio.file.Files.createDirectories(directory); javax.imageio.ImageIO.write(image, "png", directory.resolve(name + ".png").toFile());
        } finally { releaseNativePainters(panel); }
    }
    private void releaseNativePainters(Container parent) {
        // Aqua starts a shimmer timer even when an off-screen determinate bar is merely printed.
        for (var child : parent.getComponents()) {
            if (child instanceof JProgressBar bar) { bar.setIndeterminate(false); bar.setUI(new javax.swing.plaf.basic.BasicProgressBarUI()); }
            if (child instanceof Container container) releaseNativePainters(container);
        }
    }
    private void layout(Container container) { container.doLayout(); for (Component child : container.getComponents()) if (child instanceof Container c) layout(c); }

    private List<CoverageGap> gaps(int count) { var result = new ArrayList<CoverageGap>(); for (int i = count; i >= 1; i--) result.add(gap(i)); return result; }
    private CoverageGap gap(int line) { var gap = new CoverageGap(); gap.setLineNumber(line); gap.setSource("source" + line); gap.setContext("context source" + line); gap.setMissedCount(1); gap.setTotalCount(1); return gap; }
    private RuntimeDiagnostic failure(String name) {
        var d = new RuntimeDiagnostic(); d.setTestId("SampleTest#" + name + "()"); d.setCategory("ASSERTION_VALUE_MISMATCH");
        d.setExceptionType("AssertionFailedError"); d.setMessage("expected: 3 but was: 2"); d.setExpectedValue("3"); d.setActualValue("2");
        d.setFailurePhase(RuntimeFailurePhase.TEST_BODY); d.setTestFrame("at SampleTest.test(SampleTest.java:10)");
        d.setProductionFrame("at Sample.value(Sample.java:5)"); return d;
    }
    private JButton button(Container parent, String title) {
        for (Component child : parent.getComponents()) {
            if (child instanceof JButton b && b.getText().equals(title)) return b;
            if (child instanceof Container c) { var found = button(c, title); if (found != null) return found; }
        }
        return null;
    }
    private <T> T component(Container parent, Class<T> type) {
        for (Component child : parent.getComponents()) {
            if (type.isInstance(child)) return type.cast(child);
            if (child instanceof Container c) { var found = component(c, type); if (found != null) return found; }
        }
        return null;
    }
    private String text(Container parent) {
        var text = new StringBuilder();
        for (Component child : parent.getComponents()) {
            if (child instanceof JTextArea area) text.append(area.getText()).append('\n');
            if (child instanceof JLabel label) text.append(label.getText()).append('\n');
            if (child instanceof Container c) text.append(text(c));
        }
        return text.toString();
    }
}
