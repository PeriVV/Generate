package com.casc.unittestagent.ui.component;

import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JTextArea;
import java.awt.Font;
import java.awt.Dimension;
import java.awt.Rectangle;

/** Shared, theme-aware presentation for the tool window and settings. */
public final class UnitMindUi {
    private UnitMindUi() {}

    public static JTextArea description(String text) {
        var area = new JTextArea(text);
        area.setEditable(false);
        area.setOpaque(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(new JLabel().getFont());
        area.setForeground(UIUtil.getContextHelpForeground());
        area.setBorder(JBUI.Borders.empty());
        return area;
    }

    public static void primary(JButton button) {
        button.setFont(button.getFont().deriveFont(Font.BOLD));
    }

    public static javax.swing.JPanel verticalContent() { return new VerticalContent(); }

    /** Fit the viewport width while letting each section use only its content's height. */
    private static final class VerticalContent extends javax.swing.JPanel implements javax.swing.Scrollable {
        private VerticalContent() { setLayout(new javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)); }
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle r, int orientation, int direction) { return JBUI.scale(16); }
        @Override public int getScrollableBlockIncrement(Rectangle r, int orientation, int direction) { return Math.max(JBUI.scale(16), r.height - JBUI.scale(16)); }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }
}
