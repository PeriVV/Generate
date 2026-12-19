package com.casc.unittestagent.toolwindow;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageConfigManager;
import com.casc.unittestagent.coverage.CoverageProgressListener;
import com.casc.unittestagent.service.batch.*;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.ui.component.ReportDisclosurePanel;
import com.casc.unittestagent.writer.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.CoverageDisplay;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.progress.*;
import com.intellij.psi.*;
import org.jetbrains.annotations.NotNull;
import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** Modeless, frozen selection. Later batch results cannot alter the preview or its proof. */
public final class ClassDeliveryPanel extends DialogWrapper {
    private final Consumer<ClassDeliveryService.DeliveryGroups> onCommitted;
    private final Project project;
    private final ClassDeliveryService.Assembly assembly;
    private final PsiFile source;
    private final TestFileWriter writer = new TestFileWriter();
    private final TestFileWriter.PreparedWrite baseline;
    private final JTextArea preview = new JTextArea();
    private final JLabel status = new JLabel("选择已冻结。编辑合并结果后，验证完整测试类，再确认写入。");
    private final JButton validate = new JButton("验证完整测试类并测量"), commit = new JButton("确认写入");
    private final JButton retain = new JButton("筛选可运行用例");
    private final JButton improve = new JButton("提升业务类覆盖率");
    private final JTextArea detailsText = new JTextArea(5, 60);
    private final ReportDisclosurePanel details = new ReportDisclosurePanel("验证详情", new JScrollPane(detailsText), false);
    private final String provenance;
    private final Set<String> newMethodIds;
    private String selectionDetails = "";
    private GenerationResult verified;
    private TestFileWriter.PreparedWrite validatedWrite;
    private boolean running;
    private volatile boolean closed;
    private volatile ProgressIndicator indicator;

    public static void open(Project project, List<ClassDeliveryService.Draft> drafts, Runnable onCommitted) {
        open(project, drafts, retained -> onCommitted.run());
    }
    public static void open(Project project, List<ClassDeliveryService.Draft> drafts, Consumer<ClassDeliveryService.DeliveryGroups> onCommitted) {
        new ClassDeliveryPanel(project, drafts, onCommitted).show();
    }
    private ClassDeliveryPanel(Project project, List<ClassDeliveryService.Draft> drafts, Consumer<ClassDeliveryService.DeliveryGroups> onCommitted) {
        super(project, false); this.project = project; this.onCommitted = onCommitted; setModal(false); setTitle("UnitMind · 类级交付");
        for (var draft : drafts) if (!BatchTargetCollector.isCurrent(project, draft.target()))
            throw new IllegalStateException("所选源码已变化，请重新生成。");
        assembly = new ClassDeliveryService().assemble(drafts);
        provenance=drafts.stream().map(d->d.target().displayName()+" · 采用版本 "+com.casc.unittestagent.util.CodeFingerprint.sha256(d.result().getGeneratedTestFile().getContent()).substring(0,12))
                .collect(java.util.stream.Collectors.joining("\n"));
        var file = BatchTargetCollector.resolveSource(project, drafts.get(0).target().sourcePath());
        source = file == null ? null : PsiManager.getInstance(project).findFile(file);
        if (source == null) throw new IllegalStateException("源文件不可用。");
        baseline = writer.prepareClassDelivery(project, source, assembly.file(),
                assembly.targets().stream().map(t -> GenerationTarget.method(t.methodSignature())).toList());
        newMethodIds = ClassDeliveryService.newMethodIds(baseline);
        if (!CodeFingerprint.sha256(source.getText()).equals(assembly.targets().get(0).sourceHash()))
            throw new IllegalStateException("准备交付时源码已变化。");
        preview.setText(baseline.getContent()); preview.setCaretPosition(0);
        preview.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        preview.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { invalidateProof(); }
            public void removeUpdate(DocumentEvent e) { invalidateProof(); }
            public void changedUpdate(DocumentEvent e) { invalidateProof(); }
        });
        validate.addActionListener(e -> validatePreview(PreviewAction.VERIFY));
        retain.addActionListener(e -> validatePreview(PreviewAction.SELECT));
        retain.setEnabled(!newMethodIds.isEmpty());
        retain.setToolTipText("筛选本次新增的失败测试组，并重新验证完整预览，显示排除原因。");
        improve.addActionListener(e -> validatePreview(PreviewAction.SUPPLEMENT));
        improve.setEnabled(false);
        improve.setToolTipText("测量后，可用大模型按业务类中的行和分支缺口追加测试。");
        commit.addActionListener(e -> commit()); commit.setEnabled(false); init();
    }
    @Override protected JComponent createCenterPanel() {
        var panel = new JPanel(new BorderLayout(6, 6));
        var old = new JTextArea(baseline.getOriginalContent()); old.setEditable(false); old.setFont(preview.getFont());
        var split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, titled("现有文件", old), titled("合并预览（可编辑）", preview));
        split.setResizeWeight(0.4); split.setPreferredSize(new Dimension(1000, 580));
        panel.add(new JLabel(assembly.file().getClassName() + " · 本次 " + assembly.targets().size() + " 个方法 · "
                + baseline.getTargetFile().getAbsolutePath()), BorderLayout.NORTH);
        panel.add(split, BorderLayout.CENTER);
        var bottom = new JPanel(new BorderLayout()); var buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        detailsText.setEditable(false); detailsText.setLineWrap(true); detailsText.setWrapStyleWord(true);
        detailsText.setText(provenance);
        bottom.add(details, BorderLayout.NORTH);
        buttons.add(validate); buttons.add(retain); buttons.add(improve); buttons.add(commit);
        bottom.add(status, BorderLayout.CENTER); bottom.add(buttons, BorderLayout.SOUTH);
        panel.add(bottom, BorderLayout.SOUTH); return panel;
    }
    private JComponent titled(String title, JTextArea area) {
        var panel = new JPanel(new BorderLayout()); panel.add(new JLabel(title), BorderLayout.NORTH);
        panel.add(new JScrollPane(area), BorderLayout.CENTER); return panel;
    }
    @Override protected Action[] createActions() { return new Action[]{getCancelAction()}; }
    private void invalidateProof() {
        verified = null;
        validatedWrite = null;
        commit.setEnabled(false);
        improve.setEnabled(false);
        showDetails(provenance);
        status.setText("预览已修改，请重新验证。");
    }

    private enum PreviewAction {
        VERIFY("验证类级交付", "正在编译、执行完整测试类并采集覆盖率…"),
        SELECT("筛选可运行用例", "正在筛选本次新增测试组…"),
        SUPPLEMENT("提升业务类覆盖率", "正在按业务类缺口补测…");

        private final String title;
        private final String runningText;

        PreviewAction(String title, String runningText) {
            this.title = title;
            this.runningText = runningText;
        }
    }

    private void validatePreview(PreviewAction action) {
        if (running || (action == PreviewAction.SUPPLEMENT && !canImprove(verified))
                || (action == PreviewAction.SELECT && newMethodIds.isEmpty())) return;
        String code = preview.getText();
        var previous = verified;
        var config = CoverageConfigManager.load();
        showDetails(provenance);
        running = true; preview.setEditable(false); validate.setEnabled(false); commit.setEnabled(false);
        retain.setEnabled(false);
        improve.setEnabled(false);
        status.setText(action.runningText);
        new Task.Backgroundable(project, action.title, true) {
            private GenerationResult result;
            private UnitTestGenerationService.ClassCoverageImprovement improvement;
            @Override public void run(@NotNull ProgressIndicator progress) {
                indicator = progress;
                var service = new UnitTestGenerationService().withCoverageConfig(config);
                java.util.function.BooleanSupplier cancelled = () -> closed || progress.isCanceled();
                CoverageProgressListener listener = (text, fraction) -> progress.setText(text);
                if (action == PreviewAction.SUPPLEMENT) {
                    improvement = service.improveClassCoverage(project, source, previous, cancelled, listener);
                    result = improvement.verified();
                } else {
                    var context = com.casc.unittestagent.service.GenerationSnapshotFactory.runtimeCandidate(assembly.context(), code);
                    String targetPath = baseline.getTargetFile().getAbsolutePath();
                    result = action == PreviewAction.SELECT
                            ? service.retainRunnableClassDeliveryTests(project, source, context, code, targetPath,
                                    newMethodIds, cancelled, listener)
                            : service.runFinalTestRegressionWithCoverage(project, source, context, code,
                                    targetPath, cancelled, listener);
                }
                progress.checkCanceled();
            }
            private void finished() {
                indicator = null;
                running = false;
                preview.setEditable(true);
                validate.setEnabled(true);
                retain.setEnabled(!newMethodIds.isEmpty());
            }

            @Override public void onSuccess() {
                if (closed) return; finished();
                String verifiedCode = result == null ? code : result.getGeneratedTestFile().getContent();
                String codeHash = CodeFingerprint.sha256(verifiedCode);
                var selection = action == PreviewAction.SELECT && result != null
                        ? result.getRunnableTestSelectionReport() : null;
                boolean selectionPassed = selection == null || selection.getStatus() == RunnableTestSelectionReport.Status.PASSED;
                boolean sourceCurrent = BatchTargetCollector.isCurrent(project, assembly.targets().get(0));
                boolean passed = result != null && result.getValidationResult().isPassedFor(codeHash)
                        && result.getRuntimeValidationReport().isPassedFor(codeHash, assembly.targets().get(0).sourceHash())
                        && sourceCurrent && selectionPassed;
                if (selection != null) {
                    selectionDetails = formatSelection(selection, passed);
                    details.setExpanded(true);
                }
                if (passed && action != PreviewAction.VERIFY && !code.equals(verifiedCode)) preview.setText(verifiedCode);
                verified = passed ? result : null;
                validatedWrite = passed ? writer.withPreviewContent(baseline, verifiedCode) : null;
                commit.setEnabled(passed);
                improve.setEnabled(passed && canImprove(result));
                var measured = result == null ? null : result.getFinalTestFileReport();
                var coverage = measured == null ? null : measured.getClassCoverage();
                var coverageOutcome = coverageOutcome(coverage, config);
                String coverageDetails = coverage != null && coverage.isAvailable()
                        ? "业务类覆盖率 · 行 " + metric(coverage.getLine()) + " · 分支 " + metric(coverage.getBranch())
                        : "业务类覆盖率不可用";
                if (measured != null && !measured.getMethodCoverage().getMessage().isBlank()) {
                    coverageDetails += "\n" + measured.getMethodCoverage().getMessage();
                }
                if (measured != null && !measured.getClassGaps().isEmpty()) {
                    coverageDetails += "\n" + formatGaps(measured.getClassGaps());
                }
                if (improvement != null) {
                    coverageDetails += "\n类级补测 " + improvement.rounds() + " 轮，模型请求 " + improvement.modelRequests()
                            + " 次。" + improvement.message();
                }
                showDetails(coverageDetails + "\n" + provenance
                        + "\n覆盖率统计包含最终合并文件中的已有测试。未纳入方法仍计入业务类分母。");
                commit.setText(passed && coverageOutcome == CoverageOutcome.BELOW_TARGET
                        ? "写入当前部分结果" : "确认写入");
                if (passed) {
                    status.setText("JUnit 通过 · " + coverageOutcome.label
                            + (improvement == null ? "" : " · 补测 " + improvement.rounds() + " 轮"));
                } else if (!sourceCurrent) {
                    status.setText("被测源码已变化，请重新打开合并预览。");
                } else {
                    String reason = result == null ? "未返回结果" : result.getRuntimeValidationReport().getMessage();
                    if (!selectionPassed) reason = selection.getMessage();
                    status.setText("验证未通过。" + reason);
                }
            }
            @Override public void onCancel() {
                if (closed) return;
                finished();
                if (action != PreviewAction.VERIFY) {
                    boolean current = BatchTargetCollector.isCurrent(project, assembly.targets().get(0));
                    commit.setEnabled(current && validatedWrite != null);
                    improve.setEnabled(current && canImprove(previous));
                }
                status.setText(action.title + "已取消。");
            }
            @Override public void onThrowable(@NotNull Throwable error) {
                if (closed) return;
                finished();
                invalidateProof();
                status.setText(action.title + "失败。原因是 " + error.getMessage());
            }
        }.queue();
    }

    private void showDetails(String text) {
        detailsText.setText(selectionDetails.isBlank() ? text : text + "\n\n" + selectionDetails);
        detailsText.setCaretPosition(0);
    }

    private static String formatSelection(RunnableTestSelectionReport selection, boolean applied) {
        var text = new StringBuilder("最近一次筛选 · ").append(selection.getMessage());
        if (!applied) text.append("\n预览保留筛选前的版本。");
        selection.getExcludedTests().forEach(test -> text.append(applied ? "\n已排除 " : "\n拟排除 ")
                .append(test.testId()).append(" · ").append(test.reason()));
        if (!selection.getArchivePath().isBlank()) text.append("\n原预览记录 · ").append(selection.getArchivePath());
        return text.toString();
    }

    private static boolean canImprove(GenerationResult result) {
        return result != null && result.getFinalTestFileReport().getClassGaps().stream().anyMatch(gap -> gap.getEntryPoint() != null);
    }

    private static String formatGaps(List<CoverageGap> gaps) {
        long routed = gaps.stream().filter(gap -> gap.getEntryPoint() != null).count();
        var out = new StringBuilder("业务类缺口 ").append(gaps.size()).append(" 项，已定位补测入口 ").append(routed).append(" 项。");
        gaps.stream().limit(12).forEach(gap -> {
            out.append("\n第 ").append(gap.getLineNumber()).append(" 行 · ")
                    .append(gap.getKind() == CoverageGap.Kind.BRANCH
                            ? "未覆盖分支 " + gap.getMissedCount() + "/" + gap.getTotalCount() : "未执行");
            if (gap.getEntryPoint() != null) out.append(" · ").append(gap.getEntryPoint().callPath());
        });
        if (gaps.size() > 12) out.append("\n其余 ").append(gaps.size() - 12).append(" 项已省略。");
        return out.toString();
    }
    enum CoverageOutcome {
        REACHED("业务类覆盖达到目标"), BELOW_TARGET("业务类覆盖未达目标"),
        NOT_APPLICABLE("业务类覆盖目标不适用"), UNAVAILABLE("业务类覆盖率不可用");

        private final String label;
        CoverageOutcome(String label) { this.label = label; }
    }

    static CoverageOutcome coverageOutcome(CoverageSnapshot coverage, CoverageConfig config) {
        if (coverage == null || !coverage.isAvailable()) return CoverageOutcome.UNAVAILABLE;
        var line = coverage.getLine();
        var branch = coverage.getBranch();
        if (!line.isApplicable() && !branch.isApplicable()) return CoverageOutcome.NOT_APPLICABLE;
        return (!line.isApplicable() || line.getRate() >= config.getLineThreshold())
                && (!branch.isApplicable() || branch.getRate() >= config.getBranchThreshold())
                ? CoverageOutcome.REACHED : CoverageOutcome.BELOW_TARGET;
    }

    private String metric(CoverageMetric value) {
        if (!value.isApplicable()) return "不适用";
        return CoverageDisplay.percent(value.getRate()) + " (" + value.getCovered() + "/" + value.getTotal() + ")";
    }
    private void commit() {
        if (verified == null || validatedWrite == null || running) return;
        var result = verified;
        var prepared = validatedWrite;
        running = true;
        preview.setEditable(false);
        validate.setEnabled(false);
        retain.setEnabled(false);
        improve.setEnabled(false);
        commit.setEnabled(false);
        status.setText("正在核验写入证据…");
        new Task.Backgroundable(project, "核验类级交付证据", true) {
            private TestFileWriter.VerifiedWrite proof;
            private ClassDeliveryService.DeliveryGroups groups;

            @Override public void run(@NotNull ProgressIndicator progress) {
                indicator = progress;
                progress.checkCanceled();
                if (closed) return;
                groups = ClassDeliveryService.compareGroups(baseline.getContent(), prepared.getContent(), assembly.file().getClassName());
                proof = writer.verifyForCommit(project, prepared, result.getValidationResult(), result.getRuntimeValidationReport(), false);
            }

            @Override public void onSuccess() {
                if (closed || proof == null) return;
                if (verified != result || validatedWrite != prepared) return;
                try {
                    writer.commitVerified(proof);
                    verified = null;
                    validatedWrite = null;
                    status.setText("已写入 " + baseline.getTargetFile().getAbsolutePath());
                    onCommitted.accept(groups);
                } catch (RuntimeException error) {
                    onThrowable(error);
                }
            }

            @Override public void onCancel() {
                if (!closed) status.setText("写入已取消。");
            }

            @Override public void onThrowable(@NotNull Throwable error) {
                if (closed) return;
                invalidateProof();
                status.setText("写入失败。请重新打开合并预览。原因是 " + error.getMessage());
            }

            @Override public void onFinished() {
                if (proof != null) proof.close();
                indicator = null;
                running = false;
                if (closed) return;
                preview.setEditable(true);
                validate.setEnabled(true);
                retain.setEnabled(!newMethodIds.isEmpty());
                commit.setEnabled(verified != null && validatedWrite != null);
                improve.setEnabled(commit.isEnabled() && canImprove(verified));
            }
        }.queue();
    }
    @Override protected void dispose() { closed = true; if (indicator != null) indicator.cancel(); super.dispose(); }
}
