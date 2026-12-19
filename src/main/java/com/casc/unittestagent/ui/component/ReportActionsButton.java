package com.casc.unittestagent.ui.component;

import javax.swing.*;
import java.awt.*;
import com.intellij.util.ui.JBUI;

/** A native overflow menu backed by the original actions and their current enabled states. */
public final class ReportActionsButton extends JButton {
    private final Container actions;

    public ReportActionsButton(String title, Container actions) {
        super(title);
        this.actions = actions;
        setBorder(JBUI.Borders.empty(2, 4)); setBorderPainted(false); setContentAreaFilled(false);
        setToolTipText("更多操作"); getAccessibleContext().setAccessibleDescription("打开更多操作菜单");
        addActionListener(event -> menu().show(this, 0, getHeight()));
    }

    public JPopupMenu menu() {
        var menu = new JPopupMenu();
        for (var component : actions.getComponents()) {
            if (!(component instanceof JButton button)) continue;
            var item = new JMenuItem(button.getText());
            item.setEnabled(button.isEnabled()); item.setToolTipText(button.getToolTipText());
            item.addActionListener(event -> button.doClick());
            menu.add(item);
        }
        return menu;
    }
}
