package com.casc.unittestagent.ui.component;

import com.casc.unittestagent.model.*;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Evidence-first failure reader shared by coverage and final JUnit verification. */
public final class RuntimeDiagnosticPanel extends JPanel {
    private final List<List<RuntimeDiagnostic>> groups;
    private final JBTable table;
    private final JPanel detail = new JPanel();
    private final ReportNavigation navigation;
    private final TestExecutionSummary execution;
    private final ReportDisclosurePanel.State viewState;

    public RuntimeDiagnosticPanel(TestExecutionSummary execution, ReportNavigation navigation) {
        this(execution, navigation, new ReportDisclosurePanel.State());
    }

    public RuntimeDiagnosticPanel(TestExecutionSummary execution, ReportNavigation navigation, ReportDisclosurePanel.State state) {
        super();
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        this.navigation = navigation;
        this.execution = execution; this.viewState = state;
        groups = group(execution.getDiagnostics());
        setOpaque(false);
        setMinimumSize(new Dimension(0, 0));
        var header = new JPanel(new BorderLayout(0, 4)); header.setOpaque(false);
        header.add(area("运行失败 " + execution.getDiagnostics().size() + " 项"
                + (groups.size() == execution.getDiagnostics().size() ? "" : " · 合并为 " + groups.size() + " 组")), BorderLayout.NORTH);
        var search = new com.intellij.ui.components.JBTextField(); search.getEmptyText().setText("搜索失败测试或异常");
        search.setToolTipText("搜索失败测试、阶段、异常或消息"); search.setVisible(groups.size() > 1);
        header.add(search, BorderLayout.SOUTH); add(header);
        DefaultTableModel model = new DefaultTableModel(new String[]{"问题", "位置 / 受影响数量"}, 0) {
            @Override public boolean isCellEditable(int row, int column) { return false; }
        };
        for (var items : groups) {
            var primary = primary(items);
            model.addRow(new Object[]{categoryText(primary), failureLocation(primary) + (items.size() > 1 ? "（影响 " + items.size() + " 项）" : "")});
        }
        table = new JBTable(model); table.setName("runtimeDiagnosticTable"); table.setStriped(true);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN); table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        int[] widths = {150, 260};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(JBUI.scale(widths[i]));
        var sorter = new TableRowSorter<>(model); table.setRowSorter(sorter);
        int[] minimumWidths = {90, 120};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setMinWidth(JBUI.scale(minimumWidths[i]));
        var scroll = new JBScrollPane(table); scroll.setColumnHeaderView(table.getTableHeader());
        int visibleRows = Math.min(4, Math.max(1, groups.size()));
        int listHeight = table.getRowHeight() * visibleRows + table.getTableHeader().getPreferredSize().height + JBUI.scale(4);
        scroll.setPreferredSize(new Dimension(400, listHeight)); scroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, listHeight));
        scroll.setVisible(groups.size() > 1); add(scroll);
        detail.setOpaque(false); detail.setLayout(new BoxLayout(detail, BoxLayout.Y_AXIS));
        add(detail);
        table.getSelectionModel().addListSelectionListener(event -> { if (!event.getValueIsAdjusting()) showSelected(); });
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent event) {
                String query = search.getText().strip().toLowerCase(Locale.ROOT);
                sorter.setRowFilter(new RowFilter<>() {
                    @Override public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> entry) {
                        return groups.get(entry.getIdentifier()).stream().anyMatch(d ->
                                (d.getTestId() + " " + d.getCategory() + " " + d.getExceptionType() + " " + d.getMessage()
                                        + " " + d.getRootCauseMessage() + " " + categoryText(d) + " " + d.getFailurePhase().getLabelCn())
                                        .toLowerCase(Locale.ROOT).contains(query));
                    }
                });
                if (table.getRowCount() > 0) table.setRowSelectionInterval(0, 0); else {
                    detail.removeAll(); detail.add(area("当前筛选没有匹配的失败。")); detail.revalidate(); detail.repaint();
                }
            }
        });
        if (!groups.isEmpty()) table.setRowSelectionInterval(0, 0);
    }

    private void showSelected() {
        if (table.getSelectedRow() < 0) return;
        var items = groups.get(table.convertRowIndexToModel(table.getSelectedRow()));
        var primary = primary(items);
        detail.removeAll();
        var summary = new JTextArea(summaryText(items)) {
            @Override public Dimension getPreferredSize() {
                var size = super.getPreferredSize(); size.height += getFontMetrics(getFont()).getHeight(); return size;
            }
        };
        summary.setEditable(false); summary.setLineWrap(true); summary.setWrapStyleWord(true); summary.setOpaque(false);
        summary.setBorder(JBUI.Borders.empty(4)); detail.add(summary);
        var fullDetails = new JPanel(new BorderLayout(0, 4)); fullDetails.setOpaque(false);
        var body = new JBScrollPane(area(detailText(items)));
        body.setPreferredSize(new Dimension(400, JBUI.scale(180)));
        body.setMinimumSize(new Dimension(0, JBUI.scale(80)));
        fullDetails.add(body, BorderLayout.CENTER);
        fullDetails.add(new RuntimeEvidencePanel(execution), BorderLayout.SOUTH);
        var actions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 3)); actions.setOpaque(false);
        var extraActions = new JPanel(); extraActions.setVisible(false);
        var status = area(""); status.setVisible(false);
        if (ReportNavigation.parseFrame(primary.getProductionFrame()) != null) {
            addLocation(actions, "定位业务代码", primary.getProductionFrame(), status);
            addLocation(extraActions, "定位测试代码", primary.getTestFrame(), status);
        } else addLocation(actions, "定位测试代码", primary.getTestFrame(), status);
        if (!primary.getRootCauseFrame().equals(primary.getProductionFrame()) && !primary.getRootCauseFrame().equals(primary.getTestFrame()))
            addLocation(extraActions, "定位根因位置", primary.getRootCauseFrame(), status);
        for (var origin : primary.getOriginLocations()) addLocation(extraActions, "定位异常来源", origin.frame(), status);
        var copy = new JButton("复制诊断"); copy.addActionListener(event ->
                CopyPasteManager.getInstance().setContents(new StringSelection(detailText(items)))); extraActions.add(copy);
        actions.add(new ReportActionsButton("更多", extraActions)); actions.add(extraActions);
        detail.add(actions); detail.add(status);
        detail.add(new ReportDisclosurePanel("诊断详情与原始证据", fullDetails, false, viewState, "runtime.details"));
        ReportDisclosurePanel.alignContentLeft(this);
        detail.revalidate(); detail.repaint();
    }

    private void addLocation(JPanel actions, String label, String frame, JTextArea status) {
        if (ReportNavigation.parseFrame(frame) == null) return;
        var button = new JButton(label); button.setEnabled(navigation.project() != null);
        button.addActionListener(event -> {
            if (!navigation.openFrame(frame)) { status.setText("无法定位该栈帧，请查看完整异常并确认源码或索引可用：\n" + frame); status.setVisible(true); detail.revalidate(); }
        });
        actions.add(button);
    }

    public static List<List<RuntimeDiagnostic>> group(List<RuntimeDiagnostic> diagnostics) {
        var grouped = new LinkedHashMap<String, List<RuntimeDiagnostic>>();
        var primaryCounts = diagnostics.stream().filter(d -> d.isSharedContextFailure() && !d.isContextFailureSecondary())
                .collect(java.util.stream.Collectors.groupingBy(RuntimeDiagnostic::getContextKey, java.util.stream.Collectors.counting()));
        int index = 0;
        for (var diagnostic : diagnostics) {
            String key = diagnostic.isSharedContextFailure() && !diagnostic.getContextKey().isBlank()
                    ? "context:" + diagnostic.getContextKey() : "failure:" + index;
            if (diagnostic.isSharedContextFailure() && primaryCounts.getOrDefault(diagnostic.getContextKey(), 0L) > 1) {
                // The same context can have independent first failures. Only an explicit link may join them.
                key += diagnostic.isContextFailureSecondary()
                        ? ":" + (diagnostic.getPrimaryFailureTestId().isBlank() ? "unlinked:" + index : diagnostic.getPrimaryFailureTestId())
                        : ":" + diagnostic.getTestId();
            }
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(diagnostic); index++;
        }
        return grouped.values().stream().map(List::copyOf).toList();
    }

    private static RuntimeDiagnostic primary(List<RuntimeDiagnostic> items) {
        return items.stream().filter(d -> !d.isContextFailureSecondary()).findFirst().orElse(items.get(0));
    }

    public static String summaryText(List<RuntimeDiagnostic> items) {
        var d = primary(items);
        var text = new StringBuilder("失败位置：").append(failureLocation(d)).append("\n发生阶段：").append(d.getFailurePhase().getLabelCn())
                .append(" · ").append(categoryText(d));
        if (!d.getExpectedValue().isBlank() || !d.getActualValue().isBlank())
            text.append("\n期望：").append(shortText(d.getExpectedValue(), 60)).append(" · 实际：").append(shortText(d.getActualValue(), 60));
        else if (d.getExpectedInvocationCount() >= 0 || d.getActualInvocationCount() >= 0)
            text.append("\n交互次数：期望 ").append(number(d.getExpectedInvocationCount())).append(" · 实际 ").append(number(d.getActualInvocationCount()));
        else if (!d.getExpectedExceptionType().isBlank() || !d.getActualExceptionType().isBlank())
            text.append("\n预期抛出：").append(shortText(d.getExpectedExceptionType(), 70))
                    .append(" · 实际：").append(d.getActualExceptionType().isBlank() ? "未记录到预期异常" : shortText(d.getActualExceptionType(), 70));
        else text.append("\n异常：").append(shortText(d.getRootCauseMessage().isBlank() ? d.getMessage() : d.getRootCauseMessage(), 120));
        if (d.isContextFailureSecondary()) text.append("\n首次异常缺失，请核查原始证据。");
        if (items.size() > 1) text.append("\n同一上下文影响 ").append(items.size()).append(" 项失败。");
        return text.append("\n下一步：").append(shortText(nextCheck(d), 100)).toString();
    }

    private static String nextCheck(RuntimeDiagnostic diagnostic) {
        if (!diagnostic.getExpectedValue().isBlank())
            return "核对该输入应得到 " + shortText(diagnostic.getExpectedValue(), 28) + " 的业务依据，再检查测试准备的数据。";
        if (diagnostic.getExpectedInvocationCount() >= 0 && diagnostic.getActualInvocationCount() == 0)
            return "检查输入能否走到该调用，以及 verify 的对象是否为实际注入的依赖。";
        if (!diagnostic.getExpectedExceptionType().isBlank())
            return "检查该输入是否满足抛出 " + shortText(diagnostic.getExpectedExceptionType(), 45) + " 的条件。";
        return suggestion(diagnostic);
    }

    private static String failureLocation(RuntimeDiagnostic diagnostic) {
        var frame = ReportNavigation.parseFrame(diagnostic.getTestFrame());
        if (frame != null) return frame.fileName() + ":" + frame.line();
        String id = diagnostic.getTestId(); int split = id.indexOf('#');
        if (split >= 0) {
            String owner = id.substring(0, split);
            id = owner.substring(owner.lastIndexOf('.') + 1) + id.substring(split);
        }
        return shortText(id, 72);
    }

    private static String shortText(String value, int limit) {
        if (value.isBlank()) return "未提供";
        String line = value.replaceAll("\\s+", " ");
        return line.length() > limit ? line.substring(0, limit) + "…" : line;
    }

    @Override public Dimension getMaximumSize() { return new Dimension(Integer.MAX_VALUE, getPreferredSize().height); }

    public static String detailText(List<RuntimeDiagnostic> items) {
        var d = primary(items);
        var text = new StringBuilder("失败测试：").append(d.getTestId()).append("\n发生阶段：").append(d.getFailurePhase().getLabelCn());
        if (items.size() > 1) text.append("\n受影响测试：").append(String.join("、", items.stream().map(RuntimeDiagnostic::getTestId).distinct().toList()));
        if (d.isContextFailureSecondary()) text.append("\n首次启动异常未出现在本次报告中，当前仅有后续失败证据。");
        text.append("\n\n运行事实\n异常：").append(d.getExceptionType());
        if (!d.getMessage().isBlank()) text.append("\n异常消息：").append(compact(d.getMessage()));
        if (!d.getRootCauseType().isBlank()) text.append("\n最内层异常：").append(d.getRootCauseType())
                .append(d.getRootCauseMessage().isBlank() ? "" : "：" + compact(d.getRootCauseMessage()));
        if (!d.getExpectedValue().isBlank() || !d.getActualValue().isBlank())
            text.append("\n断言期望：").append(d.getExpectedValue().isBlank() ? "未提供" : d.getExpectedValue())
                    .append("\n实际结果：").append(d.getActualValue().isBlank() ? "未提供" : d.getActualValue());
        if (!d.getExpectedExceptionType().isBlank() || !d.getActualExceptionType().isBlank())
            text.append("\n期望异常：").append(d.getExpectedExceptionType().isBlank() ? "未提供" : d.getExpectedExceptionType())
                    .append("\n实际异常：").append(d.getActualExceptionType().isBlank() ? "未提供或未抛出" : d.getActualExceptionType());
        if (d.getExpectedInvocationCount() >= 0 || d.getActualInvocationCount() >= 0)
            text.append("\n交互次数：期望 ").append(number(d.getExpectedInvocationCount())).append("，实际 ").append(number(d.getActualInvocationCount()));
        appendFrame(text, "测试触发位置", d.getTestFrame()); appendFrame(text, "业务代码位置", d.getProductionFrame());
        appendFrame(text, "根因附近位置", d.getRootCauseFrame());
        for (var origin : d.getOriginLocations()) text.append("\n异常来源：").append(origin.testId()).append(" · ").append(origin.frame());
        if (!d.getFixtureField().isBlank()) text.append("\n相关依赖：").append(d.getFixtureField());
        if (!d.getLifecycleEvidence().isEmpty()) text.append("\n初始化证据：").append(String.join("；", d.getLifecycleEvidence()));
        if (!d.getSourceSnippet().isBlank()) text.append("\n定位片段").append(d.getSourceLine() > 0 ? " L" + d.getSourceLine() : "").append("：").append(d.getSourceSnippet());
        text.append("\n\n分类提示：").append(categoryText(d)).append("（需结合运行事实核查）");
        text.append("\n下一步：").append(suggestion(d));
        return text.toString();
    }

    private static String suggestion(RuntimeDiagnostic d) {
        if (!d.getSuggestion().isBlank()) return d.getSuggestion();
        return switch (FailureCategory.fromCode(d.getCategory()).getRepairStrategy()) {
            case ENVIRONMENT -> "先检查项目测试依赖、版本和外部资源，修复运行环境后重试。";
            case EVIDENCE_REQUIRED -> "核对需求或已有测试中的预期行为，补充期望值及依据后继续修复。";
            case SUSPECTED_SUT_BUG -> "保留失败测试和期望/实际结果，核查对应业务实现。";
            case DETERMINISTIC -> "检查上述测试准备、依赖装配或框架用法，修复后重新运行完整测试。";
            case UNCLASSIFIED -> "从首个项目栈帧和最内层异常开始核查，并补充该输入下的业务期望。";
        };
    }
    private static String categoryText(RuntimeDiagnostic d) {
        var category = FailureCategory.fromCode(d.getCategory());
        return category == FailureCategory.UNKNOWN ? "待核查" : category.getLabelCn();
    }
    private static String number(int value) { return value < 0 ? "未提供" : String.valueOf(value); }
    private static String compact(String value) { return value.length() <= 600 ? value : value.substring(0, 600) + "…（完整消息见下方完整异常）"; }
    private static void appendFrame(StringBuilder text, String label, String frame) { if (!frame.isBlank()) text.append('\n').append(label).append("：").append(frame); }
    private static JTextArea area(String text) {
        var area = new JTextArea(text); area.setEditable(false); area.setLineWrap(true); area.setWrapStyleWord(true); area.setOpaque(false);
        area.setBorder(JBUI.Borders.empty(4)); return area;
    }
}
