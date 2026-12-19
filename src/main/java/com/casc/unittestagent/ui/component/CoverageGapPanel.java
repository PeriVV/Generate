package com.casc.unittestagent.ui.component;

import com.casc.unittestagent.model.CoverageGap;
import com.intellij.openapi.fileChooser.FileChooserFactory;
import com.intellij.openapi.fileChooser.FileSaverDescriptor;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Complete, sortable coverage inventory. Filtering and navigation always convert view rows to model rows. */
public final class CoverageGapPanel extends JPanel {
    private static final String GAP_HELP = "<html>未执行行表示本次测量没有记录到该行的指令被执行。<br>"
            + "未覆盖分支表示有条件结果未走到。同一行可以同时有这两种缺口。</html>";
    private final List<CoverageGap> gaps;
    private final ReportNavigation navigation;
    private final boolean current;
    private final String sourceHash;
    private final JBTable table;
    private final JTextArea context = textArea(3);
    private final JBLabel count = new JBLabel();
    private final ReportDisclosurePanel contextDisclosure;

    public CoverageGapPanel(List<CoverageGap> items, ReportNavigation navigation, boolean current,
                            String sourceHash, Consumer<List<CoverageGap>> onSupplement) {
        this(items, navigation, current, sourceHash, onSupplement, new ReportDisclosurePanel.State());
    }

    public CoverageGapPanel(List<CoverageGap> items, ReportNavigation navigation, boolean current,
                            String sourceHash, Consumer<List<CoverageGap>> onSupplement, ReportDisclosurePanel.State state) {
        super(new BorderLayout(0, JBUI.scale(5)));
        this.gaps = List.copyOf(items); this.navigation = navigation;
        this.current = current; this.sourceHash = sourceHash;
        setOpaque(false);
        setMinimumSize(new Dimension(0, 0));
        var heading = new JPanel(new BorderLayout(0, 4)); heading.setOpaque(false);
        var filters = new JPanel(new BorderLayout(6, 0)); filters.setOpaque(false);
        var kind = new JComboBox<>(new String[]{"全部缺口", "未执行行", "未覆盖分支"});
        kind.setToolTipText(GAP_HELP);
        var search = new com.intellij.ui.components.JBTextField(); search.getEmptyText().setText("搜索行号或源码");
        search.setToolTipText("按文件、方法、行号或源码筛选，输入按普通文本匹配");
        filters.add(kind, BorderLayout.WEST); filters.add(search, BorderLayout.CENTER);
        count.setToolTipText(GAP_HELP);
        heading.add(count, BorderLayout.NORTH); heading.add(filters, BorderLayout.SOUTH);
        if (!current) {
            var warning = textArea(1); warning.setOpaque(false); warning.setText("历史结果已失效，请重新检测。");
            heading.add(warning, BorderLayout.CENTER);
        }
        add(heading, BorderLayout.NORTH);

        DefaultTableModel model = new DefaultTableModel(new String[]{"行号", "类型", "缺失分支", "源码"}, 0) {
            @Override public boolean isCellEditable(int row, int column) { return false; }
            @Override public Class<?> getColumnClass(int column) { return column == 0 ? Integer.class : String.class; }
        };
        for (var gap : gaps) model.addRow(new Object[]{gap.getLineNumber(),
                kindText(gap), gap.getKind() == CoverageGap.Kind.BRANCH ? branchRatio(gap) : "—", gap.getSource()});
        table = new JBTable(model); table.setName("coverageGapTable"); table.setStriped(true);
        table.getTableHeader().setToolTipText("缺失分支按未走到的分支数 / 该行的分支总数显示");
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        var sorter = new TableRowSorter<>(model); table.setRowSorter(sorter);
        sorter.setSortKeys(List.of(new RowSorter.SortKey(0, SortOrder.ASCENDING)));
        int[] widths = {55, 100, 85, 420};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(JBUI.scale(widths[i]));
        int[] minimumWidths = {40, 80, 65, 130};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setMinWidth(JBUI.scale(minimumWidths[i]));
        var scroll = new JBScrollPane(table); scroll.setColumnHeaderView(table.getTableHeader());
        int visibleRows = Math.min(6, Math.max(1, gaps.size()));
        scroll.setPreferredSize(new Dimension(400, table.getRowHeight() * visibleRows + table.getTableHeader().getPreferredSize().height + JBUI.scale(4)));
        add(scroll, BorderLayout.CENTER);

        Runnable filter = () -> {
            String query = search.getText().strip().toLowerCase(Locale.ROOT);
            sorter.setRowFilter(new RowFilter<>() {
                @Override public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> entry) {
                    var gap = gaps.get(entry.getIdentifier());
                    if (kind.getSelectedIndex() == 1 && gap.getKind() != CoverageGap.Kind.LINE
                            || kind.getSelectedIndex() == 2 && gap.getKind() != CoverageGap.Kind.BRANCH) return false;
                    if ((navigation.sourcePath() + " " + navigation.methodLabel()).toLowerCase(Locale.ROOT).contains(query)) return true;
                    for (int col = 0; col < entry.getValueCount(); col++)
                        if (entry.getStringValue(col).toLowerCase(Locale.ROOT).contains(query)) return true;
                    return false;
                }
            });
            updateCount();
            if (table.getRowCount() > 0) table.setRowSelectionInterval(0, 0);
            else context.setText(gaps.isEmpty() ? "当前方法未检测到未执行行或未覆盖分支。" : "当前筛选没有匹配的缺口。");
        };
        kind.addActionListener(event -> filter.run());
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent event) { filter.run(); }
        });
        table.getSelectionModel().addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting()) showContext();
        });

        var bottom = new JPanel(new BorderLayout(0, 4)); bottom.setOpaque(false);
        var contextScroll = new JBScrollPane(context); contextScroll.setPreferredSize(new Dimension(400, JBUI.scale(100)));
        contextDisclosure = new ReportDisclosurePanel("源码上下文", contextScroll, false, state, "coverage.context");
        bottom.add(contextDisclosure, BorderLayout.NORTH);
        var actions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 3)); actions.setOpaque(false);
        var locate = new JButton("定位源码"); locate.setEnabled(current && navigation.canOpenSource());
        locate.addActionListener(event -> locateSelected()); actions.add(locate);
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) { if (event.getClickCount() == 2) locateSelected(); }
        });
        table.getInputMap().put(KeyStroke.getKeyStroke("ENTER"), "locateGap");
        table.getActionMap().put("locateGap", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent event) { locateSelected(); }
        });
        var extraActions = new JPanel(); extraActions.setVisible(false);
        var copy = new JButton("复制当前清单");
        copy.addActionListener(event -> CopyPasteManager.getInstance().setContents(new StringSelection(
                csv(visibleGaps(), navigation, current && navigation.sourceMatches(sourceHash), sourceHash))));
        extraActions.add(copy);
        var csvExport = new JButton("导出 CSV"); csvExport.addActionListener(event -> export(false)); extraActions.add(csvExport);
        var jsonExport = new JButton("导出 JSON"); jsonExport.addActionListener(event -> export(true)); extraActions.add(jsonExport);
        if (onSupplement != null) {
            var supplement = new JButton("针对所选缺口补测"); supplement.setEnabled(current);
            supplement.setToolTipText("优先补齐所选缺口，完成后按当前覆盖率配置继续探索；沿用原编译、运行和断言保护。");
            supplement.addActionListener(event -> {
                if (isCurrent() && table.getSelectedRowCount() > 0)
                    onSupplement.accept(selectedGaps());
            });
            actions.add(supplement);
        }
        actions.add(new ReportActionsButton("更多", extraActions)); actions.add(extraActions);
        bottom.add(actions, BorderLayout.SOUTH); add(bottom, BorderLayout.SOUTH);
        filter.run();
        if (gaps.isEmpty()) { count.setText("未覆盖代码：无缺口"); filters.setVisible(false); scroll.setVisible(false); bottom.setVisible(false); }
    }

    private void updateCount() {
        long lines = gaps.stream().filter(g -> g.getKind() == CoverageGap.Kind.LINE).map(CoverageGap::getLineNumber).distinct().count();
        long branches = gaps.stream().filter(g -> g.getKind() == CoverageGap.Kind.BRANCH).count();
        count.setText("未执行 " + lines + " 行 · " + branches + " 处有未覆盖分支"
                + (table.getRowCount() == gaps.size() ? "" : " · 显示 " + table.getRowCount() + "/" + gaps.size()));
    }

    private boolean isCurrent() {
        if (current && navigation.sourceMatches(sourceHash)) return true;
        context.setText("结果已失效，历史行号不能用于当前源码定位或补测。请重新分析并运行覆盖率。");
        contextDisclosure.setExpanded(true);
        return false;
    }

    private void locateSelected() {
        if (!isCurrent() || table.getSelectedRow() < 0) return;
        var gap = gaps.get(table.convertRowIndexToModel(table.getSelectedRow()));
        if (!navigation.openSource(gap.getLineNumber())) {
            context.setText("无法打开该源码位置，请确认文件仍存在并重新检测。\n" + gap.getContext()); contextDisclosure.setExpanded(true);
        }
    }

    private void showContext() {
        if (table.getSelectedRow() < 0) return;
        var gap = gaps.get(table.convertRowIndexToModel(table.getSelectedRow()));
        context.setText(navigation.sourcePath() + "\n" + navigation.methodLabel() + " · L" + gap.getLineNumber() + " · " + kindText(gap)
                + (gap.getKind() == CoverageGap.Kind.BRANCH ? "\n本次有 " + branchRatio(gap) + " 个分支未走到。"
                + "\n缺失方向：" + ("UNKNOWN".equals(gap.getMissingDirection()) ? "未知，需结合条件和运行证据确认" : gap.getMissingDirection())
                : "\n本次测量没有记录到这行的任何指令被执行。")
                + (gap.getPredicate().isBlank() ? "" : "\n条件：" + gap.getPredicate())
                + (gap.getPathConstraints().isEmpty() ? "" : "\n前置路径：" + String.join("；", gap.getPathConstraints()))
                + "\n" + (gap.getContext().isBlank() ? gap.getSource() : gap.getContext()));
        context.setCaretPosition(0);
    }

    private List<CoverageGap> selectedGaps() {
        var result = new ArrayList<CoverageGap>();
        for (int row : table.getSelectedRows()) result.add(gaps.get(table.convertRowIndexToModel(row)));
        return result;
    }
    private List<CoverageGap> visibleGaps() {
        var result = new ArrayList<CoverageGap>();
        for (int row = 0; row < table.getRowCount(); row++) result.add(gaps.get(table.convertRowIndexToModel(row)));
        return result;
    }
    private void export(boolean json) {
        String extension = json ? "json" : "csv";
        var target = FileChooserFactory.getInstance().createSaveFileDialog(
                new FileSaverDescriptor("导出未覆盖代码清单", "导出当前筛选的全部缺口", extension), navigation.project())
                .save((com.intellij.openapi.vfs.VirtualFile) null, "UnitMind-coverage-gaps." + extension);
        if (target == null) return;
        String data = json ? json(visibleGaps(), navigation, current && navigation.sourceMatches(sourceHash), sourceHash)
                : "\uFEFF" + csv(visibleGaps(), navigation, current && navigation.sourceMatches(sourceHash), sourceHash);
        int exportedCount = table.getRowCount();
        new com.intellij.openapi.progress.Task.Backgroundable(navigation.project(), "导出未覆盖代码清单", false) {
            @Override public void run(com.intellij.openapi.progress.ProgressIndicator indicator) {
                try { Files.writeString(target.getFile().toPath(), data, StandardCharsets.UTF_8); }
                catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
            }
            @Override public void onSuccess() { count.setText("已导出 " + exportedCount + " 项：" + target.getFile().getName()); }
            @Override public void onThrowable(Throwable error) { Messages.showErrorDialog(navigation.project(), "无法保存清单：" + error.getMessage(), "导出未覆盖代码清单"); }
        }.queue();
    }

    public static String csv(List<CoverageGap> gaps, ReportNavigation navigation) {
        return csv(gaps, navigation, false, "");
    }
    public static String csv(List<CoverageGap> gaps, ReportNavigation navigation, boolean current, String sourceHash) {
        var text = new StringBuilder("文件,方法,行号,类型,遗漏数,总数,缺失方向,源码,上下文,快照状态,源码指纹\r\n");
        for (var gap : gaps) {
            String[] values = {navigation.sourcePath(), navigation.methodLabel(), String.valueOf(gap.getLineNumber()), kindText(gap),
                    String.valueOf(gap.getMissedCount()), String.valueOf(gap.getTotalCount()), gap.getMissingDirection(), gap.getSource(), gap.getContext(),
                    current ? "当前" : "历史（结果不可用或已失效）", sourceHash};
            for (int i = 0; i < values.length; i++) {
                if (i > 0) text.append(',');
                String value = values[i];
                if (value.stripLeading().matches("(?s)^[=+@-].*")) value = "'" + value;
                text.append('"').append(value.replace("\"", "\"\"")).append('"');
            }
            text.append("\r\n");
        }
        return text.toString();
    }

    public static String json(List<CoverageGap> gaps, ReportNavigation navigation, boolean current, String sourceHash) {
        var rows = new JSONArray();
        for (var gap : gaps) rows.put(new JSONObject().put("line", gap.getLineNumber()).put("kind", gap.getKind().name())
                .put("missed", gap.getMissedCount()).put("total", gap.getTotalCount()).put("source", gap.getSource())
                .put("context", gap.getContext()).put("predicate", gap.getPredicate()).put("branchId", gap.getBranchId())
                .put("missingDirection", gap.getMissingDirection()).put("pathConstraints", gap.getPathConstraints()));
        return new JSONObject().put("sourcePath", navigation.sourcePath()).put("method", navigation.methodLabel())
                .put("current", current).put("sourceHash", sourceHash).put("gaps", rows).toString(2);
    }

    private static String kindText(CoverageGap gap) { return gap.getKind() == CoverageGap.Kind.BRANCH ? "未覆盖分支" : "未执行行"; }
    private static String branchRatio(CoverageGap gap) { return gap.getMissedCount() + "/" + gap.getTotalCount(); }
    private static JTextArea textArea(int rows) {
        var area = new JTextArea(rows, 20); area.setEditable(false); area.setLineWrap(true); area.setWrapStyleWord(true);
        return area;
    }
}
