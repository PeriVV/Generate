package com.casc.unittestagent.service;

import com.casc.unittestagent.llm.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.progress.ProcessCanceledException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** View-owned asynchronous explanation. Every callback and cached result belongs to one exact failure snapshot. */
public final class FailureReviewController implements Disposable {
    public enum Phase { EMPTY, DISABLED, RUNNING, READY, FAILED, CANCELLED }
    public record State(Phase phase, FailureReviewExplanation explanation, String message) {
        public static State empty() { return new State(Phase.EMPTY, null, ""); }
    }
    @FunctionalInterface public interface Interpreter {
        FailureReviewExplanation explain(FailureReviewRequest request, LlmConfig settings, BooleanSupplier cancelled) throws Exception;
    }
    private static final class Run {
        final String key; final AtomicBoolean cancelled = new AtomicBoolean();
        Run(String key) { this.key = key; }
    }
    private final Executor worker, ui;
    private final Interpreter interpreter;
    private final Consumer<State> changed;
    private final Map<String, State> cache = new LinkedHashMap<>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, State> eldest) { return size() > 8; }
    };
    private State state = State.empty();
    private String key = "";
    private FailureReviewRequest selected;
    private LlmConfig settings;
    private Run active;
    private boolean disposed;

    public FailureReviewController(Executor worker, Executor ui, Interpreter interpreter, Consumer<State> changed) {
        this.worker = worker; this.ui = ui; this.interpreter = interpreter; this.changed = changed;
    }
    public State state() { return state; }
    public void select(FailureReviewRequest request, LlmConfig config) {
        if (disposed) return;
        if (request == null) { clear(); return; }
        String next = CodeFingerprint.sha256(request.fingerprint() + "|" + config.getApiUrl() + "|" + config.getModel()
                + "|" + config.isThinkingMode() + "|" + config.isEnabled());
        if (key.equals(next)) { settings = config.copy(); return; }
        cancelActive(); key = next; selected = request; settings = config.copy();
        if (!config.isEnabled()) { publish(new State(Phase.DISABLED, null, "启用模型后可提供 AI 报错解读。")); return; }
        var cached = cache.get(key);
        if (cached != null) { publish(cached); return; }
        start();
    }
    public void retry() {
        if (disposed || selected == null || settings == null || !settings.isEnabled() || active != null) return;
        cache.remove(key); start();
    }
    public void stop() {
        if (active == null) return;
        cancelActive(); publish(new State(Phase.CANCELLED, null, "已停止解读，可直接查看下方原始报错。"));
    }
    public void clear() {
        cancelActive(); key = ""; selected = null; settings = null;
        if (state.phase() != Phase.EMPTY) publish(State.empty());
    }
    private void start() {
        Run run = new Run(key); active = run;
        var request = selected; var config = settings.copy();
        publish(new State(Phase.RUNNING, null, "正在整理失败原因和人工检查建议…"));
        try { worker.execute(() -> {
            State result;
            try {
                if (run.cancelled.get()) return;
                var explanation = interpreter.explain(request, config, run.cancelled::get);
                if (explanation == null) throw new LlmResponseFormatException("空的报错解读");
                result = new State(Phase.READY, explanation, "");
            } catch (ProcessCanceledException | java.util.concurrent.CancellationException cancelled) {
                result = new State(Phase.CANCELLED, null, "解读已停止，原始报错已保留。");
            } catch (Exception | LinkageError unavailable) {
                result = new State(Phase.FAILED, null, "暂时无法生成解读，可重试或直接查看下方原始报错。");
            }
            State completed = result;
            ui.execute(() -> {
                if (disposed || active != run || run.cancelled.get() || !key.equals(run.key)) return;
                active = null; cache.put(key, completed); publish(completed);
            });
        }); } catch (RuntimeException unavailable) {
            active = null; var failed = new State(Phase.FAILED, null, "解读任务未能启动，可稍后重试。");
            cache.put(key, failed); publish(failed);
        }
    }
    private void cancelActive() {
        if (active == null) return;
        active.cancelled.set(true);
        cache.put(active.key, new State(Phase.CANCELLED, null, "解读已停止，可按需重试。")); active = null;
    }
    private void publish(State next) { state = next; changed.accept(next); }
    @Override public void dispose() { if (disposed) return; clear(); disposed = true; cache.clear(); }
}
