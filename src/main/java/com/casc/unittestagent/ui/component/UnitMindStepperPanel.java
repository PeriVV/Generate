package com.casc.unittestagent.ui.component;

import com.casc.unittestagent.model.StepStatus;
import com.intellij.ui.components.JBPanel;
import com.intellij.util.ui.JBUI;
import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntConsumer;

/** A single, keyboard-accessible row; long status text never changes the navigation height. */
public class UnitMindStepperPanel extends JBPanel<UnitMindStepperPanel> {
    private final List<JToggleButton> buttons = new ArrayList<>();
    private final String[] steps;
    private final IntConsumer onStepSelected;
    private StepStatus[] statuses;
    private int currentIndex;
    private boolean compact = true;

    public UnitMindStepperPanel(String[] steps, IntConsumer onStepSelected) {
        super(new GridLayout(1, steps.length, JBUI.scale(2), 0));
        this.steps = steps.clone();
        this.onStepSelected = onStepSelected;
        statuses = new StepStatus[steps.length];
        Arrays.fill(statuses, StepStatus.NOT_STARTED);
        setBorder(JBUI.Borders.empty(6, 10));
        var group = new ButtonGroup();
        for (int i = 0; i < steps.length; i++) {
            int index = i;
            var button = new JToggleButton();
            button.setMargin(JBUI.insets(4, 2));
            button.addActionListener(event -> onStepSelected.accept(index));
            bindNavigation(button, KeyEvent.VK_LEFT, -1);
            bindNavigation(button, KeyEvent.VK_RIGHT, 1);
            buttons.add(button);
            group.add(button);
            add(button);
        }
        update(0, statuses);
    }

    public void update(int currentIndex, StepStatus[] statuses) {
        this.currentIndex = currentIndex;
        for (int i = 0; i < this.statuses.length; i++)
            this.statuses[i] = statuses == null || i >= statuses.length || statuses[i] == null
                    ? StepStatus.NOT_STARTED : statuses[i];
        boolean previousData = false;
        for (int i = 0; i < buttons.size(); i++) {
            var button = buttons.get(i);
            var status = this.statuses[i];
            button.setEnabled(i == 0 || status != StepStatus.NOT_STARTED || previousData);
            button.setSelected(i == currentIndex);
            String description = steps[i] + " · " + status.getDisplayText();
            button.setToolTipText(description);
            button.getAccessibleContext().setAccessibleName((i + 1) + ". " + description);
            button.getAccessibleContext().setAccessibleDescription(i == currentIndex ? "当前步骤" : "切换到此步骤");
            previousData |= status == StepStatus.SUCCESS || status == StepStatus.WARNING;
        }
        updateLabels();
        revalidate();
        repaint();
    }

    @Override public void doLayout() {
        boolean narrow = getWidth() < JBUI.scale(680);
        if (compact != narrow) {
            compact = narrow;
            updateLabels();
        }
        super.doLayout();
    }

    private void updateLabels() {
        for (int i = 0; i < buttons.size(); i++) {
            String name = compact ? shortName(steps[i]) : steps[i];
            // The current stage and warnings remain discernible without relying on color.
            String marker = statuses[i] == StepStatus.FAILED || statuses[i] == StepStatus.WARNING ? " !" : "";
            var button = buttons.get(i);
            button.setText((i + 1) + " " + name + marker);
            button.setFont(button.getFont().deriveFont(i == currentIndex ? Font.BOLD : Font.PLAIN));
        }
    }

    private static String shortName(String name) {
        return switch (name) {
            case "静态分析结果" -> "分析";
            case "策略与场景", "测试场景" -> "场景";
            case "Mock策略", "Mock 策略" -> "Mock";
            case "测试代码" -> "代码";
            case "写入测试文件" -> "写入";
            default -> name;
        };
    }

    private void bindNavigation(JToggleButton button, int keyCode, int direction) {
        String key = "unitmind.step." + direction;
        button.getInputMap().put(KeyStroke.getKeyStroke(keyCode, 0), key);
        button.getActionMap().put(key, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent event) {
                int index = buttons.indexOf(button) + direction;
                while (index >= 0 && index < buttons.size()) {
                    var candidate = buttons.get(index);
                    if (candidate.isEnabled()) {
                        candidate.requestFocusInWindow();
                        candidate.doClick();
                        return;
                    }
                    index += direction;
                }
            }
        });
    }
}
