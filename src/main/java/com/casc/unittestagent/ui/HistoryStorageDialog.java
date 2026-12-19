package com.casc.unittestagent.ui;

import com.casc.unittestagent.service.batch.*;
import com.casc.unittestagent.ui.component.UnitMindUi;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.Disposer;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;

/** Storage inventory and deletion run off the EDT; closing the dialog cancels future work/callbacks. */
public final class HistoryStorageDialog extends DialogWrapper {
    private final Project project;
    private final BatchReviewStore store;
    private final HistoryStorage storage;
    private final JSpinner days = new JSpinner(new SpinnerNumberModel(90, 0, 36500, 1));
    private final JSpinner batches = new JSpinner(new SpinnerNumberModel(50, 0, 100000, 1));
    private final JTextArea usage = UnitMindUi.description("正在统计历史存储用量…");
    private final JTextArea status = UnitMindUi.description("先保存并预览，再清理过期记录。");
    private final JButton preview = new JButton("保存策略并预览清理");
    private final JButton clean = new JButton("清理预览中的记录");
    private final DefaultTableModel rows = new DefaultTableModel(new String[]{"可清理批次", "可释放空间"}, 0) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private volatile boolean closed;
    private HistoryStorage.Plan plan;

    public HistoryStorageDialog(Project project, BatchReviewStore store, Path archiveRoot) {
        super(project);
        this.project = project; this.store = store;
        storage = new HistoryStorage(store.directory(), archiveRoot, store::protectedBatchIds);
        var policy = HistoryRetentionPolicy.load(project);
        days.setValue(policy.keepDays()); batches.setValue(policy.keepBatches());
        days.addChangeListener(e -> invalidatePreview()); batches.addChangeListener(e -> invalidatePreview());
        preview.addActionListener(e -> start(true, false)); clean.addActionListener(e -> start(true, true));
        UnitMindUi.primary(preview);
        setTitle("UnitMind 历史与存储"); setCancelButtonText("关闭"); init();
        Disposer.register(getDisposable(), () -> closed = true);
        start(false, false);
    }
    @Override protected JComponent createCenterPanel() {
        var root = new JPanel(new BorderLayout(0, JBUI.scale(12)));
        root.setPreferredSize(JBUI.size(620, 430));
        var top = new JPanel(new BorderLayout(0, JBUI.scale(12)));
        top.add(usage, BorderLayout.NORTH);
        var settings = new JPanel(new GridLayout(2, 2, JBUI.scale(12), JBUI.scale(8)));
        settings.add(new JLabel("保留天数（0 表示不限）")); settings.add(days);
        settings.add(new JLabel("保留最近批次数（0 表示不限）")); settings.add(batches);
        top.add(settings, BorderLayout.CENTER);
        top.add(UnitMindUi.description("仅清理已写入且未经手工修改的历史批次。当前会话、未写入草稿、手工修改和旧版记录始终保留，另计数量。超过天数或批次数的记录会列入预览，保存策略不会自动删除。"), BorderLayout.SOUTH);
        root.add(top, BorderLayout.NORTH);
        var table = new JBTable(rows); table.setFillsViewportHeight(true);
        var scroll = new JScrollPane(table); scroll.setColumnHeaderView(table.getTableHeader());
        root.add(scroll, BorderLayout.CENTER);
        var bottom = new JPanel(new BorderLayout(0, JBUI.scale(8)));
        bottom.add(status, BorderLayout.NORTH);
        var actions = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        actions.add(preview); actions.add(Box.createHorizontalStrut(JBUI.scale(8))); actions.add(clean);
        bottom.add(actions, BorderLayout.SOUTH); root.add(bottom, BorderLayout.SOUTH);
        return root;
    }
    @Override protected Action[] createActions() { return new Action[]{getCancelAction()}; }
    private void invalidatePreview() {
        plan = null; clean.setEnabled(false); rows.setRowCount(0);
        status.setText("策略已修改，请保存并重新预览。");
    }
    private void start(boolean previewRequested, boolean cleanupRequested) {
        if (closed) return;
        try { days.commitEdit(); batches.commitEdit(); }
        catch (java.text.ParseException invalid) { status.setText("请输入有效的保留天数和批次数。"); return; }
        var policy = new HistoryRetentionPolicy((Integer) days.getValue(), (Integer) batches.getValue());
        var approved = plan;
        if (cleanupRequested && (approved == null || approved.candidates().isEmpty())) return;
        if (previewRequested) policy.save(project);
        setRunning(true);
        status.setText(cleanupRequested ? "正在清理预览中的记录…" : "正在统计历史记录…");
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                store.flush();
                HistoryStorage.Cleanup result = cleanupRequested ? storage.clean(approved, this::cancelled) : null;
                var next = storage.preview(policy, Instant.now(), this::cancelled);
                SwingUtilities.invokeLater(() -> {
                    if (cancelled()) return;
                    setRunning(false);
                    var value = next.usage();
                    usage.setText("审阅草稿：" + value.reviews() + " 份 · " + size(value.reviewBytes())
                            + "    批次归档：" + value.archives() + " 份 · " + size(value.archiveBytes())
                            + "\n总占用 " + size(value.totalBytes()) + " · 受保护记录/批次 " + value.protectedBatches());
                    plan = previewRequested ? next : null; rows.setRowCount(0);
                    if (previewRequested) for (var candidate : next.candidates()) rows.addRow(new Object[]{candidate.batchId(), size(candidate.bytes())});
                    clean.setEnabled(plan != null && !plan.candidates().isEmpty());
                    if (result != null) status.setText("已清理 " + result.deletedBatches() + " 个批次，释放 " + size(result.reclaimedBytes())
                            + "；已变化或正在使用的 " + result.skippedBatches() + " 个批次已跳过。");
                    else if (previewRequested) status.setText("策略已保存。可清理 " + next.candidates().size() + " 个批次，释放 " + size(next.reclaimableBytes()) + "。");
                    else status.setText("先保存并预览，再清理过期记录。");
                });
            } catch (Exception error) {
                SwingUtilities.invokeLater(() -> {
                    if (cancelled()) return;
                    setRunning(false); plan = null; clean.setEnabled(false); rows.setRowCount(0);
                    status.setText("操作未完成，请重新预览：" + error.getMessage());
                });
            }
        });
    }
    private boolean cancelled() { return closed || project.isDisposed(); }
    private void setRunning(boolean running) {
        preview.setEnabled(!running); days.setEnabled(!running); batches.setEnabled(!running); clean.setEnabled(false);
    }
    public static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024d);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024d * 1024));
    }
}
