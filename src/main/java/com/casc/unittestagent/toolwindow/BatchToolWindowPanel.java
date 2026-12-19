package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.llm.LlmConfigManager;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.service.batch.BatchGenerationProcessor;
import com.casc.unittestagent.service.batch.BatchTargetCollector;
import com.casc.unittestagent.service.batch.BatchReportArchive;
import com.casc.unittestagent.service.batch.BatchReviewStore;
import com.casc.unittestagent.service.batch.ClassDeliveryService;
import com.casc.unittestagent.ui.component.*;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.table.JBTable;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** A batch owns its drafts. Reviewing a draft opens the existing single-method validation/write flow. */
public final class BatchToolWindowPanel extends JPanel implements Disposable {
    private BatchReviewStore reviewStore;
    private final JButton singleMethod = new JButton("单方法");
    private final JButton start = new JButton("开始批量生成");
    private final JButton measure = new JButton("测量覆盖率");
    private final JButton restoreReview = new JButton("恢复审阅草稿");
    private java.util.function.Consumer<com.casc.unittestagent.service.batch.BatchReviewStore.SavedReview> restoreAction = saved -> {};
    public void setRestoreAction(java.util.function.Consumer<com.casc.unittestagent.service.batch.BatchReviewStore.SavedReview> action) { restoreAction=action; }
    private BiConsumer<BatchTarget, GenerationResult> evidenceUpdates = (target, result) -> {};
    private final Set<String> measuring = new HashSet<>();
    private final Map<String, Long> notifiedVersions = new HashMap<>();

    private String junitCell(BatchItemSnapshot item) {
        var info = item.candidate();
        return item.junitStatus() == ClassJUnitStatus.PASSED && info.found() > 0
                ? "通过 " + info.passed() + "/" + info.found() : item.junitStatus().name();
    }

    public void setEvidenceUpdates(BiConsumer<BatchTarget, GenerationResult> value) { evidenceUpdates = value; }
    public void setSingleMethodNavigation(Runnable action) { singleMethod.addActionListener(e -> action.run()); singleMethod.setVisible(true); }
    public void setReviewStore(BatchReviewStore value) {
        reviewStore = value;
        if (value != null && currentSessionId != null) value.protectBatch(currentSessionId);
    }

    BatchReviewStore.Key reviewKey(BatchTarget target) {
        var key = keyFor(target);
        if (reviewStore != null) reviewStore.register(key, target);
        return key;
    }

    private BatchReviewStore.Key keyFor(BatchTarget target) {
        return new BatchReviewStore.Key(Objects.toString(currentSessionId, ""), target.id(), target.sourceHash());
    }

    void refreshReviewedDrafts() {
        if (disposed || displayed == null) return;
        renderRows();
        scheduleReviewCheckpoint();
    }

    void refreshReviewedDraft(BatchReviewStore.Key key) {
        if (disposed || displayed == null || !displayed.id().equals(key.batchId())) return;
        var original = displayed.items().stream().filter(item -> item.target().id().equals(key.targetId())).findFirst().orElse(null);
        if (original == null) return;
        for (int i = 0; i < rows.size(); i++) {
            if (!rows.get(i).target().id().equals(key.targetId())) continue;
            syncing = true;
            try { updateRow(i, reviewedItem(original)); }
            finally { syncing = false; }
            if (table.getSelectedRow() == i) showSelection();
            break;
        }
        if (displayed.status() == BatchStatus.COMPLETED) updateCompletionSummary();
        scheduleReviewCheckpoint();
    }

    private void scheduleReviewCheckpoint() {
        reviewChanged = true;
        reviewCheckpoint.setRepeats(false);
        reviewCheckpoint.restart();
        if (reviewStore != null && !reviewStore.persistenceError().isBlank()) feedback.setText(reviewStore.persistenceError());
    }

    private GenerationResult selectedResult(BatchTarget target) {
        var draft = reviewStore == null ? null : reviewStore.cachedSelected(keyFor(target));
        if (draft == null) draft = reviewedDrafts.apply(target);
        return draft == null ? session.result(target.id()) : draft;
    }

    private BatchItemSnapshot reviewedItem(BatchItemSnapshot item) {
        return reviewStore == null ? item : reviewStore.reviewed(keyFor(item.target()), item);
    }
    private Function<BatchTarget, GenerationResult> reviewedDrafts = target -> null;
    public void setReviewedDrafts(Function<BatchTarget, GenerationResult> drafts) { reviewedDrafts = drafts; }
    private final Project project;
    private final BiConsumer<BatchTarget, GenerationResult> onReview;
    private final Function<com.casc.unittestagent.llm.LlmConfig, BatchProcessor> processors;
    private final JButton choose = new JButton("选择源码");
    private final JButton pause = new JButton("暂停");
    private final JButton resume = new JButton("应用指导并运行");
    private final JButton cancel = new JButton("取消");
    private final JButton review = new JButton("审阅所选结果");
    private final JButton deliver = new JButton("预览所选类交付");
    private final JComboBox<String> classes = new JComboBox<>();
    private final JButton toggleAll = new JButton("全选当前列表");
    private final JLabel checkedCount = new JLabel();
    private final List<BatchItemSnapshot> rows = new ArrayList<>();
    private final Set<String> checkedIds = new HashSet<>();
    private final Map<String, String> deliveredAttempts = new HashMap<>();
    private String readyFingerprint = "";
    private static String deliveryKey(BatchItemSnapshot item) { return item.attempt() + ":" + item.candidateCodeHash(); }
    private final JButton archive = new JButton("打开批次报告");
    private final JButton tableDetails = new JButton("显示完整列");
    private final com.intellij.ui.components.JBTextField search = new com.intellij.ui.components.JBTextField();
    private final JPanel queueCards = new JPanel(new CardLayout());
    private final JPanel resultActions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 2));
    private final JProgressBar progress = new JProgressBar();
    private final List<javax.swing.table.TableColumn> queueColumns = new ArrayList<>();
    private boolean fullColumns;
    private final JTextArea summary = new JTextArea("选择源码生成测试，完成一项即可审阅。",2,24);
    private final JTextArea feedback = new JTextArea("稳定版本自动测量覆盖率；可按缺口选择补测。", 2, 24);
    private final JSpinner concurrency = new JSpinner(new SpinnerNumberModel(2, 1, 4, 1));
    private final JTextArea guidance = new JTextArea(3, 24);
    private final JTextArea details = new JTextArea();
    private final JTextArea rangeNotes = new JTextArea(3, 24);
    private final JPanel reviewStrategies = new JPanel(new BorderLayout());
    private final DefaultTableModel model = new DefaultTableModel(new String[]{"纳入/重跑", "方法", "状态", "轮次", "结果", "JUnit", "行 / 分支覆盖", "修复 / 补测", "业务类", "交付"}, 0) {
        @Override public Class<?> getColumnClass(int column) { return column == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int row, int column) {
            if (column != 0 || collecting) return false;
            if (session == null) return false;
            if (displayed == null || row >= rows.size()) return false;
            var item = rows.get(row);
            return item.status().canRetry() || item.status() == BatchItemStatus.RUNNING && item.hasResult();
        }
    };
    private final JBTable table = new JBTable(model);
    private final ReportDisclosurePanel guidancePanel;
    private final BatchArchiveQueue archives = new BatchArchiveQueue();
    private final BatchReportArchive.Writer archiveWriter = new BatchReportArchive.Writer();
    private List<BatchTarget> targets = List.of();
    private TestStrategySelection strategies = TestStrategySelection.defaults();
    private BatchSession session;
    private volatile String currentSessionId;
    private BatchSnapshot displayed;
    private long shownRevision = -1;
    private long collectionSequence;
    private long startSequence;
    private long archiveSequence;
    private long reportRevision;
    private final javax.swing.Timer reviewCheckpoint = new javax.swing.Timer(750, e -> requestCheckpointArchive(false));
    private long archivedSessionRevision = -1;
    private BatchStatus archivedSessionStatus;
    private boolean archivedSessionPreserved;
    private boolean reviewChanged;
    private boolean archiveFailed;
    private volatile boolean disposed;
    private boolean collecting;
    private boolean starting;
    private boolean archiving;
    private boolean syncing;
    private boolean modelGuidanceAvailable = true;
    private final java.util.concurrent.atomic.AtomicReference<BatchSnapshot> pendingSnapshot = new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean snapshotQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final Set<String> changedSources = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean invalidationQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final Disposable documentLifetime = com.intellij.openapi.util.Disposer.newDisposable("UnitMind batch source snapshots");
    private Path reportPath;

    public BatchToolWindowPanel(Project project, BiConsumer<BatchTarget, GenerationResult> onReview) {
        this(project, onReview, config -> new BatchGenerationProcessor(project, config));
    }

    BatchToolWindowPanel(Project project, BiConsumer<BatchTarget, GenerationResult> onReview,
                         Function<com.casc.unittestagent.llm.LlmConfig, BatchProcessor> processors) {
        super(new BorderLayout(0, 6)); this.project = project; this.onReview = onReview; this.processors = processors;
        setBorder(JBUI.Borders.empty(8));
        summary.setEditable(false);summary.setOpaque(false);summary.setLineWrap(true);summary.setWrapStyleWord(true);summary.setFont(new JLabel().getFont());
        feedback.setEditable(false); feedback.setOpaque(false); feedback.setLineWrap(true); feedback.setWrapStyleWord(true);
        feedback.setFont(summary.getFont());
        feedback.setForeground(com.intellij.util.ui.UIUtil.getContextHelpForeground());
        UnitMindUi.primary(start);
        UnitMindUi.primary(review);
        UnitMindUi.primary(archive);
        var top = new JPanel(new BorderLayout(0, 4));
        var buttons = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 2));
        var heading = new JPanel(new BorderLayout());
        var title = new JLabel("批量生成"); title.setFont(title.getFont().deriveFont(Font.BOLD));
        heading.add(title, BorderLayout.WEST);
        var navigation = new JPanel(new UnitMindWrapLayout(FlowLayout.RIGHT, 4, 0));
        singleMethod.setVisible(false); navigation.add(singleMethod);
        var globalActions = new JPanel(); globalActions.setVisible(false);
        globalActions.add(restoreReview);
        globalActions.add(tableDetails);
        navigation.add(new ReportActionsButton("更多", globalActions)); navigation.add(globalActions);
        heading.add(navigation, BorderLayout.EAST);
        buttons.add(choose); buttons.add(start); buttons.add(pause); buttons.add(cancel); buttons.add(archive);
        var headingAndActions = new JPanel(new BorderLayout(0, 6));
        headingAndActions.add(heading, BorderLayout.NORTH); headingAndActions.add(buttons, BorderLayout.CENTER);
        top.add(headingAndActions, BorderLayout.NORTH);
        var status = new JPanel(new BorderLayout(0, 4));
        status.add(summary, BorderLayout.NORTH); status.add(progress, BorderLayout.SOUTH);
        progress.setStringPainted(true); progress.setVisible(false);
        top.add(status, BorderLayout.CENTER);
        var options = new JPanel(); options.setLayout(new BoxLayout(options, BoxLayout.Y_AXIS));
        var limits = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 2));
        limits.add(new JLabel("并发")); limits.add(concurrency); limits.add(new JLabel("后台生成与 JUnit 验证"));
        options.add(limits);
        options.add(UnitMindUi.description("扫描生产源码，跳过测试、生成目录、private 方法和访问器。"));
        rangeNotes.setEditable(false); rangeNotes.setLineWrap(true); rangeNotes.setWrapStyleWord(true);
        options.add(new ReportDisclosurePanel("收集范围与跳过说明", new JScrollPane(rangeNotes), false));
        top.add(new ReportDisclosurePanel("批量设置", options, false), BorderLayout.SOUTH);
        add(top, BorderLayout.NORTH);

        table.setRowHeight(JBUI.scale(46));
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, JBUI.scale(1)));
        table.setToolTipText("双击或按 Enter 审阅；勾选同类方法后可预览交付。");
        int[] widths = {34, 240, 110, 54, 300, 110, 160, 100, 220, 160};
        for (int i = 0; i < widths.length; i++) {
            var column = table.getColumnModel().getColumn(i);
            column.setPreferredWidth(JBUI.scale(widths[i]));
            queueColumns.add(column);
        }
        queueColumns.get(0).setHeaderValue("选");
        queueColumns.get(0).setMaxWidth(JBUI.scale(38));
        queueColumns.get(0).setMinWidth(JBUI.scale(30));
        queueColumns.get(1).setCellRenderer(new TaskCellRenderer());
        configureQueueColumns();
        tableDetails.addActionListener(event -> { fullColumns = !fullColumns; configureQueueColumns(); });
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent event) {
                if (event.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(event)
                        && table.rowAtPoint(event.getPoint()) >= 0 && table.columnAtPoint(event.getPoint()) > 0
                        && review.isEnabled()) review.doClick();
            }
        });
        table.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "unitmind.review");
        table.getActionMap().put("unitmind.review", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent event) {
                if (review.isEnabled()) review.doClick();
            }
        });
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setPreferredSize(new Dimension(0, 26));
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getSelectionModel().addListSelectionListener(event -> { if (!syncing && !event.getValueIsAdjusting()) showSelection(); });
        model.addTableModelListener(event -> {
            if (!syncing) {
                for (int i = 0; i < rows.size(); i++) {
                    String id = rows.get(i).target().id();
                    if (Boolean.TRUE.equals(model.getValueAt(i, 0))) checkedIds.add(id); else checkedIds.remove(id);
                }
                updateControls();
            }
        });
        details.setEditable(false); details.setLineWrap(true); details.setWrapStyleWord(true); details.setRows(5);
        var body = new JPanel(new BorderLayout(0, 4));
        var queueScroll = new JScrollPane(table); queueScroll.setColumnHeaderView(table.getTableHeader());
        classes.addItem("全部类");
        classes.addActionListener(event -> { if (!syncing) refreshFilter(); });
        search.getEmptyText().setText("搜索类、方法或路径");
        search.setToolTipText("仅筛选列表；保留其他结果与勾选，不改变生成范围。");
        search.getAccessibleContext().setAccessibleName("搜索批量任务");
        search.getDocument().addDocumentListener(new com.intellij.ui.DocumentAdapter() {
            @Override protected void textChanged(javax.swing.event.DocumentEvent event) {
                if (!syncing) refreshFilter();
            }
        });
        var filters = new JPanel(new BorderLayout(0, 2));
        var inputs = new JPanel(new GridLayout(0, 1, 0, 4));
        inputs.add(search); inputs.add(classes);
        filters.add(inputs, BorderLayout.NORTH);
        var selectionActions = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 2));
        selectionActions.add(toggleAll);
        selectionActions.add(checkedCount);
        filters.add(selectionActions, BorderLayout.SOUTH);
        body.add(filters, BorderLayout.NORTH);
        body.add(queueScroll, BorderLayout.CENTER);
        var selected = new JPanel(new BorderLayout(0, 4));
        resultActions.add(review); resultActions.add(deliver);
        var secondaryActions = new JPanel(); secondaryActions.setVisible(false); secondaryActions.add(measure);
        resultActions.add(new ReportActionsButton("更多", secondaryActions)); resultActions.add(secondaryActions);
        selected.add(resultActions, BorderLayout.NORTH);
        selected.add(new ReportDisclosurePanel("所选任务详情", new JScrollPane(details), false), BorderLayout.CENTER);
        body.add(selected, BorderLayout.SOUTH);
        queueCards.add(new UnitMindEmptyStatePanel("从源码开始生成测试",
                "选择 Java 文件或目录，确认范围后开始。完成一个方法，就可以打开审阅并验证。",
                "选择 Java 文件或目录", this::chooseSources), "empty");
        queueCards.add(body, "queue"); add(queueCards, BorderLayout.CENTER);

        guidance.setLineWrap(true); guidance.setWrapStyleWord(true);
        guidance.setToolTipText("补充业务约束、边界值或断言依据；只改变勾选重跑的结果。");
        var guide = new JPanel(new BorderLayout(0, 4)); guide.add(new JScrollPane(guidance), BorderLayout.CENTER);
        resetReviewStrategies();
        guide.add(reviewStrategies, BorderLayout.NORTH);
        guide.add(resume, BorderLayout.SOUTH);
        guidancePanel = new ReportDisclosurePanel("定向重跑与指导", guide, false);
        var bottom = new JPanel(new BorderLayout(0, 4));
        bottom.add(guidancePanel, BorderLayout.CENTER); bottom.add(feedback, BorderLayout.SOUTH); add(bottom, BorderLayout.SOUTH);
        ReportDisclosurePanel.alignContentLeft(options);

        choose.addActionListener(event -> chooseSources());
        start.addActionListener(event -> startBatch());
        measure.addActionListener(event -> measureSelected());
        toggleAll.setToolTipText("只更改当前列表中可勾选的任务，保留其他类的勾选。");
        toggleAll.addActionListener(event -> toggleVisibleSelection());
        restoreReview.addActionListener(event -> restoreReview());
        pause.addActionListener(event -> { if (session != null) session.pause(); });
        cancel.addActionListener(event -> {
            if (session != null) {
                session.cancel();
                requestCheckpointArchive(true);
            }
        });
        resume.addActionListener(event -> continueBatch());
        review.addActionListener(event -> reviewSelected());
        deliver.addActionListener(event -> deliverSelected());
        archive.addActionListener(event -> {
            if (archiveFailed) requestCheckpointArchive(true);
            else openArchive();
        });
        com.intellij.openapi.util.Disposer.register(project, documentLifetime);
        com.intellij.openapi.editor.EditorFactory.getInstance().getEventMulticaster().addDocumentListener(
                new com.intellij.openapi.editor.event.DocumentListener() {
                    @Override public void documentChanged(@NotNull com.intellij.openapi.editor.event.DocumentEvent event) {
                        var file = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(event.getDocument());
                        if (disposed || file == null) return;
                        changedSources.add(file.getPath());
                        if (!invalidationQueued.compareAndSet(false, true)) return;
                        ApplicationManager.getApplication().invokeLater(() -> {
                            invalidationQueued.set(false);
                            if (disposed || project.isDisposed()) return;
                            var paths = new HashSet<>(changedSources); changedSources.removeAll(paths);
                            invalidateSources(paths);
                        });
                    }
                }, documentLifetime);
        updateControls();
    }

    private void configureQueueColumns() {
        var columns = table.getColumnModel();
        while (columns.getColumnCount() > 0) columns.removeColumn(columns.getColumn(0));
        int[] shown = fullColumns ? new int[]{0, 1, 2, 5, 6, 9, 3, 4, 7, 8} : new int[]{0, 1, 2};
        for (int index : shown) columns.addColumn(queueColumns.get(index));
        table.setAutoResizeMode(fullColumns ? JTable.AUTO_RESIZE_OFF : JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        tableDetails.setText(fullColumns ? "切换精简列表" : "显示完整列");
        tableDetails.setToolTipText("精简列表突出方法与状态；完整列可横向查看运行、覆盖和交付信息。");
    }

    private boolean matchesFilter(BatchTarget target) {
        String group = (String) classes.getSelectedItem();
        if (group != null && !"全部类".equals(group) && !classKey(target).equals(group)) return false;
        String query = search.getText().strip().toLowerCase(Locale.ROOT);
        return query.isEmpty() || (target.displayName() + " " + target.methodSignature() + " " + target.sourcePath())
                .toLowerCase(Locale.ROOT).contains(query);
    }

    private void refreshFilter() {
        if (displayed != null) renderRows();
        else {
            syncing = true;
            try {
                model.setRowCount(0);
                for (var target : targets) if (matchesFilter(target))
                    model.addRow(new Object[]{false, target.displayName(), "待开始", "0", target.sourcePath()});
            } finally { syncing = false; }
        }
        updateControls();
    }

    private final class TaskCellRenderer extends JPanel implements javax.swing.table.TableCellRenderer {
        private final JLabel title = new JLabel();
        private final JLabel evidence = new JLabel();
        private TaskCellRenderer() {
            super(new BorderLayout(0, 2));
            setBorder(JBUI.Borders.empty(4, 6));
            evidence.setFont(evidence.getFont().deriveFont(evidence.getFont().getSize2D() - 1));
            add(title, BorderLayout.NORTH); add(evidence, BorderLayout.SOUTH);
        }
        @Override public void paint(Graphics graphics) {
            // CellRendererPane also paints offscreen, where Swing validation may not lay out child labels.
            doLayout();
            super.paint(graphics);
        }
        @Override public Component getTableCellRendererComponent(JTable table, Object value,
                boolean selected, boolean focused, int row, int column) {
            title.setText(Objects.toString(value, ""));
            Object junit = model.getValueAt(row, 5), coverage = model.getValueAt(row, 6);
            evidence.setText(junit == null ? "等待生成" : ("NOT_RUN".equals(junit) ? "JUnit 未运行" : "JUnit " + junit)
                    + (coverage == null ? "" : " · " + coverage));
            title.setForeground(selected ? table.getSelectionForeground() : table.getForeground());
            evidence.setForeground(selected ? table.getSelectionForeground() : com.intellij.util.ui.UIUtil.getContextHelpForeground());
            setBackground(selected ? table.getSelectionBackground() : table.getBackground());
            setToolTipText(title.getText() + " · " + evidence.getText());
            setBorder(focused ? javax.swing.BorderFactory.createCompoundBorder(
                    javax.swing.BorderFactory.createLineBorder(table.getSelectionBackground()), JBUI.Borders.empty(3, 5))
                    : JBUI.Borders.empty(4, 6));
            return this;
        }
    }

    private void chooseSources() {
        var descriptor = new FileChooserDescriptor(true, true, false, false, false, true);
        descriptor.setTitle("选择批量生成范围");
        descriptor.setDescription("扫描后检查范围与测试目标，再开始生成。最多 500 个方法。");
        FileChooser.chooseFiles(descriptor, project, null, files -> loadSources(files));
    }

    public void loadSources(Collection<VirtualFile> sources) {
        if (disposed || project.isDisposed() || collecting || archiving) return;
        if (session != null && !terminal(session.snapshot().status())) {
            feedback.setText("当前批次尚未结束；可继续指导，或先取消再选择新的范围。"); return;
        }
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments();
        collecting = true; long sequence = ++collectionSequence; updateControls();
        feedback.setText("正在扫描生产源码与可生成方法…");
        new Task.Backgroundable(project, "扫描批量测试生成范围", true) {
            private BatchTargetCollector.CollectionResult found;
            private String error;
            @Override public void run(@NotNull ProgressIndicator indicator) {
                try { found = new BatchTargetCollector().collectDetailed(project, sources, () -> indicator.isCanceled() || disposed); }
                catch (com.intellij.openapi.progress.ProcessCanceledException cancellation) { throw cancellation; }
                catch (Exception failure) { error = failure.getMessage(); }
            }
            @Override public void onSuccess() {
                if (disposed || sequence != collectionSequence) return;
                collecting = false;
                if (error != null) feedback.setText("扫描未完成：" + error);
                else {
                    try {
                        setTargets(found.targets());
                        rangeNotes.setText(String.join("\n", found.skipped()));
                        rangeNotes.setCaretPosition(0);
                        if (!found.skipped().isEmpty()) summary.setText(summary.getText() + "（跳过说明 " + found.skipped().size() + " 条）");
                    } catch (IllegalStateException unavailable) {
                        feedback.setText(unavailable.getMessage());
                    }
                }
                updateControls();
            }
            @Override public void onCancel() {
                if (disposed || sequence != collectionSequence) return;
                collecting = false; feedback.setText("已取消扫描。"); updateControls();
            }
            @Override public void onThrowable(@NotNull Throwable failure) {
                if (disposed || sequence != collectionSequence) return;
                collecting = false; feedback.setText("扫描未完成：" + failure.getMessage()); updateControls();
            }
        }.queue();
    }

    /** Used by collection and UI integration tests; callers supply the precise frozen source identities. */
    public void setTargets(List<BatchTarget> found) {
        if (session != null && !terminal(session.snapshot().status())) throw new IllegalStateException("请先结束当前批次");
        if (session != null && archiving) throw new IllegalStateException("正在保存批次检查点，请稍后选择范围。");
        closeSession();
        startSequence++;
        starting = false;
        session = null; currentSessionId = null; displayed = null; shownRevision = -1; reportPath = null; archiveFailed = false;
        targets = List.copyOf(found); rows.clear(); checkedIds.clear(); deliveredAttempts.clear();notifiedVersions.clear(); syncing = true; model.setRowCount(0);
        for (var target : targets) model.addRow(new Object[]{false, target.displayName(), "待开始", "0", target.sourcePath()});
        resetReviewStrategies();
        guidancePanel.setExpanded(false);
        classes.removeAllItems(); classes.addItem("全部类");
        targets.stream().map(BatchToolWindowPanel::classKey).distinct().sorted().forEach(classes::addItem);
        search.setText("");
        syncing = false; summary.setText("已发现 " + targets.size() + " 个方法，检查测试目标后开始。");
        feedback.setText(targets.isEmpty() ? "范围内没有符合条件的方法；请选择项目生产源码。" : "后台生成并验证；完成即可审阅，按类勾选交付。");
        updateControls();
    }

    private void startBatch() {
        if (starting || targets.isEmpty() || !validGuidance()) return;
        var settings = LlmConfigManager.loadSettings();
        var frozenTargets = targets;
        var frozenStrategies = strategies;
        int parallelism = (Integer) concurrency.getValue();
        String frozenGuidance = guidance.getText().strip();
        long request = ++startSequence;
        java.util.function.Consumer<com.casc.unittestagent.llm.LlmConfig> begin = configuration -> {
            if (disposed || project.isDisposed() || request != startSequence) return;
            starting = false;
            modelGuidanceAvailable = configuration.isEnabled();
            try {
                var batch = new BatchSession(frozenTargets, parallelism, frozenStrategies, frozenGuidance,
                        processors.apply(configuration), this::receive);
                attachSession(batch);
                batch.start();
            } catch (RuntimeException failure) {
                feedback.setText("未启动：" + failure.getMessage());
            }
            updateControls();
        };
        if (!settings.isEnabled()) {
            begin.accept(settings);
            return;
        }
        starting = true;
        feedback.setText("正在读取模型凭据...");
        updateControls();
        var app = ApplicationManager.getApplication();
        app.executeOnPooledThread(() -> {
            try {
                var configuration = LlmConfigManager.forGeneration(settings);
                app.invokeLater(() -> begin.accept(configuration));
            } catch (RuntimeException failure) {
                app.invokeLater(() -> {
                    if (disposed || project.isDisposed() || request != startSequence) return;
                    starting = false;
                    feedback.setText("未启动：无法读取模型凭据，请检查 IDEA 密码存储。");
                    updateControls();
                });
            }
        });
    }

    /** Session injection keeps Swing tests on the real scheduler without making model/API requests. */
    public void attachSession(BatchSession batch) {
        if (session != null && archiving) throw new IllegalStateException("正在保存批次检查点，请稍后开始新批次。");
        closeSession();
        startSequence++;
        starting = false;
        checkedIds.clear(); deliveredAttempts.clear(); readyFingerprint = ""; rows.clear();notifiedVersions.clear();
        session = batch; currentSessionId = batch.snapshot().id();
        if (reviewStore != null) reviewStore.protectBatch(currentSessionId);
        targets = batch.snapshot().items().stream().map(BatchItemSnapshot::target).toList();
        displayed = null; shownRevision = -1; reportPath = null; reportRevision = 0; archiveFailed = false;
        archivedSessionRevision = -1; archivedSessionStatus = null; archivedSessionPreserved = false;
        showSnapshot(batch.snapshot());
    }

    private void receive(BatchSnapshot snapshot) {
        if (!snapshot.id().equals(currentSessionId)) return;
        pendingSnapshot.accumulateAndGet(snapshot, (previous, next) ->
                previous == null || !previous.id().equals(next.id()) || next.revision() > previous.revision() ? next : previous);
        if (!snapshotQueued.compareAndSet(false, true)) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            snapshotQueued.set(false);
            var latest = pendingSnapshot.getAndSet(null);
            if (!disposed && !project.isDisposed() && latest != null && latest.id().equals(currentSessionId))
                showSnapshot(latest);
        });
    }

    public void showSnapshot(BatchSnapshot snapshot) {
        if (disposed || snapshot.revision() <= shownRevision) return;
        if (displayed != null && !displayed.id().equals(snapshot.id())) return;
        shownRevision = snapshot.revision();
        var previous = displayed; displayed = snapshot;
        for (var item : snapshot.items())
            if (item.status() == BatchItemStatus.STALE) checkedIds.remove(item.target().id());
        if (reviewStore != null && session != null) for (var item : snapshot.items()) {
            if (!item.hasResult() || item.status() == BatchItemStatus.STALE) continue;
            String targetId = item.target().id();
            long version = item.candidate().revision();
            if (Objects.equals(notifiedVersions.put(targetId, version), version)) continue;
            var result = session.result(targetId);
            if (result == null || result.getCoverageReport().getStatus() == CoverageStatus.NOT_RUN
                    || result.getCoverageReport().getStatus() == CoverageStatus.RUNNING) continue;
            reviewStore.updateEvidence(reviewKey(item.target()), result);
            evidenceUpdates.accept(item.target(), result);
        }
        String selectedClass = (String) classes.getSelectedItem();
        syncing = true; classes.removeAllItems(); classes.addItem("全部类");
        snapshot.items().stream().map(item -> classKey(item.target())).distinct().sorted().forEach(classes::addItem);
        if (selectedClass != null) classes.setSelectedItem(selectedClass);
        if (classes.getSelectedIndex() < 0) classes.setSelectedIndex(0);
        syncing = false; renderRows();
        summary.setText("第 " + snapshot.wave() + " 轮 · 已处理 " + snapshot.completedCount() + "/" + snapshot.items().size()
                + " · 运行 " + snapshot.activeCount() + " · 等待 " + snapshot.queuedCount());
        if (snapshot.status() == BatchStatus.COMPLETED) {
            updateCompletionSummary();
        }
        feedback.setText((modelGuidanceAvailable ? "" : "规则模式：自然语言指导仅作备注；策略可生效。")
                + state(snapshot.status()) + (snapshot.pauseReason().isBlank() ? "" : "：" + snapshot.pauseReason()));
        if (snapshot.status() == BatchStatus.AWAITING_REVIEW
                && (previous == null || previous.status() != BatchStatus.AWAITING_REVIEW)) guidancePanel.setExpanded(true);
        String readyKey = snapshot.items().stream().filter(BatchItemSnapshot::hasResult)
                .map(item -> item.target().id() + ":" + item.attempt() + ":" + item.candidateCodeHash()).collect(java.util.stream.Collectors.joining("|"));
        boolean newRevision = !readyKey.equals(readyFingerprint); readyFingerprint = readyKey;
        if (checkpoint(snapshot.status()) || previous == null || snapshot.completedCount() > previous.completedCount() || newRevision) {
            requestCheckpointArchive(false);
        }
        showSelection(); updateControls();
    }

    static String classKey(BatchTarget target) {
        String signature = target.methodSignature(); int hash = signature.indexOf('#');
        return target.sourcePath() + " · " + (hash < 0 ? signature : signature.substring(0, hash));
    }

    private void renderRows() {
        var selected = selectedItem();
        String selectedId = selected == null ? "" : selected.target().id();
        var next = displayed.items().stream().filter(item -> matchesFilter(item.target()))
                .sorted(Comparator.comparing(item -> classKey(item.target())))
                .map(this::reviewedItem).toList();
        boolean sameOrder = rows.size() == next.size();
        for (int i = 0; sameOrder && i < rows.size(); i++) {
            sameOrder = rows.get(i).target().id().equals(next.get(i).target().id());
        }
        syncing = true;
        try {
            if (sameOrder) {
                for (int i = 0; i < next.size(); i++) {
                    var item = next.get(i);
                    if (!item.equals(rows.get(i)) || !Objects.equals(model.getValueAt(i, 9), deliveryLabel(item))) {
                        updateRow(i, item);
                    }
                }
            } else {
                model.setRowCount(0);
                rows.clear();
                for (var item : next) {
                    rows.add(item);
                    model.addRow(rowValues(item));
                }
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).target().id().equals(selectedId)) table.setRowSelectionInterval(i, i);
                }
            }
        } finally { syncing = false; }
        if (table.getSelectedRow() < 0) {
            for (int row = 0; row < rows.size(); row++) {
                var item = rows.get(row);
                if (item.hasResult() && item.status() != BatchItemStatus.STALE && item.status() != BatchItemStatus.QUEUED) {
                    table.setRowSelectionInterval(row, row);
                    break;
                }
            }
        }
        showSelection();
        if (displayed.status() == BatchStatus.COMPLETED) updateCompletionSummary();
    }

    private void updateRow(int row, BatchItemSnapshot item) {
        rows.set(row, item);
        Object[] values = rowValues(item);
        for (int column = 0; column < values.length; column++) {
            if (!Objects.equals(model.getValueAt(row, column), values[column])) model.setValueAt(values[column], row, column);
        }
    }

    private String deliveryLabel(BatchItemSnapshot item) {
        boolean committed = Objects.equals(deliveredAttempts.get(item.target().id()), deliveryKey(item))
                || reviewStore != null && !item.candidateCodeHash().isBlank()
                && item.candidateCodeHash().equals(reviewStore.committedHash(keyFor(item.target())));
        return committed ? "本次版本已写入"
                : deliveredAttempts.containsKey(item.target().id()) ? "已有版本写入 · 当前待交付" : "待审阅 / 交付";
    }

    private Object[] rowValues(BatchItemSnapshot item) {
        String status = item.status() == BatchItemStatus.RUNNING
                ? (item.hasResult() ? "可审阅 · " : "") + phase(item.phase()) : item.status().label();
        return new Object[]{checkedIds.contains(item.target().id()), item.target().displayName(), status,
                String.valueOf(item.attempt()), item.message(), junitCell(item),
                rate(item.lineCoverage(), item.coverageStatus()) + " / " + rate(item.branchCoverage(), item.coverageStatus()),
                item.repairRounds() + " / " + item.explorationRounds(), classKey(item.target()), deliveryLabel(item)};
    }
    private void updateCompletionSummary() {
        if(displayed==null)return;
        var items=displayed.items().stream().map(this::reviewedItem).toList();
        long runnable=items.stream().filter(i->i.junitStatus()==ClassJUnitStatus.PASSED).count();
        long covered=items.stream().filter(i->i.status()==BatchItemStatus.VERIFIED).count();
        long gaps=items.stream().filter(i->i.status()==BatchItemStatus.BELOW_TARGET).count();
        summary.setText("全批次已处理 "+items.size()+" · 可运行 "+runnable+" · 覆盖达标 "+covered+" · 覆盖不足 "+gaps+" · 其他待处理 "+(items.size()-covered-gaps));
        summary.setToolTipText(summary.getText());
    }

    private void deliverSelected() {
        if (session == null || displayed == null) return;
        try {
            var selected = displayed.items().stream().map(this::reviewedItem).filter(item -> checkedIds.contains(item.target().id())).toList();
            if (selected.isEmpty()) throw new IllegalStateException("请勾选同一业务类中已完成的方法。");
            String key = classKey(selected.get(0).target());
            var drafts = new ArrayList<com.casc.unittestagent.service.batch.ClassDeliveryService.Draft>();
            for (var item : selected) {
                if (!key.equals(classKey(item.target()))) throw new IllegalStateException("一次交付请选择同一业务类的方法。");
                if (!item.hasResult() || item.status() == BatchItemStatus.STALE || item.status() == BatchItemStatus.QUEUED)
                    throw new IllegalStateException("所选方法尚未完成或已失效。其他正在生成的方法可以暂不勾选。");
                if (reviewStore != null && reviewStore.busy(reviewKey(item.target()))) throw new IllegalStateException("所选审阅正在验证，请等待完成。");
                drafts.add(new com.casc.unittestagent.service.batch.ClassDeliveryService.Draft(item.target(),
                        selectedResult(item.target())));
            }
            String batchId = displayed.id();
            var classTargets = targets.stream().filter(target -> key.equals(classKey(target))).toList();
            var attempts = new HashMap<String, String>();
            var hashes = new HashMap<String, String>();
            for (var draft : drafts) {
                var item = selected.stream().filter(i -> i.target().id().equals(draft.target().id())).findFirst().orElseThrow();
                String hash = com.casc.unittestagent.util.CodeFingerprint.sha256(draft.result().getGeneratedTestFile().getContent());
                hashes.put(item.target().id(), hash);
                attempts.put(item.target().id(), item.attempt() + ":" + hash);
            }
            ClassDeliveryPanel.open(project, drafts, groups -> {
                boolean visible = !disposed && batchId.equals(currentSessionId);
                int intact = 0;
                for (var target : classTargets) {
                    String id = target.id();
                    var update = groups.receiptUpdate(ClassDeliveryService.groupName(target), hashes.get(id));
                    if (update.isEmpty()) continue;
                    String hash = update.get();
                    boolean matches = !hash.isEmpty();
                    if (matches) intact++;
                    var review = new BatchReviewStore.Key(batchId, id, target.sourceHash());
                    if (reviewStore != null && !project.isDisposed() && !hash.equals(reviewStore.committedHash(review)))
                        reviewStore.committed(review, hash);
                    if (visible && (hashes.containsKey(id) || deliveredAttempts.containsKey(id)))
                        deliveredAttempts.put(id, matches ? attempts.get(id) : "");
                }
                if (visible) {
                    renderRows();
                    feedback.setText("完整测试类已验证并写入。保留完整草稿的方法 " + intact + " / " + drafts.size() + "。");
                }
            });
        } catch (Exception failure) { feedback.setText("无法准备交付：" + failure.getMessage()); }
    }

    private List<Integer> selectableRows() {
        return java.util.stream.IntStream.range(0, rows.size())
                .filter(row -> model.isCellEditable(row, 0)).boxed().toList();
    }

    private boolean allChecked(List<Integer> selectable) {
        return !selectable.isEmpty() && selectable.stream().allMatch(row -> checkedIds.contains(rows.get(row).target().id()));
    }

    private void toggleVisibleSelection() {
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) return;
        var selectable = selectableRows();
        boolean check = !allChecked(selectable);
        syncing = true;
        try {
            for (int row : selectable) {
                String id = rows.get(row).target().id();
                if (check) checkedIds.add(id); else checkedIds.remove(id);
                model.setValueAt(check, row, 0);
            }
        } finally {
            syncing = false;
        }
        updateControls();
    }

    private String measurementClass() {
        String selectedClass = (String) classes.getSelectedItem();
        if (!"全部类".equals(selectedClass)) return selectedClass;
        var focused = selectedItem();
        return focused == null ? null : classKey(focused.target());
    }

    private void measureSelected() {
        if (session == null || displayed == null || reviewStore == null || !measuring.isEmpty()) return;
        String owner = measurementClass();
        if (checkedIds.isEmpty() && owner == null) return;
        var jobs = new ArrayList<com.casc.unittestagent.service.batch.ClassDeliveryService.Draft>();
        String batchId = displayed.id();
        try {
            for (var item : displayed.items()) if ((checkedIds.isEmpty() ? classKey(item.target()).equals(owner) : checkedIds.contains(item.target().id()))
                    && item.hasResult() && item.status()!=BatchItemStatus.QUEUED && item.status()!=BatchItemStatus.STALE) {
                if (reviewStore.busy(reviewKey(item.target()))) throw new IllegalStateException("所选方法正在审阅验证，请稍后测量。");
                var selected = selectedResult(item.target());
                if(selected!=null && selected.getGeneratedTestFile()!=null && !selected.getGeneratedTestFile().getContent().isBlank())
                    jobs.add(new com.casc.unittestagent.service.batch.ClassDeliveryService.Draft(item.target(),selected));
            }
        } catch(Exception error) { feedback.setText(error.getMessage()); return; }
        if(jobs.isEmpty()) { feedback.setText("所选范围没有可测量草稿。");return; }
        var config = com.casc.unittestagent.coverage.CoverageConfigManager.load();
        for(var job:jobs) {
            var key=reviewKey(job.target());
            if(!reviewStore.contains(key))reviewStore.select(key,job.result(),false);
            measuring.add(job.target().id());
        }
        feedback.setText("已冻结 "+jobs.size()+" 份草稿，正在测量；可继续审阅，修改后的文本不会被旧结果替换。"); updateControls();
        new Task.Backgroundable(project,"测量所选测试覆盖率",true) {
            private final Map<BatchTarget, GenerationResult> results=new LinkedHashMap<>();
            @Override public void run(@NotNull ProgressIndicator indicator) {
                for(var job:jobs) {
                    indicator.checkCanceled();
                    if(!BatchTargetCollector.isCurrent(project,job.target()))continue;
                    var source=com.intellij.openapi.application.ReadAction.compute(()-> {
                        var file=BatchTargetCollector.resolveSource(project,job.target().sourcePath());
                        return file==null?null:com.intellij.psi.PsiManager.getInstance(project).findFile(file);
                    });
                    if(source==null)continue;
                    var result=com.casc.unittestagent.service.CandidateMeasurementService.measure(new com.casc.unittestagent.service.UnitTestGenerationService(),
                            config,project,source,job.result(),()->disposed||indicator.isCanceled(),(text,fraction)->indicator.setText(text));
                    if(BatchTargetCollector.isCurrent(project,job.target()))results.put(job.target(),result);
                }
            }
            private void apply(String message) {
                for(var job:jobs)measuring.remove(job.target().id());
                if(disposed)return;
                for(var entry:results.entrySet()) {
                    var key=new com.casc.unittestagent.service.batch.BatchReviewStore.Key(batchId,entry.getKey().id(),entry.getKey().sourceHash());
                    if(reviewStore.updateEvidence(key,entry.getValue()) && batchId.equals(currentSessionId))evidenceUpdates.accept(entry.getKey(),entry.getValue());
                }
                refreshReviewedDrafts(); feedback.setText(message); updateControls();
            }
            @Override public void onSuccess(){apply("测量完成 "+results.size()+" / "+jobs.size()+" 份；详情可查看覆盖缺口和不可用原因。");}
            @Override public void onCancel(){apply("测量已取消，已完成的结果保留。");}
            @Override public void onThrowable(@NotNull Throwable error){apply("测量异常："+error.getMessage()+"；草稿保留。");}
        }.queue();
    }
    private void restoreReview() {
        if(reviewStore==null)return;
        restoreReview.setEnabled(false);
        new Task.Backgroundable(project,"读取审阅草稿",true) {
            private java.util.List<com.casc.unittestagent.service.batch.BatchReviewStore.SavedReview> saved=List.of();
            @Override public void run(@NotNull ProgressIndicator indicator) {
                try { saved=reviewStore.savedReviews(() -> indicator.isCanceled() || disposed); }
                catch (java.util.concurrent.CancellationException cancelled) { throw new com.intellij.openapi.progress.ProcessCanceledException(); }
                indicator.checkCanceled();
            }
            @Override public void onSuccess(){
                if(disposed)return;restoreReview.setEnabled(true);
                String error = reviewStore.persistenceError();
                if(!error.isBlank()) feedback.setText(error);
                if(saved.isEmpty()){if(error.isBlank()) feedback.setText("暂无可恢复草稿。");return;}
                var dialog = new com.casc.unittestagent.ui.ReviewHistoryDialog(project, saved);
                if (dialog.showAndGet() && dialog.selected() != null) restoreAction.accept(dialog.selected());
            }
            @Override public void onCancel(){if(!disposed)restoreReview.setEnabled(true);}
            @Override public void onThrowable(@NotNull Throwable error){if(!disposed){restoreReview.setEnabled(true);feedback.setText("读取草稿失败："+error.getMessage());}}
        }.queue();
    }

    private void continueBatch() {
        if (session == null) return;
        if (!validGuidance()) return;
        if (!archives.canRetry()) {
            feedback.setText("正在保存批次检查点，请稍后继续。");
            return;
        }
        if (table.isEditing() && !table.getCellEditor().stopCellEditing()) return;
        var retry = new LinkedHashSet<String>();
        for (var item : displayed.items()) if (checkedIds.contains(item.target().id()) && item.status().canRetry())
            retry.add(item.target().id());
        if (displayed.status() == BatchStatus.COMPLETED && retry.isEmpty()) {
            feedback.setText("本批次已完成；请勾选需要按新指导重跑的方法。"); return;
        }
        // Preserve the selected result before its attempt is replaced by a retry.
        requestCheckpointArchive(true);
        try { if (session.snapshot().status() == BatchStatus.RUNNING) session.retry(guidance.getText().strip(), strategies, retry);
            else session.resume(guidance.getText().strip(), strategies, retry); }
        catch (IllegalArgumentException | IllegalStateException failure) { feedback.setText(failure.getMessage()); }
    }
    private boolean validGuidance() {
        if (guidance.getText().length() <= 12000) return true;
        feedback.setText("人工指导最多 12000 字符，请精简后继续。"); return false;
    }
    private void resetReviewStrategies() {
        reviewStrategies.removeAll();
        reviewStrategies.add(new TestStrategySelectionPanel(strategies, selected -> {
            strategies = selected; feedback.setText("策略将用于勾选重跑的任务。");
        }, "用于后续重跑", "保留其他结果；只调整本次勾选重跑。"), BorderLayout.CENTER);
        reviewStrategies.revalidate(); reviewStrategies.repaint();
    }
    private void setReviewEnabled(Container parent, boolean enabled) {
        for (var component : parent.getComponents()) {
            component.setEnabled(enabled);
            if (component instanceof Container child) setReviewEnabled(child, enabled);
        }
    }

    private void showSelection() {
        var item = selectedItem();
        details.setText(item == null ? "" : item.target().displayName() + "\n" + item.target().sourcePath()
                + "\n状态：" + item.status().label() + "；编译：" + item.validationStatus() + "；JUnit：" + junitCell(item)
                + "\n阶段：" + phase(item.phase()) + "；覆盖率状态：" + item.coverageStatus()
                + "\n行 / 分支：" + rate(item.lineCoverage(),item.coverageStatus()) + " / " + rate(item.branchCoverage(),item.coverageStatus())
                + "；修复 / 补测轮次：" + item.repairRounds() + " / " + item.explorationRounds()
                + "\n本轮策略：" + item.strategies().summary() + "\n本轮指导：" + item.guidance() + "\n" + item.message());
        details.setCaretPosition(0); updateControls();
    }
    private BatchItemSnapshot selectedItem() {
        int row = table.getSelectedRow();
        return displayed == null || row < 0 || row >= rows.size() ? null : rows.get(row);
    }
    private void reviewSelected() {
        var item = selectedItem(); if (item == null || session == null) return;
        if (!BatchTargetCollector.isCurrent(project, item.target())) {
            session.markStale(item.target().id(), "源码已修改，请重新选择范围后生成。"); return;
        }
        var result = session.result(item.target().id());
        if (result != null && item.status() != BatchItemStatus.STALE) onReview.accept(item.target(), result);
    }
    private void invalidateSources(Set<String> paths) {
        var hashes = new HashMap<String, String>();
        var stale = new ArrayList<String>();
        for (var target : targets) {
            String path = target.sourcePath();
            if (paths.contains(path) && !target.sourceHash().equals(
                    hashes.computeIfAbsent(path, changed -> BatchTargetCollector.currentSourceHash(project, changed))))
                stale.add(target.id());
        }
        if (stale.isEmpty()) return;
        if (session == null) {
            feedback.setText("已选源码发生变化，请重新选择范围后运行。");
            updateControls();
            return;
        }
        session.markStale(stale, "源码已修改，旧结果失效；请重新选择范围。");
    }
    private void requestCheckpointArchive(boolean forcePreserve) {
        if (disposed || session == null) return;
        saveCheckpoint(session.checkpoint(), forcePreserve);
    }

    private void closeSession() {
        reviewCheckpoint.stop();
        if (session != null) {
            // Preserve a terminal/review state even when its UI notification has not run yet.
            var frozen = session.checkpoint();
            if (checkpoint(frozen.snapshot().status())) saveCheckpoint(frozen, false);
            session.close();
            saveCheckpoint(session.checkpoint(), true);
        }
        reviewChanged = false;
    }

    private void saveCheckpoint(BatchSession.Checkpoint frozen, boolean forcePreserve) {
        var source = frozen.snapshot();
        if (source.revision() == archivedSessionRevision && !reviewChanged
                && (!forcePreserve || archivedSessionPreserved)) return;
        boolean preserve = forcePreserve || checkpoint(source.status()) && source.status() != archivedSessionStatus;
        var checkpoint = reviewedCheckpoint(frozen.snapshot());
        var captured = freezeArchiveResults(checkpoint, frozen.results());
        long sequence = ++archiveSequence; archiving = true;
        Path root = archiveRoot();
        try {
            archives.submit(() -> {
                Path saved = null;
                String failure = null;
                try { saved = archiveWriter.write(root, checkpoint, captured); }
                catch (Exception error) {
                    failure = Objects.toString(error.getMessage(), error.getClass().getSimpleName());
                    if (disposed) com.intellij.openapi.diagnostic.Logger.getInstance(BatchToolWindowPanel.class)
                            .warn("批量关闭检查点未归档：" + error.getClass().getSimpleName());
                }
                Path finalSaved = saved;
                String finalFailure = failure;
                ApplicationManager.getApplication().invokeLater(() -> archiveFinished(sequence, checkpoint.id(), finalSaved, finalFailure));
            }, preserve);
        } catch (IllegalStateException unavailable) {
            archivedSessionRevision = -1;
            archiveFinished(sequence, checkpoint.id(), null, unavailable.getMessage());
            return;
        }
        archivedSessionRevision = source.revision();
        archivedSessionStatus = source.status();
        archivedSessionPreserved = preserve;
        reviewChanged = false;
    }

    private void archiveFinished(long sequence, String batchId, Path saved, String failure) {
        if (disposed) return;
        if (sequence == archiveSequence) {
            archiving = false;
            if (batchId.equals(currentSessionId)) {
                archiveFailed = failure != null;
                if (failure == null) {
                    reportPath = saved.getParent();
                } else {
                    archivedSessionRevision = -1;
                    feedback.setText("批次报告保存失败。请使用顶部的「重试保存报告」。\n" + failure);
                }
            }
        }
        updateControls();
    }

    private BatchSnapshot reviewedCheckpoint(BatchSnapshot snapshot) {
        return new BatchSnapshot(snapshot.id(), ++reportRevision, snapshot.status(), snapshot.wave(), snapshot.activeCount(),
                snapshot.queuedCount(), snapshot.completedCount(), snapshot.concurrency(), snapshot.waveSize(), snapshot.guidance(),
                snapshot.strategies(), snapshot.pauseReason(), snapshot.items().stream().map(this::reviewedItem).toList());
    }

    private Map<String, Supplier<GenerationResult>> freezeArchiveResults(BatchSnapshot snapshot,
                                                                           Map<String, Supplier<GenerationResult>> batchResults) {
        var selected = new HashMap<String, Supplier<GenerationResult>>();
        for (var item : snapshot.items()) {
            if (!item.hasResult()) continue;
            var target = item.target();
            var draft = reviewStore == null ? null : reviewStore.freezeSelected(keyFor(target));
            if (draft == null) {
                var override = reviewedDrafts.apply(target);
                draft = override == null ? batchResults.get(target.id()) : () -> BatchResultCopies.copy(override);
            }
            if (draft != null) selected.put(target.id(), draft);
        }
        return Map.copyOf(selected);
    }
    private Path archiveRoot() {
        return Path.of(PathManager.getSystemPath(), "unitmind", "batches",
                com.casc.unittestagent.util.CodeFingerprint.sha256(Objects.toString(project.getBasePath(), project.getName())).substring(0, 16));
    }
    private void openArchive() {
        if (reportPath == null) return;
        var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(reportPath.resolve("report.md"));
        if (file != null) com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(file, true);
    }
    private void updateControls() {
        feedback.setToolTipText(feedback.getText());
        BatchStatus state = session == null ? null : session.status();
        boolean busy = collecting || archiving || starting;
        choose.setEnabled(!busy && (state == null || terminal(state)));
        start.setEnabled(!busy && !targets.isEmpty() && (state == null || terminal(state)));
        boolean hasChecked = !checkedIds.isEmpty();
        boolean hasClass = measurementClass() != null;
        measure.setToolTipText(hasChecked ? "测量已勾选方法的行和分支覆盖率，包括其他类中仍勾选的方法。"
                : "勾选方法后按勾选范围测量。未勾选时，测量所选业务类或高亮行所属类中已有草稿的方法。");
        measure.setEnabled(!collecting && displayed != null && measuring.isEmpty() && session != null && (hasChecked || hasClass));
        var selectable = selectableRows();
        toggleAll.setEnabled(!selectable.isEmpty());
        toggleAll.setText(allChecked(selectable) ? "取消全选当前列表" : "全选当前列表");
        checkedCount.setText("显示 " + model.getRowCount() + "/" + targets.size() + " · 已勾选 " + checkedIds.size());
        pause.setEnabled(!busy && state == BatchStatus.RUNNING);
        cancel.setEnabled(state == BatchStatus.RUNNING || state == BatchStatus.PAUSING || state == BatchStatus.AWAITING_REVIEW);
        boolean retryable = displayed != null && displayed.items().stream().anyMatch(item ->
                checkedIds.contains(item.target().id()) && item.status().canRetry());
        resume.setEnabled(!collecting && archives.canRetry()
                && (state == BatchStatus.AWAITING_REVIEW || state == BatchStatus.COMPLETED || state == BatchStatus.RUNNING && retryable));
        concurrency.setEnabled(!starting && state == null);
        boolean canGuide = !starting && !collecting && (state == null || state == BatchStatus.RUNNING || state == BatchStatus.AWAITING_REVIEW || state == BatchStatus.COMPLETED);
        guidance.setEnabled(canGuide); setReviewEnabled(reviewStrategies, canGuide);
        var selected = selectedItem();
        review.setEnabled(!collecting && selected != null && selected.hasResult() && selected.status() != BatchItemStatus.STALE
                && selected.status() != BatchItemStatus.QUEUED);
        deliver.setEnabled(!collecting && displayed != null && !checkedIds.isEmpty());
        archive.setVisible(state != null);
        archive.setText(archiveFailed ? "重试保存报告" : "打开批次报告");
        archive.setEnabled(archiveFailed ? !archiving : reportPath != null);
        if (archiveFailed) {
            archive.setToolTipText(archiving ? "正在保存批次报告…" : "重新保存当前批次报告");
        } else {
            archive.setToolTipText(reportPath == null ? "批次报告保存后即可打开" : reportPath.resolve("report.md").toString());
        }
        boolean active = state == BatchStatus.RUNNING || state == BatchStatus.PAUSING || state == BatchStatus.AWAITING_REVIEW;
        choose.setVisible(!targets.isEmpty() && !active);
        start.setVisible(!targets.isEmpty() && state == null);
        pause.setVisible(state == BatchStatus.RUNNING || state == BatchStatus.PAUSING);
        cancel.setVisible(active);
        resultActions.setVisible(displayed != null);
        guidancePanel.setVisible(!targets.isEmpty());
        guidancePanel.setTitle(session == null ? "生成策略与补充要求（可选）" : "定向重跑与指导（可选）");
        progress.setVisible(collecting || starting || active);
        progress.setIndeterminate(collecting || starting);
        progress.setMaximum(Math.max(1, targets.size()));
        progress.setValue(displayed == null ? 0 : displayed.completedCount());
        progress.setString(collecting ? "正在收集方法…" : starting ? "准备生成…"
                : displayed == null ? "" : displayed.completedCount() + " / " + targets.size() + " 已处理");
        ((CardLayout) queueCards.getLayout()).show(queueCards, targets.isEmpty() ? "empty" : "queue");
        table.getEmptyText().setText("没有匹配的方法，请调整搜索或类筛选。");
        revalidate(); repaint();
    }
    private static boolean editable(BatchStatus status) { return status == BatchStatus.READY || status == BatchStatus.AWAITING_REVIEW || status == BatchStatus.COMPLETED; }
    private static boolean terminal(BatchStatus status) { return status == BatchStatus.COMPLETED || status == BatchStatus.CANCELLED || status == BatchStatus.CLOSED; }
    private static boolean checkpoint(BatchStatus status) { return status == BatchStatus.AWAITING_REVIEW || terminal(status); }
    private static String state(BatchStatus status) {
        return switch (status) {
            case READY -> "待开始"; case RUNNING -> "后台生成与验证中，可审阅已完成结果"; case PAUSING -> "等待在途任务结束后暂停";
            case AWAITING_REVIEW -> "等待人工指导"; case COMPLETED -> "本批次已处理完，可审阅或勾选重跑";
            case CANCELLED -> "批次已取消"; case CLOSED -> "批次已关闭";
        };
    }
    private static String rate(Double value, CoverageStatus status) {
        if (value != null) return String.format(Locale.ROOT, "%.1f%%", value * 100);
        return switch(status) {
            case PASSED, BELOW_THRESHOLD -> "不适用"; case RUNNING -> "测量中"; case NOT_RUN -> "未测量";
            case STALE -> "已失效"; case CANCELLED -> "已取消"; default -> "测量不可用";
        };
    }
    private static String phase(BatchTaskPhase phase) {
        return switch (phase) {
            case QUEUED -> "等待"; case ANALYZING -> "分析中"; case GENERATING -> "生成中"; case COMPILING -> "编译中";
            case EXECUTING -> "运行测试"; case MEASURING -> "检测覆盖率"; case REPAIRING -> "修复 / 补测中"; case FINISHED -> "已处理完";
        };
    }
    @Override public void dispose() {
        reviewCheckpoint.stop();
        if (disposed) return; disposed = true; collectionSequence++; archiveSequence++;
        progress.setIndeterminate(false);
        progress.setUI(null);
        com.intellij.openapi.util.Disposer.dispose(documentLifetime);
        try {
            closeSession();
        } finally {
            currentSessionId = null;
            archives.close();
        }
    }
}
