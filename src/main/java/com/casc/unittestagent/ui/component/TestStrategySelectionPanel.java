package com.casc.unittestagent.ui.component;

import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import javax.swing.*;
import java.awt.*;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.function.Consumer;

/** Choices are applied as one edit; opening or ticking controls never triggers generation. */
public final class TestStrategySelectionPanel extends JPanel {
    private TestStrategySelection applied;
    private ReportDisclosurePanel disclosure;
    public TestStrategySelectionPanel(TestStrategySelection selected, Consumer<TestStrategySelection> onApply) {
        this(selected, onApply, "应用并重规划", "更改策略将重新规划场景，并使旧测试失效。");
    }
    public TestStrategySelectionPanel(TestStrategySelection selected, Consumer<TestStrategySelection> onApply,
                                      String applyText, String explanation) {
        super(new BorderLayout()); setOpaque(false);
        applied = selected;
        var content = new JPanel(new BorderLayout(0, 4)); content.setOpaque(false);
        var choices = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 6, 2)); choices.setOpaque(false);
        var boxes = new EnumMap<TestStrategy, JCheckBox>(TestStrategy.class);
        for (var strategy : TestStrategy.values()) {
            var box = new JCheckBox(strategy.getLabel(), selected.includes(strategy)); box.setOpaque(false);
            box.setName(strategy.name()); box.setToolTipText(strategy.getDescription()); boxes.put(strategy, box); choices.add(box);
        }
        var actions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 6, 2)); actions.setOpaque(false);
        var apply = new JButton(applyText); var defaults = new JButton("推荐组合");
        var hint = new JLabel(explanation);
        apply.addActionListener(event -> {
            var enabled = EnumSet.noneOf(TestStrategy.class); boxes.forEach((strategy, box) -> { if (box.isSelected()) enabled.add(strategy); });
            if (enabled.isEmpty()) { hint.setText("至少选择一种策略。"); return; }
            hint.setText(explanation);
            var selection = new TestStrategySelection(enabled);
            if (!selection.equals(applied)) {
                onApply.accept(selection); applied = selection;
                disclosure.setTitle("生成前测试策略（" + applied.strategies().size() + " 项）");
            }
        });
        defaults.addActionListener(event -> boxes.forEach((strategy, box) -> box.setSelected(TestStrategySelection.defaults().includes(strategy))));
        actions.add(apply); actions.add(defaults);
        var bottom = new JPanel(new BorderLayout()); bottom.setOpaque(false); bottom.add(actions, BorderLayout.NORTH); bottom.add(hint, BorderLayout.SOUTH);
        content.add(choices, BorderLayout.NORTH); content.add(bottom, BorderLayout.SOUTH);
        disclosure = new ReportDisclosurePanel("生成前测试策略（" + selected.strategies().size() + " 项）", content, false);
        add(disclosure, BorderLayout.CENTER);
    }
}
