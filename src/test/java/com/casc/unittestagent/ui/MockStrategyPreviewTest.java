package com.casc.unittestagent.ui;

import com.casc.unittestagent.generator.MockStrategyPlanner;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.ui.step.MockStrategyStepPanel;
import com.intellij.testFramework.LightPlatformTestCase;

import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import java.awt.Container;
import java.util.concurrent.atomic.AtomicInteger;

public class MockStrategyPreviewTest extends LightPlatformTestCase {
    public void testPreviewFollowsCheckboxWithoutRequestingAModel() {
        var method = new JavaSourceAnalyzer().analyze("""
                class Service {
                    Store store;
                    String get(Long id) { return store.lookup(id).orElse(null); }
                }
                interface Store { java.util.Optional<String> lookup(Long id); }
                """, "get");
        var result = new GenerationResult();
        result.setMethodModel(method);
        result.setScenarios(new TestScenarioPlanner().plan(method, TestStrategySelection.defaults()));
        result.setMockStrategy(new MockStrategyPlanner().plan(method, result.getScenarios()));
        var edited = new AtomicInteger();
        var panel = new MockStrategyStepPanel(result, false, "", ignored -> {}, ignored -> fail("不应请求模型"),
                () -> {}, () -> {}, edited::incrementAndGet);
        var tabs = findTabs(panel);
        assertNotNull(tabs);
        var grid = (JTable) ((JScrollPane) tabs.getComponentAt(0)).getViewport().getView();
        var text = (JTextArea) ((JScrollPane) tabs.getComponentAt(1)).getViewport().getView();
        tabs.setSelectedIndex(1);
        assertFalse(text.isEditable());
        assertTrue(text.getText(), text.getText().contains("store.lookup(id) 应返回 Optional.empty()"));
        assertTrue(text.getText(), text.getText().contains("Optional.of("));
        assertEquals(0, edited.get());
        tabs.setSelectedIndex(0);
        grid.setValueAt(false, 0, 0);
        tabs.setSelectedIndex(1);
        assertEquals(1, edited.get());
        assertTrue(text.getText(), text.getText().contains("未启用"));
        assertFalse(text.getText().contains("Optional.of("));
        assertEquals(0, text.getCaretPosition());
    }

    private JTabbedPane findTabs(Container parent) {
        if (parent instanceof JTabbedPane tabs && tabs.indexOfTab("装配与场景打桩") >= 0) return tabs;
        for (var child : parent.getComponents()) {
            if (child instanceof Container nested) {
                var found = findTabs(nested);
                if (found != null) return found;
            }
        }
        return null;
    }
}
