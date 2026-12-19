package com.casc.unittestagent.ui.step;

import com.casc.unittestagent.model.GenerationStatus;
import com.casc.unittestagent.model.RunnableTestSelectionReport;
import com.casc.unittestagent.model.CompileDiagnostic;
import com.casc.unittestagent.model.ValidationResult;
import com.casc.unittestagent.model.ValidationStatus;
import com.casc.unittestagent.model.CoverageReport;
import com.casc.unittestagent.model.CoverageStopReason;
import com.casc.unittestagent.model.ClassJUnitRepairReport;
import com.casc.unittestagent.model.ClassJUnitStatus;
import com.casc.unittestagent.model.ClassJUnitStopReason;
import com.casc.unittestagent.model.CoverageStatus;
import com.casc.unittestagent.model.FailureCategory;
import com.casc.unittestagent.model.RepairStrategy;
import com.casc.unittestagent.model.SourceBugAnalysis;
import com.casc.unittestagent.model.SourceBugLocation;
import com.casc.unittestagent.coverage.CoverageConfigManager;
import com.casc.unittestagent.ui.component.CoverageReportPanel;
import com.casc.unittestagent.ui.component.ReportNavigation;
import com.casc.unittestagent.ui.component.RuntimeDiagnosticPanel;
import com.casc.unittestagent.ui.component.ReportDisclosurePanel;
import com.casc.unittestagent.ui.component.ReportActionsButton;
import com.casc.unittestagent.ui.component.UnitMindEmptyStatePanel;
import com.casc.unittestagent.ui.component.UnitMindErrorPanel;
import com.casc.unittestagent.ui.component.UnitMindLoadingPanel;
import com.casc.unittestagent.ui.component.UnitMindWrapLayout;
import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.project.Project;
import com.intellij.ui.EditorTextField;
import com.intellij.ui.OnePixelSplitter;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPanel;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;
import javax.swing.ScrollPaneConstants;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.util.function.Consumer;

/**
 * 测试代码步骤面板。
 * 成功状态下使用 IntelliJ EditorTextField 提供 Java 高亮、可编辑和滚动能力。
 */
public class TestCodeStepPanel extends JBPanel<TestCodeStepPanel> {
    private static final int MIN_CODE_AREA_HEIGHT = 180;
    private static final float NORMAL_DETAILS_PROPORTION = 0.18f;
    private static final float CRITICAL_DETAILS_PROPORTION = 0.42f;
    private static final float EXPANDED_DETAILS_PROPORTION = 0.68f;

    /** 代码编辑器。 */
    private EditorTextField editorTextField;
    private com.intellij.openapi.editor.Editor initializedEditor;
    private JScrollPane codeScrollPane;
    /** 原始生成代码。 */
    private final String generatedCode;
    /** 用户补充要求输入框。 */
    private JTextArea feedbackArea;
    private JButton evidenceResumeButton;
    /** 编译诊断与覆盖率详情容器。 */
    private JPanel detailsPanel;
    /** 当前覆盖率可视化组件。 */
    private JComponent coverageComponent;
    private JComponent classJUnitComponent;
    private ValidationResult displayedValidation;
    private JPanel actionsPanel;
    private JPanel primaryActionsPanel;
    /** UI state only: never reuse execution or validation evidence through this object. */
    public static final class ViewState {
        private final ReportDisclosurePanel.State reports = new ReportDisclosurePanel.State();
        private String feedback = "";
        private Float detailsProportion;
        private boolean detailsExpanded;
        private boolean critical;
        private int caret;
        private int verticalScroll;
        private java.awt.Point codeScrollPosition = new java.awt.Point();
    }
    private final ViewState viewState;
    private final ReportDisclosurePanel.State reportViewState;
    private JComponent runnableSelectionComponent;
    private JComponent failureReviewComponent;
    private com.casc.unittestagent.service.FailureReviewController.State failureReviewState;
    /** 验证详情和代码编辑器的可调整分栏。 */
    private OnePixelSplitter validationCodeSplitter;
    private JButton detailsSizeButton;
    private float defaultDetailsProportion = NORMAL_DETAILS_PROPORTION;
    private boolean detailsExpanded;
    private ReportNavigation reportNavigation = ReportNavigation.NONE;
    private Consumer<java.util.List<com.casc.unittestagent.model.CoverageGap>> onSupplement;
    private CoverageReport displayedCoverage;
    private ClassJUnitRepairReport displayedRuntime;
    private boolean executionRunning;

    /**
     * 创建测试代码页。
     *
     * @param project 当前项目
     * @param status 测试代码生成状态
     * @param generatedCode 最近一次生成成功的原始测试代码
     * @param currentCode 当前编辑器中的测试代码
     * @param error 错误详情
     * @param generationNote 测试代码来源提示
     * @param onRegenerate 带补充要求再次生成动作
     */
    public TestCodeStepPanel(Project project,
                             GenerationStatus status,
                             String generatedCode,
                             String currentCode,
                             String error,
                             String generationNote,
                             ValidationResult validationResult,
                             Consumer<String> onRegenerate,
                             Runnable onValidate,
                             Consumer<String> onCodeChanged) {
        this(project, status, generatedCode, currentCode, error, generationNote,
                validationResult, null, false, onRegenerate, onValidate, onCodeChanged,
                () -> { }, () -> { });
    }

    public TestCodeStepPanel(Project project,
                             GenerationStatus status,
                             String generatedCode,
                             String currentCode,
                             String error,
                             String generationNote,
                             ValidationResult validationResult,
                             CoverageReport coverageReport,
                             boolean coverageRunning,
                             Consumer<String> onRegenerate,
                             Runnable onValidate,
                             Consumer<String> onCodeChanged,
                             Runnable onRunCoverage,
                             Runnable onStopCoverage) {
        this(project, status, generatedCode, currentCode, error, generationNote, validationResult,
                coverageReport, coverageRunning, true, true, onRegenerate, onValidate,
                onCodeChanged, onRunCoverage, onStopCoverage);
    }

    public TestCodeStepPanel(Project project,
                             GenerationStatus status,
                             String generatedCode,
                             String currentCode,
                             String error,
                             String generationNote,
                             ValidationResult validationResult,
                             CoverageReport coverageReport,
                             boolean coverageRunning,
                             boolean regenerationAllowed,
                             boolean coverageAllowed,
                             Consumer<String> onRegenerate,
                             Runnable onValidate,
                             Consumer<String> onCodeChanged,
                             Runnable onRunCoverage,
                             Runnable onStopCoverage) {
        this(project, status, generatedCode, currentCode, error, generationNote, validationResult,
                coverageReport, null, coverageRunning, regenerationAllowed, coverageAllowed,
                false, onRegenerate, onValidate, onCodeChanged, onRunCoverage, onStopCoverage,
                feedback -> { }, 0);
    }

    public TestCodeStepPanel(Project project,
                             GenerationStatus status,
                             String generatedCode,
                             String currentCode,
                             String error,
                             String generationNote,
                             ValidationResult validationResult,
                             CoverageReport coverageReport,
                             ClassJUnitRepairReport classJUnitReport,
                             boolean coverageRunning,
                             boolean regenerationAllowed,
                             boolean coverageAllowed,
                             boolean classMode,
                             Consumer<String> onRegenerate,
                             Runnable onValidate,
                             Consumer<String> onCodeChanged,
                             Runnable onRunCoverage,
                             Runnable onStopCoverage,
                             Consumer<String> onResumeWithEvidence,
                             int evidenceResumeUsed) {
        this(project, status, generatedCode, currentCode, error, generationNote, validationResult,
                coverageReport, classJUnitReport, coverageRunning, regenerationAllowed, coverageAllowed,
                classMode, onRegenerate, onValidate, onCodeChanged, onRunCoverage, onStopCoverage,
                onResumeWithEvidence, evidenceResumeUsed, new ViewState());
    }

    public TestCodeStepPanel(Project project,
                             GenerationStatus status,
                             String generatedCode,
                             String currentCode,
                             String error,
                             String generationNote,
                             ValidationResult validationResult,
                             CoverageReport coverageReport,
                             ClassJUnitRepairReport classJUnitReport,
                             boolean coverageRunning,
                             boolean regenerationAllowed,
                             boolean coverageAllowed,
                             boolean classMode,
                             Consumer<String> onRegenerate,
                             Runnable onValidate,
                             Consumer<String> onCodeChanged,
                             Runnable onRunCoverage,
                             Runnable onStopCoverage,
                             Consumer<String> onResumeWithEvidence,
                             int evidenceResumeUsed, ViewState viewState) {
        super(new BorderLayout());
        setBorder(JBUI.Borders.empty(10));
        this.viewState = viewState;
        this.reportViewState = viewState.reports;
        this.generatedCode = generatedCode == null ? "" : generatedCode;
        displayedCoverage = coverageReport;
        displayedRuntime = classJUnitReport;
        displayedValidation = validationResult;
        executionRunning = coverageRunning;
        if (status == GenerationStatus.IDLE) {
            add(new UnitMindEmptyStatePanel("尚未生成测试代码", "请先完成方法分析，或通过上一步修改场景后重新进入本步骤。", null, null), BorderLayout.CENTER);
            return;
        }
        if (status == GenerationStatus.RUNNING) {
            add(new UnitMindLoadingPanel("正在生成测试代码..."), BorderLayout.CENTER);
            return;
        }
        boolean hasDraft = currentCode != null && !currentCode.isBlank() || !this.generatedCode.isBlank();
        if (status == GenerationStatus.FAILED && !hasDraft) {
            add(new UnitMindErrorPanel("测试代码生成失败", error == null ? "未知错误" : error), BorderLayout.CENTER);
            return;
        }

        JPanel statusPanel = new ViewportWidthPanel(new BorderLayout(0, 4));
        JBLabel validationLabel = new JBLabel(validationText(validationResult));
        statusPanel.add(validationLabel, BorderLayout.CENTER);
        if (validationResult != null && validationResult.getStatus() == ValidationStatus.FAILED
                || status == GenerationStatus.FAILED) {
            JTextArea subsetHint = new JTextArea("部分用例受阻时，可在“更多”中选择“选择可用测试”。");
            subsetHint.setEditable(false); subsetHint.setLineWrap(true); subsetHint.setWrapStyleWord(true);
            subsetHint.setBackground(null); statusPanel.add(subsetHint, BorderLayout.SOUTH);
        }
        detailsPanel = new JPanel();
        detailsPanel.setLayout(new BoxLayout(detailsPanel, BoxLayout.Y_AXIS));
        if (generationNote != null && !generationNote.isBlank()) {
            var note = new JTextArea(generationNote); note.setEditable(false); note.setLineWrap(true); note.setWrapStyleWord(true); note.setOpaque(false);
            detailsPanel.add(new ReportDisclosurePanel("生成信息", note, false, reportViewState, "generation.note"));
        }
        JComponent diagnostics = diagnosticArea(validationResult);
        if (diagnostics != null) detailsPanel.add(diagnostics);
        coverageComponent = coveragePanel(coverageReport);
        if (coverageComponent != null) detailsPanel.add(coverageComponent);
        classJUnitComponent = classJUnitPanel(classJUnitReport);
        if (classJUnitComponent != null) detailsPanel.add(classJUnitComponent);
        ReportDisclosurePanel.alignContentLeft(detailsPanel);
        statusPanel.add(detailsPanel, BorderLayout.SOUTH);
        statusPanel.setBorder(JBUI.Borders.empty(0, 0, 8, 4));

        Document document = EditorFactory.getInstance().createDocument(currentCode == null ? "" : currentCode);
        editorTextField = new EditorTextField(document, project, JavaFileType.INSTANCE, false, false);
        editorTextField.setOneLineMode(false);
        editorTextField.setEnabled(!coverageRunning);
        editorTextField.addSettingsProvider(editor -> {
            editor.getSettings().setLineNumbersShown(true);
            if (initializedEditor == editor) return;
            initializedEditor = editor;
            editor.getCaretModel().moveToOffset(Math.min(viewState.caret, document.getTextLength()));
            javax.swing.SwingUtilities.invokeLater(() -> {
                if (editor.isDisposed() || editorTextField.getEditor() != editor || !editorTextField.isDisplayable()) return;
                editor.getScrollingModel().scrollVertically(viewState.verticalScroll);
                if (codeScrollPane != null) {
                    var viewport = codeScrollPane.getViewport();
                    var size = viewport.getViewSize(); var extent = viewport.getExtentSize();
                    viewport.setViewPosition(new java.awt.Point(
                            Math.min(viewState.codeScrollPosition.x, Math.max(0, size.width - extent.width)),
                            Math.min(viewState.codeScrollPosition.y, Math.max(0, size.height - extent.height))));
                }
            });
        });
        JScrollPane scrollPane = new JScrollPane(editorTextField);
        codeScrollPane = scrollPane;
        scrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        scrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);

        JPanel codePanel = new JPanel(new BorderLayout(0, 4));
        JPanel codeHeader = new JPanel(new BorderLayout());
        var codeTitle = new JBLabel("测试代码"); codeTitle.setToolTipText("可编辑；拖动上方分隔线调整结果区与代码区高度");
        codeHeader.add(codeTitle, BorderLayout.WEST);
        detailsSizeButton = new JButton("放大诊断区");
        detailsSizeButton.setToolTipText("在诊断详情与测试代码之间切换显示比例");
        detailsSizeButton.addActionListener(event -> toggleDetailsSize());
        codeHeader.add(detailsSizeButton, BorderLayout.EAST);
        codePanel.add(codeHeader, BorderLayout.NORTH);
        codePanel.add(scrollPane, BorderLayout.CENTER);
        codePanel.setMinimumSize(new Dimension(0, JBUI.scale(MIN_CODE_AREA_HEIGHT)));

        JScrollPane detailsScrollPane = new JScrollPane(statusPanel);
        detailsScrollPane.setBorder(JBUI.Borders.empty());
        detailsScrollPane.getViewport().setBackground(com.intellij.util.ui.UIUtil.getPanelBackground());
        detailsScrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        // 诊断区始终跟随工具窗口宽度；表格如需横向浏览，只在表格自己的滚动容器内进行。
        detailsScrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        detailsScrollPane.setMinimumSize(new Dimension(0, JBUI.scale(96)));

        defaultDetailsProportion = isCriticalReport(coverageReport, classJUnitReport)
                ? CRITICAL_DETAILS_PROPORTION : NORMAL_DETAILS_PROPORTION;

        float proportion = viewState.detailsProportion == null ? defaultDetailsProportion : viewState.detailsProportion;
        if (isCriticalReport(coverageReport, classJUnitReport) && !viewState.critical)
            proportion = Math.max(proportion, CRITICAL_DETAILS_PROPORTION);
        viewState.critical = isCriticalReport(coverageReport, classJUnitReport);
        detailsExpanded = viewState.detailsExpanded;
        detailsSizeButton.setText(detailsExpanded ? "恢复诊断比例" : "放大诊断区");
        validationCodeSplitter = new OnePixelSplitter(true, proportion);
        validationCodeSplitter.setBorder(JBUI.Borders.empty());
        // 小尺寸工具窗口中若同时尊重代码区最小高度，上方诊断会被挤到不可见。
        // 比例和显式放大按钮负责可用性，分隔线仍可由用户自由拖动。
        validationCodeSplitter.setHonorComponentsMinimumSize(false);
        validationCodeSplitter.setFirstComponent(detailsScrollPane);
        validationCodeSplitter.setSecondComponent(codePanel);
        add(validationCodeSplitter, BorderLayout.CENTER);
        document.addDocumentListener(new DocumentListener() {
            @Override
            public void documentChanged(DocumentEvent event) {
                validationLabel.setText("编译校验：代码已修改，状态失效；写入前必须重新校验。");
                if (onCodeChanged != null) {
                    onCodeChanged.accept(getCode());
                }
            }
        });

        JPanel bottom = new JPanel(new BorderLayout(0, 6));
        boolean runtimeEvidenceStop = !coverageRunning && classJUnitReport != null
                && classJUnitReport.getStatus() == ClassJUnitStatus.NEEDS_REVIEW
                && classJUnitReport.getStopReason() == ClassJUnitStopReason.ORACLE_INCONCLUSIVE
                && classJUnitReport.getOracleAssessment() != null
                && FailureCategory.fromCode(classJUnitReport.getOracleAssessment().getRootCauseCategory()).getRepairStrategy() == RepairStrategy.EVIDENCE_REQUIRED;
        boolean evidenceStopState = runtimeEvidenceStop || evidenceResumeStopState(coverageReport, coverageRunning);
        JPanel feedbackPanel = new JPanel(new BorderLayout(6, 0));
        feedbackArea = new JTextArea(2, 60);
        feedbackArea.setText(viewState.feedback);
        feedbackArea.setLineWrap(true);
        feedbackArea.setWrapStyleWord(true);
        feedbackArea.setEnabled(!coverageRunning);
        feedbackPanel.add(new JLabel("补充要求"), BorderLayout.WEST);
        feedbackPanel.add(new JScrollPane(feedbackArea), BorderLayout.CENTER);
        var feedbackDisclosure = new ReportDisclosurePanel(evidenceStopState ? "补充期望与依据" : "补充要求（可选）",
                feedbackPanel, false, reportViewState, "generation.feedback");
        bottom.add(feedbackDisclosure, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 8, 4));
        actionsPanel = buttons;
        buttons.setVisible(false);
        JPanel primary = new JPanel(new UnitMindWrapLayout(FlowLayout.LEFT, 4, 4));
        primaryActionsPanel = primary;
        JButton copy = new JButton("复制");
        copy.putClientProperty("unitmind.readOnlyDuringImport", true);
        copy.setToolTipText("复制当前测试代码到剪贴板");
        JButton restore = new JButton("还原");
        restore.setToolTipText("丢弃手动修改，恢复为最近一次生成的测试代码");
        JButton regenerate = new JButton(regenerationAllowed ? "再次生成" : "重新分析后生成");
        JButton validate = new JButton("验证当前代码");
        JButton runCoverage = new JButton(!coverageAllowed ? "闭环不可用"
                : coverageRunning ? (classMode ? "修复中..." : "运行中...")
                : classMode ? "运行整类修复" : "测量覆盖率");
        runCoverage.setToolTipText("执行测试并测量覆盖率；失败需要人工审阅时，另行生成 AI 解读");
        JButton stopCoverage = new JButton("停止");
        copy.addActionListener(event -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(getCode()), null));
        restore.addActionListener(event -> setCode(generatedCode));
        regenerate.addActionListener(event -> onRegenerate.accept(feedbackArea.getText()));
        validate.addActionListener(event -> onValidate.run());
        restore.setEnabled(!coverageRunning);
        regenerate.setEnabled(!coverageRunning && regenerationAllowed);
        validate.setEnabled(!coverageRunning);
        runCoverage.setEnabled(!coverageRunning && coverageAllowed);
        runCoverage.addActionListener(event -> onRunCoverage.run());
        stopCoverage.setEnabled(coverageRunning);
        stopCoverage.addActionListener(event -> onStopCoverage.run());
        buttons.add(copy);
        buttons.add(restore);
        buttons.add(validate);
        primary.add(runCoverage);
        if (!classMode) {
            var improve = new JButton("提升覆盖率");
            improve.setEnabled(!coverageRunning && coverageAllowed && coverageReport != null && coverageReport.getGenerated().isAvailable()
                    && (coverageReport.getStatus() == CoverageStatus.PASSED || coverageReport.getStatus() == CoverageStatus.BELOW_THRESHOLD));
            improve.setToolTipText("先测量覆盖率，再选择缺口或按当前缺口补测；生成独立候选版本");
            improve.addActionListener(event -> { if (onSupplement != null) onSupplement.accept(java.util.List.of()); });
            buttons.add(improve);
        }
        primary.add(stopCoverage);
        runCoverage.setVisible(!coverageRunning);
        stopCoverage.setVisible(coverageRunning);
        primary.add(regenerate);
        if (evidenceStopState) {
            JButton resumeEvidence = new JButton("补充证据并继续修复");
            evidenceResumeButton = resumeEvidence;
            int maxEvidenceResumes = CoverageConfigManager.load().getMaxEvidenceResumes();
            if (maxEvidenceResumes > 0 && evidenceResumeUsed < maxEvidenceResumes) {
                resumeEvidence.setToolTipText("将具体期望及来源绑定到当前失败测试，继续 JUnit 修复");
            } else {
                // 额度耗尽/禁用时保留入口并置灰，让用户知道为什么不能续修，而不是按钮凭空消失。
                resumeEvidence.setEnabled(false);
                resumeEvidence.setToolTipText("补充证据续修次数已达上限（" + maxEvidenceResumes
                        + "）。可在设置中调整额度，或重新生成后再试。");
            }
            resumeEvidence.addActionListener(event -> onResumeWithEvidence.accept(feedbackArea.getText()));
            feedbackPanel.add(resumeEvidence, BorderLayout.SOUTH);
        }
        var more = new ReportActionsButton("更多", buttons);
        more.putClientProperty("unitmind.readOnlyDuringImport", true);
        primary.add(more); primary.add(buttons);
        bottom.add(primary, BorderLayout.SOUTH);
        add(bottom, BorderLayout.SOUTH);
    }

    public void showFailureReview(com.casc.unittestagent.service.FailureReviewController.State state, Runnable retry, Runnable stop) {
        if (detailsPanel == null || state.equals(failureReviewState)) return;
        failureReviewState = state;
        if (failureReviewComponent != null) detailsPanel.remove(failureReviewComponent);
        failureReviewComponent = null;
        var phase = state.phase();
        if (phase != com.casc.unittestagent.service.FailureReviewController.Phase.EMPTY
                && phase != com.casc.unittestagent.service.FailureReviewController.Phase.DISABLED) {
            if (state.explanation() != null) {
                var text = new ExplanationTextArea(state.explanation().displayText());
                JComponent content = text;
                if (state.explanation().factsOnly()) {
                    var fallback = new JPanel(new BorderLayout(0, 6)); fallback.setOpaque(false); fallback.add(text, BorderLayout.CENTER);
                    var actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0)); actions.setOpaque(false);
                    var action = new JButton("重试解读"); action.addActionListener(event -> retry.run()); actions.add(action);
                    fallback.add(actions, BorderLayout.SOUTH); content = fallback;
                }
                failureReviewComponent = new ReportDisclosurePanel(state.explanation().factsOnly()
                        ? "运行事实 · AI 解读暂不可用" : "本轮失败解读 · AI 辅助审阅", content, true, reportViewState, "failure.review");
            } else {
                var row = new JPanel(new BorderLayout(6, 0)); row.setOpaque(false);
                row.add(com.casc.unittestagent.ui.component.UnitMindUi.description(state.message()), BorderLayout.CENTER);
                boolean running = phase == com.casc.unittestagent.service.FailureReviewController.Phase.RUNNING;
                var action = new JButton(running ? "停止解读" : "重试解读");
                action.addActionListener(event -> { if (running) stop.run(); else retry.run(); }); row.add(action, BorderLayout.EAST);
                failureReviewComponent = row;
            }
            detailsPanel.add(failureReviewComponent, 0);
        }
        ReportDisclosurePanel.alignContentLeft(detailsPanel); detailsPanel.revalidate(); detailsPanel.repaint();
    }

    /** Recompute wrapped height for the actual viewport, including when a tool window narrows. */
    private static final class ExplanationTextArea extends JTextArea {
        ExplanationTextArea(String text) {
            super(text); setName("failureReviewExplanation"); setEditable(false); setOpaque(false);
            setLineWrap(true); setWrapStyleWord(true); setFont(new JLabel().getFont());
            setForeground(com.intellij.util.ui.UIUtil.getLabelForeground()); setBorder(JBUI.Borders.empty());
        }
        @Override public Dimension getPreferredSize() {
            int width = getWidth();
            for (var parent = getParent(); width <= 0 && parent != null; parent = parent.getParent()) width = parent.getWidth();
            if (width <= 0) width = JBUI.scale(360);
            var insets = getInsets(); var root = getUI().getRootView(this);
            root.setSize(Math.max(1, width - insets.left - insets.right), Float.MAX_VALUE);
            return new Dimension(width, (int) Math.ceil(root.getPreferredSpan(javax.swing.text.View.Y_AXIS)) + insets.top + insets.bottom + JBUI.scale(2));
        }
        @Override public Dimension getMinimumSize() { return new Dimension(0, getPreferredSize().height); }
    }

    public void configureRunnableSelection(RunnableTestSelectionReport report,
                                           Runnable onSelect, Runnable onRestore, Runnable onOpenOriginal,
                                           boolean running) {
        if (actionsPanel == null || detailsPanel == null) return;
        JButton select = new JButton("选择可用测试");
        select.setToolTipText("隔离受阻方法组并完整验证保留集合；保留原失败代码与排除清单，覆盖率可另行测量");
        select.setEnabled(!running); select.addActionListener(e -> onSelect.run()); actionsPanel.add(select);
        if (report != null && !report.getOriginalCode().isBlank()) {
            JButton original = new JButton("查看筛选前代码");
            original.setEnabled(!report.getArchivePath().isBlank()); original.addActionListener(e -> onOpenOriginal.run());
            actionsPanel.add(original);
            JButton restore = new JButton("恢复筛选前代码");
            restore.setEnabled(!running && !report.getOriginalCode().equals(getCode()));
            restore.addActionListener(e -> onRestore.run()); actionsPanel.add(restore);
        }
        if (runnableSelectionComponent != null) detailsPanel.remove(runnableSelectionComponent);
        if (report != null && report.getStatus() != RunnableTestSelectionReport.Status.NOT_RUN) {
            String title = switch (report.getStatus()) {
                case PASSED -> "用例筛选：保留 " + report.getRetainedTests().size() + " 组 / 本次排除 " + report.getExcludedTests().size() + " 组";
                case RUNNING -> "正在筛选可运行用例…";
                case STALE -> "用例筛选结果已失效";
                case NO_RUNNABLE_TESTS -> "未获得可运行用例";
                case BLOCKED -> "用例筛选未完成";
                case CANCELLED -> "用例筛选已取消";
                case NOT_RUN -> "用例筛选结果";
            };
            runnableSelectionComponent = new ReportDisclosurePanel(title,
                    new com.casc.unittestagent.ui.component.RunnableSelectionReportPanel(report),
                    report.getStatus() != RunnableTestSelectionReport.Status.PASSED, reportViewState, "runtime.selection");
            detailsPanel.add(runnableSelectionComponent, 0);
        }
        revalidate(); repaint();
    }

    /**
     * 只有“覆盖率闭环因缺少 Oracle 证据停止”才提供证据续修入口：
     * 需要 NEEDS_REVIEW 状态（STALE 意味着代码或输入已被编辑，指纹前提失效）、
     * ORACLE_INCONCLUSIVE 停止原因，且失败类别确实属于 EVIDENCE_REQUIRED。
     * 额度是否可用（evidenceResumeUsed vs maxEvidenceResumes）由调用方另行判断。
     */
    static boolean evidenceResumeStopState(CoverageReport report, boolean coverageRunning) {
        return !coverageRunning
                && report != null
                && report.getStatus() == CoverageStatus.NEEDS_REVIEW
                && report.getStopReason() == CoverageStopReason.ORACLE_INCONCLUSIVE
                && report.getOracleAssessment() != null
                && FailureCategory.fromCode(report.getOracleAssessment().getRootCauseCategory())
                        .getRepairStrategy() == RepairStrategy.EVIDENCE_REQUIRED;
    }

    /** Retain user presentation choices before the controller replaces this page. */
    public void captureViewState() {
        if (feedbackArea != null) viewState.feedback = feedbackArea.getText();
        if (validationCodeSplitter != null) {
            viewState.detailsProportion = validationCodeSplitter.getProportion();
            viewState.detailsExpanded = detailsExpanded;
        }
        if (editorTextField != null && editorTextField.getEditor() != null) {
            var editor = editorTextField.getEditor();
            viewState.caret = editor.getCaretModel().getOffset();
            viewState.verticalScroll = editor.getScrollingModel().getVerticalScrollOffset();
            if (codeScrollPane != null) viewState.codeScrollPosition = codeScrollPane.getViewport().getViewPosition();
        }
    }

    @Override public void removeNotify() {
        captureViewState();
        super.removeNotify();
    }

    /** Current test text; view state must never override this document. */
    public String getCode() {
        return editorTextField == null ? generatedCode : editorTextField.getText();
    }

    public void setRuntimeRepairAction(Runnable action) {
        if (primaryActionsPanel == null) return;
        var repair = new JButton("修复当前失败");
        repair.setEnabled(!executionRunning && (displayedRuntime != null
                && displayedRuntime.getStatus() == ClassJUnitStatus.TEST_FAILED
                || displayedValidation != null && displayedValidation.getStatus() == ValidationStatus.FAILED));
        repair.addActionListener(event -> action.run());
        if (repair.isEnabled()) primaryActionsPanel.add(repair, 0);
        else actionsPanel.add(repair);
    }

    public void configureIncrementalActions(com.casc.unittestagent.model.IncrementalGenerationReport report,
            boolean generating, Runnable stop, Runnable continueScenes, Runnable versions, boolean hasDrafts) {
        if (primaryActionsPanel == null) return;
        if (report != null && report.isEnabled()) {
            var info = new JTextArea("最新通过版本：已映射 " + report.getCompleted().size() + " / " + report.getRequested().size()
                    + "，待确认 " + report.getDeferred().size() + "，剩余 " + report.getPending().size()
                    + "；已有 " + report.getRevisions().size() + " 个通过版本。当前编辑器保留所选版本，可比较后切换。运行通过与业务契约确认分别审阅。"
                    + (report.getStopReason().isBlank() ? "" : "\n" + report.getStopReason()));
            info.setEditable(false); info.setLineWrap(true); info.setWrapStyleWord(true); info.setOpaque(false);
            detailsPanel.add(new ReportDisclosurePanel("版本与待处理场景", info, true, reportViewState, "generation.revisions"));
            if (generating) {
                var stopButton = new JButton("停止后续生成"); stopButton.addActionListener(event -> stop.run()); primaryActionsPanel.add(stopButton);
            } else if (!report.getPending().isEmpty()) {
                var more = new JButton("继续未完成场景"); more.setEnabled(!executionRunning && displayedRuntime != null
                        && displayedRuntime.getStatus() == ClassJUnitStatus.PASSED);
                more.addActionListener(event -> continueScenes.run()); primaryActionsPanel.add(more);
            }
        }
        if (hasDrafts || report != null && (!report.getRevisions().isEmpty() || report.getRejectedCandidate() != null)) {
            var show = new JButton("查看候选版本"); show.addActionListener(event -> versions.run()); actionsPanel.add(show);
        }
    }

    public void setGenerationRetryAction(Runnable action) {
        if (primaryActionsPanel != null) return;
        var retry = new JButton("重试生成 / 环境预检"); retry.addActionListener(event -> action.run());
        add(retry, BorderLayout.SOUTH);
    }

    /**
     * 判断当前页面是否已创建可编辑代码组件。
     *
     * @return 存在编辑器时返回 true
     */
    public boolean hasEditor() {
        return editorTextField != null;
    }

    /**
     * 更新编辑器文本。
     *
     * @param code 新代码
     */
    public void setCode(String code) {
        if (editorTextField != null) {
            editorTextField.setText(code == null ? "" : code);
        }
    }

    public void configureReportNavigation(ReportNavigation navigation,
            Consumer<java.util.List<com.casc.unittestagent.model.CoverageGap>> onSupplement) {
        reportNavigation = navigation;
        this.onSupplement = onSupplement;
        updateCoverageReport(displayedCoverage);
        updateClassJUnitReport(displayedRuntime);
    }

    public void configureSupplementVersions(Runnable compare, Runnable restore) {
        if (restore == null) return;
        var actions = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT));
        var diff = new JButton("比较补测版本"); diff.addActionListener(e -> compare.run()); actions.add(diff);
        var previous = new JButton("恢复补测前版本"); previous.addActionListener(e -> restore.run()); actions.add(previous);
        add(actions, java.awt.BorderLayout.NORTH);
    }

    /** Tests in the sandbox may not have a saved file; select the actual preview line. */
    public void navigateTestLine(int oneBasedLine) {
        if (editorTextField == null) return;
        var editor = editorTextField.getEditor();
        if (editor == null || oneBasedLine < 1 || oneBasedLine > editorTextField.getDocument().getLineCount()) return;
        var document = editorTextField.getDocument();
        int start = document.getLineStartOffset(oneBasedLine - 1);
        editor.getCaretModel().moveToOffset(start);
        editor.getSelectionModel().setSelection(start, document.getLineEndOffset(oneBasedLine - 1));
        editor.getScrollingModel().scrollToCaret(com.intellij.openapi.editor.ScrollType.CENTER);
        editorTextField.requestFocusInWindow();
    }

    /**
     * 原位刷新覆盖率进度，避免后台每个阶段都重建代码编辑器。
     */
    public void updateCoverageReport(CoverageReport report) {
        displayedCoverage = report;
        if (detailsPanel == null) return;
        if (coverageComponent != null) {
            detailsPanel.remove(coverageComponent);
        }
        coverageComponent = coveragePanel(report);
        if (coverageComponent != null) {
            detailsPanel.add(coverageComponent);
        }
        ReportDisclosurePanel.alignContentLeft(detailsPanel);
        detailsPanel.revalidate();
        detailsPanel.repaint();
        ensureCriticalDetailsVisible(report != null
                && (report.getStatus() == CoverageStatus.SUSPECTED_SUT_BUG
                || report.getStatus() == CoverageStatus.NEEDS_REVIEW
                || report.getStatus() == CoverageStatus.TEST_FAILED));
    }

    public void setDependencyImportPending() {
        for (var row : new JPanel[]{actionsPanel, primaryActionsPanel}) if (row != null) for (var component : row.getComponents()) {
            if (component instanceof JButton button
                    && !Boolean.TRUE.equals(button.getClientProperty("unitmind.readOnlyDuringImport"))) button.setEnabled(false);
        }
        if (editorTextField != null) editorTextField.setEnabled(false);
        if (feedbackArea != null) feedbackArea.setEnabled(false);
        if (evidenceResumeButton != null) evidenceResumeButton.setEnabled(false);
    }

    public void updateClassJUnitReport(ClassJUnitRepairReport report) {
        displayedRuntime = report;
        if (detailsPanel == null) return;
        if (classJUnitComponent != null) detailsPanel.remove(classJUnitComponent);
        classJUnitComponent = classJUnitPanel(report);
        if (classJUnitComponent != null) detailsPanel.add(classJUnitComponent);
        ReportDisclosurePanel.alignContentLeft(detailsPanel);
        detailsPanel.revalidate();
        detailsPanel.repaint();
        ensureCriticalDetailsVisible(report != null
                && (report.getStatus() == ClassJUnitStatus.SUSPECTED_SUT_BUG
                || report.getStatus() == ClassJUnitStatus.NEEDS_REVIEW
                || report.getStatus() == ClassJUnitStatus.TEST_FAILED));
    }

    private String validationText(ValidationResult result) {
        if (result == null || result.getStatus() == ValidationStatus.NOT_RUN) {
            return "编译校验：尚未执行。";
        }
        if (result.getStatus() == ValidationStatus.RUNNING) {
            return "编译校验：正在使用当前项目 classpath 编译...";
        }
        if (result.getStatus() == ValidationStatus.PASSED) {
            return "编译校验：已通过"
                    + (result.getRepairAttempts() > 0 ? "（自动修复 " + result.getRepairAttempts() + " 轮）" : "")
                    + "。";
        }
        if (result.getStatus() == ValidationStatus.STALE) {
            return "编译校验：代码已修改，状态失效。";
        }
        String kind = result.getStatus() == ValidationStatus.ENVIRONMENT_ERROR ? "环境错误" : "未通过";
        if (preflightOnly(result)) return "源码预检：未通过，共 " + result.getDiagnostics().size() + " 个问题；尚未进入 Java 编译。";
        return "编译校验：" + kind + "，共 " + result.getDiagnostics().size() + " 个错误。";
    }

    private static boolean preflightOnly(ValidationResult result) {
        return !result.getDiagnostics().isEmpty() && result.getDiagnostics().stream()
                .allMatch(diagnostic -> diagnostic.getValidationStage() == com.casc.unittestagent.model.ValidationStage.SOURCE_PREFLIGHT);
    }

    private JComponent diagnosticArea(ValidationResult result) {
        if (result == null || result.getDiagnostics().isEmpty() && result.getTestEnvironmentNote().isBlank()) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        if (!result.getTestEnvironmentNote().isBlank()) text.append(result.getTestEnvironmentNote()).append('\n');
        int count = result.getDiagnostics().size();
        for (int index = 0; index < count; index++) {
            CompileDiagnostic diagnostic = result.getDiagnostics().get(index);
            if (index > 0) {
                text.append('\n');
            }
            text.append(diagnostic.getLine() > 0 ? "L" + diagnostic.getLine() + " " : "")
                    .append(diagnostic.getCode()).append(": ").append(diagnostic.getMessage());
        }
        if (result.getDiagnostics().size() > count) {
            text.append("\n其余 ").append(result.getDiagnostics().size() - count).append(" 个错误已省略。");
        }
        JTextArea area = new JTextArea(text.toString());
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setRows(Math.max(2, Math.min(6, count + 2)));
        var panel = new JPanel(new BorderLayout(0, 4)); panel.setOpaque(false);
        if (count > 0) {
            var first = result.getDiagnostics().get(0);
            String message = java.util.Objects.toString(first.getMessage(), "未提供具体错误").replaceAll("\\s+", " ");
            if (message.length() > 160) message = message.substring(0, 160) + "…";
            panel.add(com.casc.unittestagent.ui.component.UnitMindUi.description(
                    (preflightOnly(result) ? "首个预检问题" : "首个编译问题") + (first.getLine() > 0 ? " · 第 " + first.getLine() + " 行" : "") + "\n" + message), BorderLayout.NORTH);
        }
        panel.add(new ReportDisclosurePanel(preflightOnly(result) ? "预检报错详情" : "编译报错详情", new JScrollPane(area), false, reportViewState, "compile.details"), BorderLayout.CENTER);
        return panel;
    }

    private JComponent coveragePanel(CoverageReport report) {
        if (report == null || report.getStatus() == com.casc.unittestagent.model.CoverageStatus.NOT_RUN) {
            return null;
        }
        return new CoverageReportPanel(report, reportNavigation, executionRunning ? null : onSupplement, reportViewState);
    }

    private JComponent classJUnitPanel(ClassJUnitRepairReport report) {
        if (report == null || report.getStatus() == ClassJUnitStatus.NOT_RUN) return null;
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        var executionDetails = new JPanel(); executionDetails.setOpaque(false);
        executionDetails.setLayout(new BoxLayout(executionDetails, BoxLayout.Y_AXIS));
        JTextArea area = new JTextArea("完整 JUnit 运行验证：" + report.getStatus()
                + "；JUnit@1 " + executionText(report.getInitialExecution())
                + "；最终 " + executionText(report.getFinalExecution())
                + "；模型运行修复 " + report.getRuntimeRepairRounds() + " 轮"
                + (report.getRuntimeRepairRounds() > 1 ? "（按失败测试独立仲裁）" : "")
                + "；自动清理 " + report.getMechanicalCleanupRounds() + " 轮"
                + "；运行配置 " + report.getRuntimeConfigurationOrigin()
                + "；停止原因 " + report.getStopReason()
                + (report.getMessage().isBlank() ? "" : "\n" + report.getMessage()));
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setRows(3);
        executionDetails.add(area);
        panel.add(new JBLabel("完整测试：" + runtimeStatusText(report.getStatus()) + " · " + executionText(report.getFinalExecution())));
        if (!report.getFinalExecution().getDiagnostics().isEmpty()) {
            panel.add(new RuntimeDiagnosticPanel(report.getFinalExecution(),
                    report.getStatus() == ClassJUnitStatus.STALE || executionRunning
                            || !reportNavigation.sourceMatches(report.getSourceHash()) ? ReportNavigation.NONE : reportNavigation, reportViewState));
        }
        if (!report.getAttempts().isEmpty()) {
            executionDetails.add(new JBLabel("修复与自动清理明细"));
            StringBuilder attempts = new StringBuilder();
            report.getAttempts().stream().limit(8).forEach(attempt -> {
                if (attempts.length() > 0) attempts.append('\n');
                if(attempt.getRound()==0&&attempt.getDiagnosis().startsWith("MECHANICAL_"))attempts.append("自动清理（无模型） ");
                else attempts.append("第 ").append(attempt.getRound()).append(" 轮 ");
                attempts.append(attempt.getFocusedTestIds().isEmpty()
                                ? "[未定位测试]" : attempt.getFocusedTestIds())
                        .append("：").append(attempt.getDiagnosis().isBlank()
                                ? "未分类" : attempt.getDiagnosis())
                        .append(attempt.isDiagnosticOnly() ? " · 仅诊断分支" : attempt.isAccepted() ? " · 已接受" : " · 已保留/拒绝");
                if (!attempt.isAccepted() && !attempt.getRejectionReason().isBlank()) {
                    attempts.append(" · ").append(attempt.getRejectionReason());
                }
            });
            JTextArea attemptArea = new JTextArea(attempts.toString());
            attemptArea.setEditable(false);
            attemptArea.setLineWrap(true);
            attemptArea.setWrapStyleWord(true);
            attemptArea.setRows(Math.min(8, Math.max(2, report.getAttempts().size())));
            executionDetails.add(attemptArea);
        }
        if (report.getSourceBugAnalysis() != null
                && report.getSourceBugAnalysis().isAttempted()) {
            var hypothesis = new JPanel(); hypothesis.setOpaque(false); hypothesis.setLayout(new BoxLayout(hypothesis, BoxLayout.Y_AXIS));
            hypothesis.add(new JBLabel("疑似源码缺陷分析（只读假设，不是已确认事实）"));
            JTextArea analysis = new JTextArea(sourceBugAnalysisText(report.getSourceBugAnalysis()));
            analysis.setEditable(false);
            analysis.setLineWrap(true);
            analysis.setWrapStyleWord(true);
            analysis.setRows(8);
            hypothesis.add(analysis);
            panel.add(new ReportDisclosurePanel("源码缺陷分析（待核查）", hypothesis, false, reportViewState, "runtime.sourceBug"));
        }
        panel.add(new ReportDisclosurePanel("完整测试运行详情", executionDetails, false, reportViewState, "runtime.execution"));
        return panel;
    }

    private static String runtimeStatusText(ClassJUnitStatus status) {
        return switch (status) {
            case NOT_RUN -> "尚未运行"; case RUNNING -> "运行中"; case PASSED -> "已通过";
            case TEST_FAILED -> "测试失败"; case SUSPECTED_SUT_BUG -> "疑似产品缺陷";
            case NEEDS_REVIEW -> "待人工确认"; case ENVIRONMENT_ERROR -> "环境异常";
            case STALE -> "结果已失效"; case CANCELLED -> "已取消";
        };
    }

    private boolean isCriticalReport(CoverageReport coverageReport,
                                     ClassJUnitRepairReport classJUnitReport) {
        return displayedValidation != null && (displayedValidation.getStatus() == ValidationStatus.FAILED
                || displayedValidation.getStatus() == ValidationStatus.ENVIRONMENT_ERROR)
                || coverageReport != null && (coverageReport.getStatus() == CoverageStatus.SUSPECTED_SUT_BUG
                || coverageReport.getStatus() == CoverageStatus.NEEDS_REVIEW
                || coverageReport.getStatus() == CoverageStatus.TEST_FAILED)
                || classJUnitReport != null && (classJUnitReport.getStatus() == ClassJUnitStatus.SUSPECTED_SUT_BUG
                || classJUnitReport.getStatus() == ClassJUnitStatus.NEEDS_REVIEW
                || classJUnitReport.getStatus() == ClassJUnitStatus.TEST_FAILED);
    }

    private void toggleDetailsSize() {
        if (validationCodeSplitter == null) return;
        detailsExpanded = !detailsExpanded;
        validationCodeSplitter.setProportion(detailsExpanded
                ? EXPANDED_DETAILS_PROPORTION : defaultDetailsProportion);
        detailsSizeButton.setText(detailsExpanded ? "恢复诊断比例" : "放大诊断区");
        revalidate();
        repaint();
    }

    private void ensureCriticalDetailsVisible(boolean critical) {
        critical |= isCriticalReport(displayedCoverage, displayedRuntime);
        boolean newlyCritical = critical && !viewState.critical;
        viewState.critical = critical;
        if (!newlyCritical || validationCodeSplitter == null || detailsExpanded) return;
        defaultDetailsProportion = CRITICAL_DETAILS_PROPORTION;
        validationCodeSplitter.setProportion(CRITICAL_DETAILS_PROPORTION);
    }

    private String sourceBugAnalysisText(SourceBugAnalysis analysis) {
        if (!analysis.isAvailable()) {
            return analysis.getError().isBlank() ? "归因分析未返回结果。" : analysis.getError();
        }
        StringBuilder text = new StringBuilder("置信度：")
                .append(analysis.getConfidence()).append('\n')
                .append("结论：").append(analysis.getSummary());
        if (!analysis.getSuspectedLocations().isEmpty()) {
            text.append("\n可能位置：");
            for (SourceBugLocation location : analysis.getSuspectedLocations()) {
                text.append("\n- ").append(location.getFile());
                if (location.getLine() > 0) text.append(":").append(location.getLine());
                if (!location.getSymbol().isBlank()) text.append("  ").append(location.getSymbol());
                if (!location.getReason().isBlank()) text.append("：").append(location.getReason());
            }
        }
        appendItems(text, "根因假设", analysis.getHypotheses());
        appendItems(text, "证据", analysis.getEvidence());
        appendItems(text, "建议核查", analysis.getRecommendedChecks());
        return text.toString();
    }

    private void appendItems(StringBuilder text, String heading, java.util.List<String> items) {
        if (items == null || items.isEmpty()) return;
        text.append('\n').append(heading).append('：');
        for (String item : items) text.append("\n- ").append(item);
    }

    /** 让外层诊断视图始终收敛到 viewport 宽度，避免长路径或表格撑宽整个工具窗口。 */
    private static final class ViewportWidthPanel extends JPanel implements Scrollable {
        private ViewportWidthPanel(java.awt.LayoutManager layout) {
            super(layout);
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return JBUI.scale(16);
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return Math.max(JBUI.scale(16), visibleRect.height - JBUI.scale(16));
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    private String executionText(com.casc.unittestagent.model.TestExecutionSummary execution) {
        if (execution == null) return "未执行";
        return execution.getSucceeded() + "/" + execution.getFound()
                + " 通过，失败 " + execution.getFailed();
    }
}
