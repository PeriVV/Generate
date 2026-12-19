package com.casc.unittestagent.ui;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.ui.component.TestStrategySelectionPanel;
import com.casc.unittestagent.ui.step.ScenarioStepPanel;
import com.intellij.testFramework.LightPlatformTestCase;
import javax.swing.*;
import java.awt.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

public class TestStrategySelectionPanelTest extends LightPlatformTestCase {
    public void testChangesAreAppliedOnceAndEmptySelectionIsRejected() {
        var applied = new AtomicReference<TestStrategySelection>();
        var panel = new TestStrategySelectionPanel(TestStrategySelection.defaults(), applied::set);
        for (var strategy : TestStrategy.values()) box(panel, strategy.name()).setSelected(false);
        button(panel, "应用并重规划").doClick(); assertNull(applied.get());
        box(panel, TestStrategy.BRANCH_COVERAGE.name()).setSelected(true); assertNull(applied.get());
        button(panel, "应用并重规划").doClick();
        assertEquals(Set.of(TestStrategy.BRANCH_COVERAGE), applied.get().strategies());
        button(panel, "推荐组合").doClick(); button(panel, "应用并重规划").doClick();
        assertEquals(TestStrategySelection.defaults(), applied.get());
    }

    public void testUserDisabledScenarioSurvivesPageReconstructionAndInputsStayEditable() {
        var result = new GenerationResult();
        result.setMethodModel(new JavaSourceAnalyzer().analyze("class S {static int f(int x){if(x<1)throw new IllegalArgumentException();return x;}}", "f"));
        result.setTestStrategies(new TestStrategySelection(Set.of(TestStrategy.BOUNDARY_VALUE)));
        result.setScenarios(new TestScenarioPlanner().plan(result.getMethodModel(), result.getTestStrategies()));
        var scenario = result.getScenarios().stream().filter(s -> !s.getInputValues().isEmpty()).findFirst().orElseThrow(); scenario.setEnabled(false);
        var panel = new ScenarioStepPanel(result, () -> {}, () -> {}); var table = table(panel);
        int row = result.getScenarios().indexOf(scenario); assertEquals(false, table.getValueAt(row, 0));
        assertFalse(table.isCellEditable(row, 6)); assertTrue(table.getValueAt(row, 6).toString().contains("边界值"));
        table.getModel().setValueAt("x=2", row, 3); assertEquals("2", scenario.getInputValues().get("x"));
        table.getModel().setValueAt("x > 3", row, 3); assertTrue(scenario.getInputValues().isEmpty());
        var rebuilt = new ScenarioStepPanel(result, () -> {}, () -> {}); assertEquals(false, table(rebuilt).getValueAt(row, 0));
    }

    public void testStrategyChooserFitsNarrowToolWindowAndRenders() throws Exception {
        for (int width : new int[]{320, 420}) {
            var panel = new TestStrategySelectionPanel(TestStrategySelection.defaults(), selection -> {});
            var disclosure = (com.casc.unittestagent.ui.component.ReportDisclosurePanel)panel.getComponent(0);
            render(panel, "collapsed-" + width, width);
            int collapsed = panel.getPreferredSize().height;
            disclosure.setExpanded(true); render(panel, "expanded-" + width, width);
            assertTrue(collapsed < panel.getPreferredSize().height);
            for (var strategy : TestStrategy.values()) {
                var choice = box(panel, strategy.name());
                assertTrue(choice.getText(), choice.getX() >= 0 && choice.getX() + choice.getWidth() <= choice.getParent().getWidth());
            }
        }
    }
    private void render(JComponent panel, String name, int width) throws Exception {
        panel.setSize(width, 240); for (int i = 0; i < 4; i++) layout(panel);
        int height = panel.getPreferredSize().height; panel.setSize(width, height); layout(panel);
        var image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics(); graphics.setColor(com.intellij.util.ui.UIUtil.getPanelBackground());
        graphics.fillRect(0, 0, width, height); panel.printAll(graphics); graphics.dispose();
        var directory = java.nio.file.Path.of(System.getProperty("unitmind.test.reportRoot"), "ui-strategies-1.0.58");
        java.nio.file.Files.createDirectories(directory); javax.imageio.ImageIO.write(image, "png", directory.resolve(name + ".png").toFile());
    }
    private void layout(Container parent) { parent.doLayout(); for (var child : parent.getComponents()) if (child instanceof Container c) layout(c); }

    private JCheckBox box(Container parent, String name) {
        for (var c : parent.getComponents()) { if (c instanceof JCheckBox b && name.equals(b.getName())) return b;
            if (c instanceof Container p) { var b = box(p, name); if (b != null) return b; } } return null;
    }
    private JButton button(Container parent, String text) {
        for (var c : parent.getComponents()) { if (c instanceof JButton b && text.equals(b.getText())) return b;
            if (c instanceof Container p) { var b = button(p, text); if (b != null) return b; } } return null;
    }
    private JTable table(Container parent) {
        for (var c : parent.getComponents()) { if (c instanceof JTable t) return t;
            if (c instanceof Container p) { var t = table(p); if (t != null) return t; } } return null;
    }
}
