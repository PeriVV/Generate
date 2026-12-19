package com.casc.unittestagent.ui.step;

import com.casc.unittestagent.generator.MockSetupPreview;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MockStrategy;
import com.casc.unittestagent.model.MockStrategyItem;
import com.casc.unittestagent.model.ClassGenerationResult;
import com.casc.unittestagent.model.MethodGenerationItem;
import com.casc.unittestagent.ui.component.UnitMindSectionPanel;
import com.casc.unittestagent.ui.component.UnitMindUi;
import com.casc.unittestagent.ui.component.UnitMindWrapLayout;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.components.JBPanel;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.ScrollPaneConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.function.Consumer;

/**
 * Mock 策略步骤面板。
 * 收集 Mock 需求，并展示静态策略和按需求生成的候选策略。
 */
public class MockStrategyStepPanel extends JBPanel<MockStrategyStepPanel> {
    /** 策略项被编辑后的通知，用于让上层失效旧的测试代码。 */
    private final Runnable onEdited;

    /**
     * 创建 Mock 策略页。
     *
     * @param result 生成结果
     * @param llmRunning 是否正在调用大模型生成 Mock 策略
     * @param requirementsDraft 当前需求草稿
     * @param onRequirementsEdited 保存需求草稿
     * @param onGenerateLlmMockStrategy 按用户需求生成候选策略
     * @param onUseStaticMockStrategy 选择静态 Mock 策略
     * @param onUseLlmMockStrategy 选择大模型候选 Mock 策略
     * @param onEdited 策略项编辑动作，策略变化后旧测试代码不再有效
     */
    public MockStrategyStepPanel(GenerationResult result,
                                 boolean llmRunning,
                                 String requirementsDraft,
                                 Consumer<String> onRequirementsEdited,
                                 Consumer<String> onGenerateLlmMockStrategy,
                                 Runnable onUseStaticMockStrategy,
                                 Runnable onUseLlmMockStrategy,
                                 Runnable onEdited) {
        super(new BorderLayout());
        setBorder(JBUI.Borders.empty(10));
        this.onEdited = onEdited;
        if (result instanceof ClassGenerationResult) {
            add(new JLabel("整类模式会按方法使用以下静态策略，并在聚合时去重共享字段 Mock。"), BorderLayout.NORTH);
            add(new UnitMindSectionPanel("整类 Mock 策略", table(classModel((ClassGenerationResult) result))), BorderLayout.CENTER);
            return;
        }
        MockStrategy candidate = result == null ? null : result.getLlmMockStrategy();
        add(requirementsPanel(result, llmRunning, requirementsDraft, onRequirementsEdited, onGenerateLlmMockStrategy,
                onUseStaticMockStrategy, onUseLlmMockStrategy), BorderLayout.NORTH);

        JPanel body = new JPanel(new GridLayout(0, 1, 0, 8));
        var tabs = new JTabbedPane();
        var dependencies = table(model(result == null ? null : result.getMockStrategy(), !llmRunning));
        tabs.addTab("依赖与策略", dependencies);
        var preview = UnitMindUi.description("");
        preview.setEditable(false);
        tabs.addTab("装配与场景打桩", new JScrollPane(preview));
        tabs.addChangeListener(event -> {
            if (tabs.getSelectedIndex() != 1) return;
            if (dependencies.getViewport().getView() instanceof JBTable grid && grid.isEditing())
                grid.getCellEditor().stopCellEditing();
            preview.setText(MockSetupPreview.describe(result));
            preview.setCaretPosition(0);
        });
        body.add(new UnitMindSectionPanel("静态分析 Mock 策略", tabs));
        JPanel candidateBody = new JPanel(new BorderLayout(0, 4));
        candidateBody.add(table(candidate == null ? emptyLlmModel(llmRunning) : model(candidate, !llmRunning)), BorderLayout.CENTER);
        if (candidate != null && !candidate.getPlanningWarnings().isEmpty()) {
            JTextArea warnings = UnitMindUi.description(String.join("\n", candidate.getPlanningWarnings()));
            warnings.setRows(2);
            candidateBody.add(new JScrollPane(warnings), BorderLayout.SOUTH);
        }
        body.add(new UnitMindSectionPanel("大模型候选 Mock 策略", candidateBody));
        add(body, BorderLayout.CENTER);
    }

    private DefaultTableModel classModel(ClassGenerationResult result) {
        DefaultTableModel model = new DefaultTableModel(new String[]{"方法签名", "生成", "依赖类型", "对象/类名", "方法", "Mockito策略", "备注"}, 0) {
            @Override public Class<?> getColumnClass(int columnIndex) { return columnIndex == 1 ? Boolean.class : String.class; }
            @Override public boolean isCellEditable(int row, int column) { return false; }
        };
        for (MethodGenerationItem method : result.getMethodItems()) {
            MockStrategy strategy = method.getResult() == null ? null : method.getResult().getMockStrategy();
            if (strategy == null || strategy.getStrategyItems().isEmpty()) {
                model.addRow(new Object[]{method.getSignature(), false, "未识别", "-", "-", "不处理", "当前方法无字段依赖"});
                continue;
            }
            for (MockStrategyItem item : strategy.getStrategyItems()) {
                model.addRow(new Object[]{method.getSignature(), item.isGenerate(), item.getDependencyType(),
                        item.getObjectName(), item.getMethodName(), item.getMockitoStrategy(), item.getRemark()});
            }
        }
        return model;
    }

    private UnitMindSectionPanel requirementsPanel(GenerationResult result,
                                                    boolean llmRunning,
                                                    String requirementsDraft,
                                                    Consumer<String> onRequirementsEdited,
                                                    Consumer<String> onGenerateLlmMockStrategy,
                                                    Runnable onUseStaticMockStrategy,
                                                    Runnable onUseLlmMockStrategy) {
        MockStrategy candidate = result == null ? null : result.getLlmMockStrategy();
        String plannedRequirements = candidate == null ? "" : candidate.getUserRequirements();
        JTextArea requirements = new JTextArea(requirementsDraft == null ? plannedRequirements : requirementsDraft, 3, 24);
        requirements.setLineWrap(true);
        requirements.setWrapStyleWord(true);
        requirements.getAccessibleContext().setAccessibleName("Mock 需求");
        boolean canEdit = !llmRunning && result != null && result.getMethodModel() != null;
        boolean usingLlm = result != null && result.isUseLlmMockStrategy() && candidate != null;
        requirements.setEditable(canEdit);

        JButton generate = new JButton(llmRunning ? "生成中…" : "按需求生成 Mock");
        generate.setToolTipText(usingLlm ? "更新当前大模型策略，成功后请重新生成测试代码" : "结合 Mock 需求、已选场景和源码生成候选策略");
        UnitMindUi.primary(generate);
        JButton useStatic = new JButton("用静态策略");
        JButton useLlm = new JButton("用大模型策略");
        useStatic.setEnabled(canEdit && usingLlm && result.getMockStrategy() != null);
        Runnable updateActions = () -> {
            String text = requirements.getText().strip();
            boolean matches = plannedRequirements.equals(text);
            generate.setEnabled(canEdit && !text.isBlank());
            useLlm.setEnabled(canEdit && candidate != null && !usingLlm && matches);
            useLlm.setToolTipText(matches ? "将候选策略用于测试代码生成" : "请先按当前需求生成候选策略");
        };
        updateActions.run();
        requirements.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent event) { changed(); }
            @Override public void removeUpdate(DocumentEvent event) { changed(); }
            @Override public void changedUpdate(DocumentEvent event) { changed(); }

            private void changed() {
                onRequirementsEdited.accept(requirements.getText());
                updateActions.run();
            }
        });
        generate.addActionListener(event -> onGenerateLlmMockStrategy.accept(requirements.getText()));
        useStatic.addActionListener(event -> onUseStaticMockStrategy.run());
        useLlm.addActionListener(event -> onUseLlmMockStrategy.run());

        JPanel actions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 8, 4));
        actions.add(generate);
        actions.add(useStatic);
        actions.add(useLlm);
        actions.add(new JLabel("当前使用 " + selectedText(result)));

        JPanel panel = new JPanel(new BorderLayout(0, 4));
        panel.add(UnitMindUi.description("可描述适用场景、依赖方法、入参、返回值、异常或调用顺序。"), BorderLayout.NORTH);
        panel.add(new JScrollPane(requirements), BorderLayout.CENTER);
        panel.add(actions, BorderLayout.SOUTH);
        return new UnitMindSectionPanel("Mock 需求", panel);
    }

    private String selectedText(GenerationResult result) {
        if (result != null && result.isUseLlmMockStrategy() && result.getLlmMockStrategy() != null) {
            return "大模型候选策略";
        }
        return "静态分析策略";
    }

    /**
     * 构建统一 Mock 策略表格模型。
     * 单元格编辑会实时回写 {@code strategy.getStrategyItems()}，确保后续测试代码生成
     * 使用用户在表格中确认后的策略，而不是规划阶段的旧数据。
     */
    private DefaultTableModel model(MockStrategy strategy, boolean editable) {
        DefaultTableModel model = new DefaultTableModel(new String[]{"生成", "依赖类型", "对象/类名", "方法", "来源", "Mockito策略", "备注"}, 0) {
            @Override
            public Class<?> getColumnClass(int columnIndex) {
                return columnIndex == 0 ? Boolean.class : String.class;
            }

            @Override
            public boolean isCellEditable(int row, int column) {
                return editable && strategy != null && strategy.getStrategyItems() != null && !strategy.getStrategyItems().isEmpty();
            }
        };
        if (strategy == null || strategy.getStrategyItems() == null || strategy.getStrategyItems().isEmpty()) {
            model.addRow(new Object[]{false, "不可直接 Mock", "-", "-", "-", "不处理", "当前没有可展示的依赖策略。"});
            return model;
        }
        for (MockStrategyItem item : strategy.getStrategyItems()) {
            model.addRow(new Object[]{item.isGenerate(),
                    item.getDependencyType(),
                    item.getObjectName(),
                    item.getMethodName(),
                    item.getSource(),
                    item.getMockitoStrategy(),
                    item.getRemark()});
        }
        List<MockStrategyItem> items = strategy.getStrategyItems();
        model.addTableModelListener(event -> {
            if (event.getType() != javax.swing.event.TableModelEvent.UPDATE) {
                return;
            }
            int row = event.getFirstRow();
            if (row < 0 || row >= items.size()) {
                return; // 占位行没有可回写的策略项。
            }
            MockStrategyItem item = items.get(row);
            int column = event.getColumn();
            Object value = model.getValueAt(row, column);
            if (column == 0 && value instanceof Boolean) {
                item.setGenerate((Boolean) value);
            } else if (column == 1) {
                item.setDependencyType(String.valueOf(value));
            } else if (column == 2) {
                item.setObjectName(String.valueOf(value));
            } else if (column == 3) {
                item.setMethodName(String.valueOf(value));
            } else if (column == 4) {
                item.setSource(String.valueOf(value));
            } else if (column == 5) {
                item.setMockitoStrategy(String.valueOf(value));
            } else if (column == 6) {
                item.setRemark(String.valueOf(value));
            } else {
                return;
            }
            // 策略项已实际变化，通知上层失效旧测试代码。
            if (onEdited != null) {
                onEdited.run();
            }
        });
        return model;
    }

    private DefaultTableModel emptyLlmModel(boolean llmRunning) {
        DefaultTableModel model = new DefaultTableModel(new String[]{"生成", "依赖类型", "对象/类名", "方法", "来源", "Mockito策略", "备注"}, 0);
        model.addRow(new Object[]{false, llmRunning ? "生成中" : "未生成", "-", "-", "-", "-",
                llmRunning ? "正在生成候选策略。" : "填写 Mock 需求后生成候选策略。"});
        return model;
    }

    /**
     * 创建统一表格滚动容器。
     */
    private JScrollPane table(DefaultTableModel model) {
        JBTable table = new JBTable(model) {
            @Override
            public String getToolTipText(MouseEvent event) {
                int row = rowAtPoint(event.getPoint());
                int column = columnAtPoint(event.getPoint());
                if (row < 0 || column < 0 || !(getValueAt(row, column) instanceof String text) || text.isBlank()) {
                    return null;
                }
                return "<html><body style='width: 320px'>" + StringUtil.escapeXmlEntities(text).replace("\n", "<br>") + "</body></html>";
            }
        };
        table.setRowHeight(26);
        table.setAutoResizeMode(JBTable.AUTO_RESIZE_ALL_COLUMNS);
        JScrollPane scrollPane = new JScrollPane(table);
        scrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        scrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        return scrollPane;
    }
}
