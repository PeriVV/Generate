package com.casc.unittestagent.ui;

import com.casc.unittestagent.coverage.CoverageConfig;
import com.casc.unittestagent.coverage.CoverageConfigManager;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.llm.LlmConfigManager;
import com.casc.unittestagent.llm.OpenAiCompatibleLlmClient;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.Nullable;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * UnitMind 设置窗口。
 * 该窗口保留测试数据范围配置入口，并新增 OpenAI-compatible 大模型配置。
 */
public class UnitMindSettingsDialog extends DialogWrapper {
    private final Project project;
    private final JCheckBox enabled = new JCheckBox("启用大模型");
    private final JTextField apiUrl = new JTextField();
    private final JPasswordField apiKey = new JPasswordField();
    private final JTextField model = new JTextField();
    private final JSpinner timeoutSeconds = new JSpinner(new SpinnerNumberModel(180, 1, 600, 1));
    private final JSpinner workflowTimeoutSeconds = new JSpinner(new SpinnerNumberModel(
            Long.valueOf(LlmConfig.DEFAULT_WORKFLOW_TIMEOUT_SECONDS), Long.valueOf(1), Long.valueOf(Long.MAX_VALUE), Long.valueOf(1)));
    private final JSpinner workflowMaxModelRequests = new JSpinner(new SpinnerNumberModel(
            LlmConfig.DEFAULT_WORKFLOW_MAX_MODEL_REQUESTS, 0, Integer.MAX_VALUE, 1));
    private final JSpinner maxTokens = new JSpinner(new SpinnerNumberModel(
            LlmConfig.DEFAULT_MAX_TOKENS, 256, LlmConfig.MAX_TOKENS_UPPER_BOUND, 256));
    private final JSpinner compileRepairRounds = new JSpinner(new SpinnerNumberModel(5, 0, 30, 1));
    private final JSpinner temperature = new JSpinner(new SpinnerNumberModel(0.2, 0.0, 2.0, 0.1));
    private final JCheckBox fallbackToRuleBased = new JCheckBox("失败时使用规则兜底");
    private final JCheckBox thinkingMode = new JCheckBox("启用思考模式（推理模型）");
    private final JCheckBox streaming = new JCheckBox("流式接收模型回复（推荐）");
    private final JCheckBox incrementalGeneration = new JCheckBox("逐批生成，首批通过即可审阅（试用）");
    private final JLabel apiKeyStatus = new JLabel();
    private final java.util.concurrent.atomic.AtomicBoolean connectionCancelled = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean saving;
    private boolean resolvingConnection;
    private final JButton testConnection = new JButton("测试连接 / 诊断");
    private final JSpinner lineCoverage = new JSpinner(new SpinnerNumberModel(90, 0, 100, 1));
    private final JSpinner branchCoverage = new JSpinner(new SpinnerNumberModel(80, 0, 100, 1));
    private final JSpinner coverageRounds = new JSpinner(new SpinnerNumberModel(5, 0, 30, 1));
    private final JSpinner coverageRepairRounds = new JSpinner(new SpinnerNumberModel(5, 0, 30, 1));
    private final JSpinner coverageTimeout = new JSpinner(new SpinnerNumberModel(60, 5, 600, 5));
    private final JCheckBox strictOracleGate = new JCheckBox("严格 Oracle 准出（禁止自动修改断言）");
    private final JSpinner maxEvidenceResumes = new JSpinner(new SpinnerNumberModel(2, 0, 5, 1));

    public UnitMindSettingsDialog(@Nullable Project project) {
        super(project);
        this.project = project;
        setTitle("UnitMind 设置");
        setOKButtonText("保存");
        setCancelButtonText("取消");
        load();
        init();
        com.intellij.openapi.util.Disposer.register(getDisposable(), () -> connectionCancelled.set(true));
        loadKeyStatus();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(0, 10));
        var tabs = new javax.swing.JTabbedPane();
        tabs.setName("unitmind.settings.tabs");
        tabs.addTab("模型与生成", settingsPage("配置模型连接，按需调整生成参数。", llmPanel()));
        tabs.addTab("验证与覆盖率", settingsPage("设置运行预算和覆盖目标；写入前仍会验证完整测试类。", coveragePanel()));
        root.add(tabs, BorderLayout.CENTER);
        root.add(testDataPanel(), BorderLayout.SOUTH);
        root.setPreferredSize(com.intellij.util.ui.JBUI.size(640, 480));
        return root;
    }

    private JComponent settingsPage(String description, JComponent settings) {
        var page = new JPanel(new BorderLayout(0, 12));
        page.setBorder(com.intellij.util.ui.JBUI.Borders.empty(12));
        page.add(com.casc.unittestagent.ui.component.UnitMindUi.description(description), BorderLayout.NORTH);
        page.add(settings, BorderLayout.CENTER);
        var aligned = new JPanel(new BorderLayout());
        aligned.add(page, BorderLayout.NORTH);
        var scroll = new com.intellij.ui.components.JBScrollPane(aligned);
        scroll.setBorder(com.intellij.util.ui.JBUI.Borders.empty());
        scroll.setHorizontalScrollBarPolicy(javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.getVerticalScrollBar().setUnitIncrement(com.intellij.util.ui.JBUI.scale(16));
        return scroll;
    }

    @Override
    protected void doOKAction() {
        if (saving) return;
        LlmConfig config = configFromUi();
        if (!validateModelSettings(config)) return;
        boolean confirmPrivacy = config.isEnabled() && !LlmConfigManager.loadSettings().isEnabled()
                && !LlmConfigManager.isPrivacyConfirmed();
        if (confirmPrivacy) {
            int confirmed = Messages.showOkCancelDialog(project,
                    "UnitMind 将把当前被测方法源码、静态分析结果、测试场景和你填写的 Mock 需求发送到你配置的大模型接口，用于生成 Mock 策略和测试代码。请确认该接口符合你的代码安全要求。",
                    "UnitMind 大模型安全提示", "确认启用", "取消", Messages.getWarningIcon());
            if (confirmed != Messages.OK) return;
        }
        String typedKey = typedKey();
        CoverageConfig coverage = coverageFromUi();
        setSaving(true);
        runCredentialTask(() -> {
            if (config.isEnabled() && LlmConfigManager.resolveApiKey(typedKey).isBlank()) return false;
            LlmConfigManager.save(config, typedKey);
            CoverageConfigManager.save(coverage);
            if (confirmPrivacy) LlmConfigManager.setPrivacyConfirmed(true);
            return true;
        }, saved -> {
            setSaving(false);
            if (saved) {
                super.doOKAction();
            } else {
                apiKeyStatus.setText("未保存 API Key");
                Messages.showErrorDialog(project, "启用大模型时必须配置 API Key，或设置环境变量 "
                        + LlmConfigManager.apiKeyEnvironmentName() + "。", "UnitMind 大模型配置错误");
            }
        }, () -> {
            setSaving(false);
            apiKeyStatus.setText("无法保存设置");
            Messages.showErrorDialog(project, "无法保存设置，请检查 IDEA 密码存储后重试。", "UnitMind 设置");
        });
    }

    @Override
    public void doCancelAction() {
        if (!saving) super.doCancelAction();
    }

    private void setSaving(boolean value) {
        saving = value;
        setOKActionEnabled(!value);
        getCancelAction().setEnabled(!value);
        testConnection.setEnabled(!value && !resolvingConnection);
        if (value) apiKeyStatus.setText("正在保存设置...");
    }

    private CoverageConfig coverageFromUi() {
        CoverageConfig coverage = new CoverageConfig();
        coverage.setLineThreshold(((Integer) lineCoverage.getValue()) / 100.0d);
        coverage.setBranchThreshold(((Integer) branchCoverage.getValue()) / 100.0d);
        coverage.setMaxRounds((Integer) coverageRounds.getValue());
        coverage.setMaxRepairRounds((Integer) coverageRepairRounds.getValue());
        coverage.setExecutionTimeoutSeconds((Integer) coverageTimeout.getValue());
        coverage.setStrictOracleGate(strictOracleGate.isSelected());
        coverage.setMaxEvidenceResumes((Integer) maxEvidenceResumes.getValue());
        return coverage;
    }

    private JPanel testDataPanel() {
        JPanel panel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        JButton testDataConfig = new JButton("测试数据范围配置");
        testDataConfig.addActionListener(event -> new TestDataRangeConfigDialog(project).show());
        panel.add(testDataConfig);
        return panel;
    }

    private JPanel llmPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints constraints = new GridBagConstraints();
        constraints.insets = new Insets(4, 4, 4, 4);
        constraints.fill = GridBagConstraints.HORIZONTAL;
        constraints.gridx = 0;
        constraints.gridy = 0;
        constraints.gridwidth = 2;
        constraints.weightx = 1;
        panel.add(enabled, constraints);

        addRow(panel, constraints, 1, "API 地址", apiUrl);
        addRow(panel, constraints, 2, "API Key", apiKey);
        addRow(panel, constraints, 3, "模型名称", model);
        timeoutSeconds.setToolTipText("等待网络读写的上限。单次请求最多为该值的 3 倍，也受任务剩余时间限制。");
        addRow(panel, constraints, 4, "读写空闲超时（秒）", timeoutSeconds);
        workflowTimeoutSeconds.setToolTipText("单个生成任务的总时限，包括预检、模型调用、编译和运行验证。批量生成按方法应用此设置。");
        addRow(panel, constraints, 5, "生成任务总时限（秒）", workflowTimeoutSeconds);
        workflowMaxModelRequests.setToolTipText("单个生成任务最多发送的模型请求数，包含自动重试。设为 0 时不发送模型请求。");
        addRow(panel, constraints, 6, "每个任务最多模型请求", workflowMaxModelRequests);
        addRow(panel, constraints, 7, "最大输出长度", maxTokens);
        addRow(panel, constraints, 8, "温度", temperature);
        addRow(panel, constraints, 9, "最多编译修复轮次", compileRepairRounds);

        constraints.gridx = 1;
        constraints.gridy = 10;
        constraints.gridwidth = 1;
        thinkingMode.setToolTipText("适合 MiniMax-M2、DeepSeek-V4 等推理模型：不再强制关闭模型思考、"
                + "不发送 JSON 模式参数，并把最大输出长度自动抬到 " + LlmConfig.THINKING_MIN_OUTPUT_TOKENS
                + " 以上（推理内容与最终代码共享输出预算）。");
        // 勾选时把输出预算一次性抬到思考模式下限，用户仍可自行调大；取消勾选不回改，避免覆盖用户选择。
        thinkingMode.addItemListener(event -> {
            if (thinkingMode.isSelected()
                    && ((Integer) maxTokens.getValue()) < LlmConfig.THINKING_MIN_OUTPUT_TOKENS) {
                maxTokens.setValue(LlmConfig.THINKING_MIN_OUTPUT_TOKENS);
            }
        });
        panel.add(fallbackToRuleBased, constraints);

        constraints.gridx = 0;
        constraints.gridy = 11;
        panel.add(thinkingMode, constraints);

        constraints.gridx = 1;
        constraints.gridy = 11;
        panel.add(apiKeyStatus, constraints);

        constraints.gridx = 1;
        constraints.gridy = 12;
        testConnection.addActionListener(event -> testConnection());
        panel.add(testConnection, constraints);

        constraints.gridx = 1;
        constraints.gridy = 13;
        constraints.gridx = 0;
        constraints.gridwidth = 2;
        panel.add(com.casc.unittestagent.ui.component.UnitMindUi.description(
                "API Key 优先读取环境变量 " + LlmConfigManager.apiKeyEnvironmentName()
                        + "；输入新 Key 后保存到 IDEA 密码存储。"), constraints);
        constraints.gridx = 0;
        constraints.gridy = 12;
        constraints.gridwidth = 1;
        streaming.setToolTipText("生成与连接测试使用相同协议；逐步接收长代码/推理，避免一直等待完整响应。不支持 stream 参数的网关可取消勾选。");
        panel.add(streaming, constraints);
        constraints.gridx = 0; constraints.gridy = 14; constraints.gridwidth = 2;
        incrementalGeneration.setToolTipText("首批优先正常场景，允许多个具体用例；后续追加独立场景，保留通过版本，审阅文本由你选择切换。");
        panel.add(incrementalGeneration, constraints);
        return panel;
    }

    private JPanel coveragePanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints constraints = new GridBagConstraints();
        constraints.insets = new Insets(4, 4, 4, 4);
        constraints.fill = GridBagConstraints.HORIZONTAL;
        addRow(panel, constraints, 0, "行覆盖率目标（%）", lineCoverage);
        addRow(panel, constraints, 1, "分支覆盖率目标（%）", branchCoverage);
        addRow(panel, constraints, 2, "最多覆盖率探索轮次", coverageRounds);
        addRow(panel, constraints, 3, "最多失败修复轮次", coverageRepairRounds);
        addRow(panel, constraints, 4, "单轮执行超时（秒）", coverageTimeout);
        addRow(panel, constraints, 5, "证据续修最大次数", maxEvidenceResumes);
        constraints.gridx = 0;
        constraints.gridy = 6;
        constraints.gridwidth = 2;
        strictOracleGate.setToolTipText("开启后，凡是模型判定“测试期望写错、需要修改断言”的自动修复一律不应用："
                + "闭环立即停止并标记 NEEDS_REVIEW，保留原失败测试与证据，由你人工确认是被测代码缺陷还是测试问题。"
                + "适合担心自动修复掩盖产品缺陷的场景；默认关闭，沿用权威分级仲裁。");
        panel.add(strictOracleGate, constraints);
        return panel;
    }

    private void addRow(JPanel panel, GridBagConstraints constraints, int row, String label, JComponent component) {
        constraints.gridwidth = 1;
        constraints.weightx = 0;
        constraints.gridx = 0;
        constraints.gridy = row;
        var fieldLabel = new JLabel(label);
        fieldLabel.setLabelFor(component);
        panel.add(fieldLabel, constraints);
        constraints.weightx = 1;
        constraints.gridx = 1;
        panel.add(component, constraints);
    }

    private void load() {
        LlmConfig config = LlmConfigManager.loadSettings();
        enabled.setSelected(config.isEnabled());
        apiUrl.setText(config.getApiUrl());
        apiKey.setText("");
        model.setText(config.getModel());
        timeoutSeconds.setValue(config.getTimeoutSeconds());
        workflowTimeoutSeconds.setValue(config.getWorkflowTimeoutSeconds());
        workflowMaxModelRequests.setValue(config.getWorkflowMaxModelRequests());
        maxTokens.setValue(config.getMaxTokens());
        compileRepairRounds.setValue(config.getMaxCompileRepairRounds());
        temperature.setValue(config.getTemperature());
        fallbackToRuleBased.setSelected(config.isFallbackToRuleBased());
        thinkingMode.setSelected(config.isThinkingMode());
        streaming.setSelected(config.isStreaming());
        incrementalGeneration.setSelected(config.isIncrementalGeneration());
        CoverageConfig coverage = CoverageConfigManager.load();
        lineCoverage.setValue((int) Math.round(coverage.getLineThreshold() * 100));
        branchCoverage.setValue((int) Math.round(coverage.getBranchThreshold() * 100));
        coverageRounds.setValue(coverage.getMaxRounds());
        coverageRepairRounds.setValue(coverage.getMaxRepairRounds());
        coverageTimeout.setValue(coverage.getExecutionTimeoutSeconds());
        strictOracleGate.setSelected(coverage.isStrictOracleGate());
        maxEvidenceResumes.setValue(coverage.getMaxEvidenceResumes());
    }

    private LlmConfig configFromUi() {
        LlmConfig config = new LlmConfig();
        config.setEnabled(enabled.isSelected());
        config.setApiUrl(apiUrl.getText());
        config.setModel(model.getText());
        config.setTimeoutSeconds((Integer) timeoutSeconds.getValue());
        config.setWorkflowTimeoutSeconds(((Number) workflowTimeoutSeconds.getValue()).longValue());
        config.setWorkflowMaxModelRequests((Integer) workflowMaxModelRequests.getValue());
        config.setMaxTokens((Integer) maxTokens.getValue());
        config.setMaxCompileRepairRounds((Integer) compileRepairRounds.getValue());
        config.setTemperature(((Number) temperature.getValue()).doubleValue());
        config.setFallbackToRuleBased(fallbackToRuleBased.isSelected());
        config.setThinkingMode(thinkingMode.isSelected());
        config.setStreaming(streaming.isSelected());
        config.setIncrementalGeneration(incrementalGeneration.isSelected());
        return config;
    }

    private boolean validateModelSettings(LlmConfig config) {
        if (!config.isEnabled()) {
            return true;
        }
        if (config.getApiUrl() == null || config.getApiUrl().isBlank()) {
            Messages.showErrorDialog(project, "启用大模型时必须配置 API 地址。", "UnitMind 大模型配置错误");
            return false;
        }
        if (config.getModel() == null || config.getModel().isBlank()) {
            Messages.showErrorDialog(project, "启用大模型时必须配置模型名称。", "UnitMind 大模型配置错误");
            return false;
        }
        return true;
    }

    private void loadKeyStatus() {
        apiKeyStatus.setText("正在读取 API Key 状态...");
        runCredentialTask(() -> LlmConfigManager.load().maskedApiKey(), mask -> {
            if (saving) return;
            apiKey.setToolTipText(mask);
            apiKeyStatus.setText(mask.isBlank() ? "未保存 API Key" : "已保存 API Key：" + mask);
        }, () -> {
            if (!saving) apiKeyStatus.setText("无法读取 API Key，请检查 IDEA 密码存储。");
        });
    }

    private String typedKey() {
        char[] password = apiKey.getPassword();
        try { return new String(password); }
        finally { Arrays.fill(password, '\0'); }
    }

    private void testConnection() {
        if (saving || resolvingConnection) return;
        LlmConfig config = configFromUi();
        String typedKey = typedKey();
        resolvingConnection = true;
        testConnection.setEnabled(false);
        runCredentialTask(() -> LlmConfigManager.resolveApiKey(typedKey), key -> {
            resolvingConnection = false;
            testConnection.setEnabled(!saving);
            if (saving) return;
            config.setApiKey(key);
            new LlmConnectionDiagnosticsDialog(project, config, () -> connectionCancelled.get()
                    || project != null && project.isDisposed()).show();
        }, () -> {
            resolvingConnection = false;
            testConnection.setEnabled(!saving);
            if (!saving) Messages.showErrorDialog(project, "无法读取 API Key，请检查 IDEA 密码存储或重新输入。", "UnitMind 连接诊断");
        });
    }

    private <T> void runCredentialTask(Supplier<T> task, Consumer<T> onSuccess, Runnable onFailure) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                T result = task.get();
                SwingUtilities.invokeLater(() -> {
                    if (isDialogActive()) onSuccess.accept(result);
                });
            } catch (RuntimeException failure) {
                SwingUtilities.invokeLater(() -> {
                    if (isDialogActive()) onFailure.run();
                });
            }
        });
    }

    private boolean isDialogActive() {
        return !connectionCancelled.get() && (project == null || !project.isDisposed());
    }
}
