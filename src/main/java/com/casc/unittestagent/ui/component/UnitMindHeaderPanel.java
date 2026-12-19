package com.casc.unittestagent.ui.component;

import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPanel;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;

import javax.swing.JButton;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Font;

/**
 * UnitMind 顶部 Header 区。
 * 紧凑展示工具名、当前方法和源码位置；低频设置与依赖配置放入更多菜单。
 */
public class UnitMindHeaderPanel extends JBPanel<UnitMindHeaderPanel> {
    /** 当前方法标签。 */
    private final JBLabel methodLabel = new JBLabel("当前方法：未选择");
    /** 源码位置标签。 */
    private final JBLabel pathLabel = new JBLabel("源码位置：-");
    private final JButton dependenciesButton = new JButton("配置测试依赖");
    private final JButton analyzeButton = new JButton("重新分析");
    private final JBLabel dependencyStatus = new JBLabel();
    private final JBPanel<?> navigation = new JBPanel<>(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 0));
    private final JBLabel reviewCaption=new JBLabel();

    /**
     * 创建 Header。
     *
     * @param onSettings 设置按钮动作
     * @param onAnalyze 重新分析按钮动作
     */
    public UnitMindHeaderPanel(Runnable onSettings, Runnable onAnalyze) {
        this(onSettings, onAnalyze, () -> {});
    }

    public UnitMindHeaderPanel(Runnable onSettings, Runnable onAnalyze, Runnable onDependencies) {
        super(new BorderLayout());
        setBorder(JBUI.Borders.empty(6, 10));
        setBackground(UIUtil.getPanelBackground());

        JBPanel<?> titlePanel = new JBPanel<>(new BorderLayout());
        JBPanel<?> titleTexts = new JBPanel<>(new BorderLayout());
        JBLabel title = new JBLabel("UnitMind");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 14f));
        titleTexts.add(title, BorderLayout.CENTER);

        JBPanel<?> actions = new JBPanel<>(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        JButton settingsButton = new JButton("设置");
        settingsButton.addActionListener(event -> onSettings.run());
        analyzeButton.addActionListener(event -> onAnalyze.run());
        dependenciesButton.addActionListener(event -> onDependencies.run());
        actions.add(analyzeButton);
        var extraActions = new JBPanel<>(); extraActions.setVisible(false);
        extraActions.add(settingsButton); extraActions.add(dependenciesButton);
        actions.add(new ReportActionsButton("更多", extraActions)); actions.add(extraActions);
        titlePanel.add(titleTexts, BorderLayout.CENTER);
        titlePanel.add(actions, BorderLayout.EAST);

        JBPanel<?> contextPanel = new JBPanel<>(new BorderLayout(0, 2));
        contextPanel.setBorder(JBUI.Borders.emptyTop(4));
        contextPanel.add(methodLabel, BorderLayout.NORTH);
        contextPanel.add(pathLabel, BorderLayout.CENTER);
        dependenciesButton.setToolTipText("为当前 Java 文件所属模块配置 JUnit / Mockito 测试依赖");
        dependencyStatus.setForeground(UIUtil.getContextHelpForeground());
        dependencyStatus.setVisible(false);
        pathLabel.setForeground(UIUtil.getContextHelpForeground());
        contextPanel.add(dependencyStatus, BorderLayout.SOUTH);

        var top = new JBPanel<>(new BorderLayout(0, 4));
        navigation.setVisible(false); top.add(navigation, BorderLayout.NORTH); top.add(titlePanel, BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);
        add(contextPanel, BorderLayout.SOUTH);
    }

    public void setDependenciesEnabled(boolean enabled) { dependenciesButton.setEnabled(enabled); }
    public void setAnalyzeEnabled(boolean enabled) { analyzeButton.setEnabled(enabled); }
    public void setAnalyzeVisible(boolean visible) { analyzeButton.setVisible(visible); }
    public void setWorkspaceNavigation(String batchLabel, Runnable onBatch, Runnable onSingle) {
        navigation.removeAll();
        JButton batch = new JButton(batchLabel); batch.addActionListener(e -> onBatch.run()); navigation.add(batch);
        if (onSingle != null) { JButton single = new JButton("单方法"); single.addActionListener(e -> onSingle.run()); navigation.add(single); }
        navigation.add(reviewCaption);
        navigation.setVisible(true); revalidate(); repaint();
    }
    public void setReviewCaption(String text) {
        // Revision hashes belong in the tooltip, leaving room for the method name and navigation.
        reviewCaption.setText("审阅草稿");
        reviewCaption.setForeground(UIUtil.getContextHelpForeground());
        reviewCaption.setToolTipText(text);
    }
    public void setDependencyStatus(String text) {
        dependencyStatus.setText(text == null ? "" : text); dependencyStatus.setToolTipText(text);
        dependencyStatus.setVisible(text != null && !text.isBlank()); revalidate(); repaint();
    }

    /**
     * 更新当前方法与源码位置。
     *
     * @param methodText 当前方法文本
     * @param pathText 源码路径文本
     */
    public void updateContext(String methodText, String pathText) {
        methodLabel.setText(methodText == null || methodText.isBlank() ? "未选择方法" : methodText);
        methodLabel.setFont(methodLabel.getFont().deriveFont(Font.BOLD));
        methodLabel.setToolTipText(methodText);
        String path = pathText == null ? "" : pathText.replace('\\', '/');
        int last = path.lastIndexOf('/'); int parent = last < 0 ? -1 : path.lastIndexOf('/', last - 1);
        pathLabel.setText(path.isBlank() ? "-" : path.substring(parent + 1));
        pathLabel.setToolTipText(pathText);
    }
}
