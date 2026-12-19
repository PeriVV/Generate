package com.casc.unittestagent.ui.component;

import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.*;
import java.awt.*;
import java.util.HashMap;
import java.util.Map;

/** Progressive disclosure with expansion state retained across live report refreshes. */
public final class ReportDisclosurePanel extends JPanel {
    public static final class State {
        private final Map<String, Boolean> expanded = new HashMap<>();
    }

    private final JButton toggle;
    private final JComponent content;
    private final State state;
    private final String key;

    public ReportDisclosurePanel(String title, JComponent content, boolean expanded) {
        this(title, content, expanded, new State(), title);
    }

    public ReportDisclosurePanel(String title, JComponent content, boolean expanded, State state, String key) {
        super(new BorderLayout(0, JBUI.scale(4)));
        this.content = content; this.state = state; this.key = key;
        setOpaque(false); setMinimumSize(new Dimension(0, 0)); setAlignmentX(LEFT_ALIGNMENT);
        setName("reportDisclosure." + key);
        toggle = new JButton(title);
        toggle.setHorizontalAlignment(SwingConstants.LEFT);
        toggle.setContentAreaFilled(false); toggle.setBorderPainted(false);
        toggle.setMargin(JBUI.insets(2, 0));
        toggle.addActionListener(event -> setExpanded(!isExpanded()));
        add(toggle, BorderLayout.NORTH); add(content, BorderLayout.CENTER);
        setExpanded(state.expanded.getOrDefault(key, expanded));
    }

    public boolean isExpanded() { return content.isVisible(); }
    public void setTitle(String title) { toggle.setText(title); }

    public void setExpanded(boolean expanded) {
        content.setVisible(expanded); state.expanded.put(key, expanded);
        toggle.setIcon(new Icon() {
            @Override public int getIconWidth() { return JBUI.scale(10); }
            @Override public int getIconHeight() { return JBUI.scale(12); }
            @Override public void paintIcon(Component c, Graphics g, int x, int y) {
                var copy = g.create(); copy.setColor(UIUtil.getContextHelpForeground());
                int[] xs = expanded ? new int[]{1, 8, 4} : new int[]{2, 2, 7};
                int[] ys = expanded ? new int[]{3, 3, 8} : new int[]{2, 9, 5};
                for (int i = 0; i < 3; i++) { xs[i] = x + JBUI.scale(xs[i]); ys[i] = y + JBUI.scale(ys[i]); }
                copy.fillPolygon(xs, ys, 3); copy.dispose();
            }
        });
        toggle.getAccessibleContext().setAccessibleDescription(expanded ? "已展开，可收起" : "已收起，可展开");
        revalidate(); repaint();
    }

    @Override public Dimension getMaximumSize() { return new Dimension(Integer.MAX_VALUE, getPreferredSize().height); }

    public static void alignContentLeft(Container parent) {
        if (parent.getLayout() instanceof BoxLayout layout && layout.getAxis() == BoxLayout.Y_AXIS)
            for (var child : parent.getComponents()) if (child instanceof JComponent component) component.setAlignmentX(LEFT_ALIGNMENT);
        for (var child : parent.getComponents()) if (child instanceof Container container) alignContentLeft(container);
    }
}
