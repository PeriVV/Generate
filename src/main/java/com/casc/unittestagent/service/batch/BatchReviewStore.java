package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.service.GenerationEvidenceInvalidator;
import com.casc.unittestagent.util.CodeFingerprint;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Selected review drafts outlive views. Queue revisions never implicitly replace user-selected text. */
@Service(Service.Level.PROJECT)
public final class BatchReviewStore implements Disposable {
    // Bound the full model loaded for a single selected draft. The catalogue streams metadata only.
    static final long MAX_DRAFT_BYTES = 64L * 1024 * 1024;
    public record Key(String batchId, String targetId, String sourceHash) {
        public Key { Objects.requireNonNull(batchId); Objects.requireNonNull(targetId); Objects.requireNonNull(sourceHash); }
        String fingerprint() { return CodeFingerprint.sha256(batchId + "|" + targetId + "|" + sourceHash); }
    }
    private record Edit(String code, String hash) { }
    private record Draft(GenerationResult result, boolean busy, long revision, String committedHash,
                         String codeHash, BatchExecutionEvidence.Assessment assessment, Edit edit, boolean userEdited) {
        String selectedHash() { return edit == null ? codeHash : edit.hash(); }
        String selectedCode() {
            return edit == null ? result.getGeneratedTestFile() == null ? "" : result.getGeneratedTestFile().getContent() : edit.code();
        }
    }
    public record SavedReview(Key key, BatchTarget target) { @Override public String toString() { return target.displayName() + " · 批次 " + key.batchId().substring(0,Math.min(8,key.batchId().length())); } }
    private record SavedFile(SavedReview review, long updatedAt) { }
    private final Map<Key, Draft> drafts = new HashMap<>();
    private final Map<Key, BatchTarget> targets = new HashMap<>();
    private final Set<Key> dirty = new HashSet<>();
    private final Set<String> protectedBatches = ConcurrentHashMap.newKeySet();
    private volatile boolean disposed;
    private final Object ioLock = new Object();
    private final Path directory;
    private final java.util.function.Consumer<String> reportSaveFailure;
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "unitmind-review-checkpoints"); t.setDaemon(true); return t;
    });
    private ScheduledFuture<?> pending;
    private long revision;
    private String persistenceError = "";
    public BatchReviewStore(Project project) {
        this(Path.of(PathManager.getSystemPath(), "unitmind", "reviews", CodeFingerprint.sha256(
                Objects.toString(project.getBasePath(), project.getName())).substring(0, 16)),
                message -> com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() -> {
                    if (!project.isDisposed()) com.intellij.openapi.wm.StatusBar.Info.set(message, project);
                }));
    }
    public BatchReviewStore(Path directory) { this(directory, ignored -> {}); }
    private BatchReviewStore(Path directory, java.util.function.Consumer<String> reportSaveFailure) {
        this.directory = directory;
        this.reportSaveFailure = reportSaveFailure;
    }
    public static BatchReviewStore get(Project project) { return project.getService(BatchReviewStore.class); }
    public synchronized void register(Key key, BatchTarget target) { targets.put(key,target); protectBatch(key.batchId()); }
    public Path directory() { return directory; }
    /** A batch used during this project lifetime is never a cleanup candidate. */
    public void protectBatch(String id) { protectedBatches.add(id); }
    public Set<String> protectedBatchIds() { return Set.copyOf(protectedBatches); }
    public List<SavedReview> savedReviews() { return savedReviews(() -> false); }

    public List<SavedReview> savedReviews(java.util.function.BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || disposed) throw new CancellationException();
        flush();
        var saved = new LinkedHashMap<Key, SavedReview>();
        synchronized (this) {
            targets.forEach((key, target) -> {
                if (drafts.containsKey(key)) saved.put(key, new SavedReview(key, target));
            });
        }
        var entries = new ArrayList<SavedFile>();
        if (Files.isDirectory(directory)) {
            try (var files = Files.newDirectoryStream(directory, "*.json")) {
                for (Path file : files) {
                    if (cancelled.getAsBoolean() || disposed) throw new CancellationException();
                    try {
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                        var json = catalogueMetadata(file);
                        if (!json.has("target")) continue;
                        var targetInfo = json.getJSONObject("target");
                        var key = new Key(json.getString("batchId"), json.getString("targetId"), json.getString("sourceHash"));
                        if (!file.getFileName().toString().equals(key.fingerprint() + ".json")) continue;
                        var target = new BatchTarget(key.targetId(), targetInfo.getString("sourcePath"),
                                targetInfo.getString("methodSignature"), key.sourceHash(), targetInfo.getString("displayName"));
                        entries.add(new SavedFile(new SavedReview(key, target), Files.getLastModifiedTime(file).toMillis()));
                    } catch (IOException | org.json.JSONException | IllegalArgumentException | IllegalStateException ignored) {
                        // Continue listing readable drafts when an entry is corrupt or has been removed.
                    }
                }
            } catch (IOException | DirectoryIteratorException error) {
                synchronized (this) { persistenceError = "历史草稿不可用：" + error.getMessage(); }
            }
        }
        if (cancelled.getAsBoolean() || disposed) throw new CancellationException();
        entries.sort(Comparator.comparingLong(SavedFile::updatedAt).reversed()
                .thenComparing(entry -> entry.review().key().fingerprint()));
        var ordered = new LinkedHashMap<Key, SavedReview>();
        synchronized (this) {
            for (var entry : entries) {
                var review = entry.review();
                ordered.putIfAbsent(review.key(), saved.getOrDefault(review.key(), review));
                targets.putIfAbsent(review.key(), review.target());
            }
        }
        saved.forEach(ordered::putIfAbsent);
        return List.copyOf(ordered.values());
    }

    /** Older checkpoints store the entire result graph inline with the identity. */
    static JSONObject catalogueMetadata(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("草稿文件不可读");
        try (var reader = new com.google.gson.stream.JsonReader(Files.newBufferedReader(file))) {
            var metadata = new JSONObject();
            reader.beginObject();
            while (reader.hasNext()) {
                String field = reader.nextName();
                switch (field) {
                    case "batchId", "targetId", "sourceHash", "codeHash", "committedHash" -> metadata.put(field, reader.nextString());
                    case "schemaVersion" -> metadata.put(field, reader.nextInt());
                    case "userEdited", "busy" -> metadata.put(field, reader.nextBoolean());
                    case "target" -> {
                        var target = new JSONObject();
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String name = reader.nextName();
                            if (Set.of("sourcePath", "methodSignature", "displayName").contains(name)) target.put(name, reader.nextString());
                            else reader.skipValue();
                        }
                        reader.endObject();
                        metadata.put(field, target);
                    }
                    default -> reader.skipValue();
                }
            }
            reader.endObject();
            return metadata;
        }
    }
    /** Disk restoration is a background operation. UI rendering uses cachedSelected/freezeSelected. */
    public GenerationResult selected(Key key) { return loadSelected(key, () -> false); }

    public GenerationResult cachedSelected(Key key) {
        var frozen = freezeSelected(key);
        return frozen == null ? null : frozen.get();
    }

    public synchronized java.util.function.Supplier<GenerationResult> freezeSelected(Key key) {
        var draft = drafts.get(key);
        return draft == null ? null : new FrozenDraft(draft);
    }
    private record FrozenDraft(Draft draft) implements java.util.function.Supplier<GenerationResult> {
        @Override public GenerationResult get() { return materialize(draft); }
    }
    public synchronized boolean contains(Key key) { return drafts.get(key) != null; }
    public synchronized boolean busy(Key key) { var draft = drafts.get(key); return draft != null && draft.busy; }
    public synchronized String committedHash(Key key) { var draft = drafts.get(key); return draft == null ? "" : draft.committedHash; }
    public synchronized String persistenceError() { return persistenceError; }
    public synchronized boolean updateEvidence(Key key, GenerationResult measured) {
        var old = drafts.get(key);
        if (old == null || old.busy || old.result.getGeneratedTestFile() == null || measured.getGeneratedTestFile() == null
                || !Objects.equals(old.selectedCode(), measured.getGeneratedTestFile().getContent())
                || !com.casc.unittestagent.service.GenerationContextPlanner.policyHash(old.result).equals(com.casc.unittestagent.service.GenerationContextPlanner.policyHash(measured))) return false;
        var copy = materialize(old); var evidence = BatchResultCopies.copy(measured);
        copy.setValidationResult(evidence.getValidationResult()); copy.setRuntimeValidationReport(evidence.getRuntimeValidationReport());
        copy.setCoverageReport(evidence.getCoverageReport()); copy.setFinalTestFileReport(evidence.getFinalTestFileReport());
        if (evidence.getTestQualityReport().codeHash().equals(old.selectedHash())) {
            copy.setTestQualityReport(evidence.getTestQualityReport());
        }
        drafts.put(key, snapshot(key, copy, false, old.committedHash, old.userEdited)); dirty.add(key); schedule(); return true;
    }
    public synchronized void select(Key key, GenerationResult result, boolean busy) {
        if (result == null || disposed) return;
        protectBatch(key.batchId());
        var old = drafts.get(key);
        drafts.put(key, snapshot(key, BatchResultCopies.copy(result), busy, old == null ? "" : old.committedHash, old != null && old.userEdited));
        dirty.add(key);
        schedule();
    }

    /** An editor update freezes the latest text immediately without copying the model graph. */
    public synchronized void edit(Key key, String code, String hash) {
        var old = drafts.get(key);
        if (old == null || old.result.getGeneratedTestFile() == null) return;
        drafts.put(key, new Draft(old.result, false, ++revision, old.committedHash,
                old.codeHash, old.assessment, new Edit(code, hash), true));
        dirty.add(key);
        schedule();
    }

    public synchronized BatchItemSnapshot reviewed(Key key, BatchItemSnapshot item) {
        if (item.status() == BatchItemStatus.STALE) return item;
        var draft = drafts.get(key);
        if (draft == null) return item;
        var result = draft.result;
        var proof = draft.assessment;
        boolean edited = draft.edit != null;
        var status = edited ? draft.selectedCode().isBlank() ? BatchItemStatus.FAILED : BatchItemStatus.NEEDS_REVIEW : proof.status();
        var coverage = result.getCoverageReport().getStatus();
        String hash = draft.selectedHash();
        String message = edited ? "测试代码已修改，运行验证结果失效。" : proof.message();
        if (!item.candidateCodeHash().isBlank() && !item.candidateCodeHash().equals(hash)) {
            message += " 后台另有新版本，可进入审阅比较。";
        }
        if (item.status() == BatchItemStatus.RUNNING || item.status() == BatchItemStatus.QUEUED || item.status() == BatchItemStatus.CANCELLED)
            status = item.status();
        boolean cancelled = status == BatchItemStatus.CANCELLED;
        return new BatchItemSnapshot(item.target(), status, item.attempt(), item.wave(), result.getGenerationGuidance(), result.getTestStrategies(),
                (cancelled ? item.message() + " " : "") + "当前审阅版本：" + message,
                edited ? ValidationStatus.STALE : result.getValidationResult().getStatus(),
                edited ? ClassJUnitStatus.STALE : result.getRuntimeValidationReport().getStatus(),
                result.getGeneratedTestFile() != null, item.startedAtMillis(), item.finishedAtMillis(), item.attempts(), item.phase(),
                cancelled ? CoverageStatus.CANCELLED : edited && coverage != CoverageStatus.NOT_RUN ? CoverageStatus.STALE : coverage,
                cancelled || edited ? null : proof.lineCoverage(), cancelled || edited ? null : proof.branchCoverage(),
                proof.repairRounds(), proof.explorationRounds(), hash,
                edited ? BatchItemSnapshot.CandidateView.EMPTY : BatchItemSnapshot.CandidateView.from(draft.revision, result));
    }

    private Draft snapshot(Key key, GenerationResult result, boolean busy, String committedHash, boolean userEdited) {
        String hash = result.getGeneratedTestFile() == null ? "" : CodeFingerprint.sha256(result.getGeneratedTestFile().getContent());
        if (!hash.equals(result.getTestQualityReport().codeHash())) result.setTestQualityReport(TestQualityReport.empty());
        var assessment = BatchExecutionEvidence.assess(result, key.sourceHash(), result.getTestQualityReport());
        return new Draft(result, busy, ++revision, committedHash, hash, assessment, null, userEdited);
    }

    private static GenerationResult materialize(Draft draft) {
        var copy = BatchResultCopies.copy(draft.result);
        if (draft.edit != null) {
            copy.getGeneratedTestFile().setContent(draft.edit.code());
            copy.setTestQualityReport(TestQualityReport.empty());
            GenerationEvidenceInvalidator.testEdited(copy, draft.edit.code());
        }
        return copy;
    }

    public synchronized void committed(Key key, String codeHash) {
        var old = drafts.get(key); if (old == null) return;
        drafts.put(key, new Draft(old.result, old.busy, ++revision, codeHash, old.codeHash, old.assessment, old.edit, old.userEdited));
        dirty.add(key); schedule();
    }
    private void schedule() {
        if (pending != null) pending.cancel(false);
        if (!writer.isShutdown()) pending = writer.schedule(this::flush, 250, TimeUnit.MILLISECONDS);
    }
    /** Parse outside the model lock; a late restore cannot overwrite newer text or block table rendering. */
    public GenerationResult loadSelected(Key key, java.util.function.BooleanSupplier cancelled) {
        protectBatch(key.batchId());
        Draft cached;
        synchronized (this) {
            if (disposed || cancelled.getAsBoolean()) throw new CancellationException();
            cached = drafts.get(key);
        }
        if (cached != null) return materialize(cached);
        if (javax.swing.SwingUtilities.isEventDispatchThread())
            throw new IllegalStateException("历史草稿必须在后台恢复");
        synchronized (ioLock) {
            Path file = directory.resolve(key.fingerprint() + ".json");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            try {
                checkSize(file);
                JSONObject json;
                try (var reader = Files.newBufferedReader(file)) {
                    json = new JSONObject(new org.json.JSONTokener(reader));
                }
                if (cancelled.getAsBoolean() || disposed) throw new CancellationException();
                if (!json.getString("batchId").equals(key.batchId) || !json.getString("targetId").equals(key.targetId)
                        || !json.getString("sourceHash").equals(key.sourceHash)) throw new IllegalStateException("草稿身份不匹配");
                var result = (GenerationResult)ReviewDraftCodec.decode(json.get("result"));
                String code = result.getGeneratedTestFile() == null ? "" : result.getGeneratedTestFile().getContent();
                GenerationEvidenceInvalidator.testEdited(result, code);
                synchronized (this) {
                    if (cancelled.getAsBoolean() || disposed) throw new CancellationException();
                    if (!drafts.containsKey(key)) drafts.put(key, snapshot(key, result, false,
                            json.optString("committedHash"), json.optBoolean("userEdited", true)));
                    cached = drafts.get(key);
                }
                return materialize(cached);
            } catch (CancellationException cancelledLoad) { throw cancelledLoad; }
            catch (Exception error) {
                synchronized (this) { persistenceError = "审阅草稿恢复失败：" + error.getMessage(); }
                return cachedSelected(key);
            }
        }
    }
    public void flush() { synchronized (ioLock) {
        Map<Key, Draft> checkpoint = new LinkedHashMap<>();
        synchronized (this) { for (Key key : dirty) checkpoint.put(key, drafts.get(key)); dirty.clear(); }
        if (checkpoint.isEmpty()) return;
        var errors = new ArrayList<String>();
        for (var entry : checkpoint.entrySet()) {
            try {
                Files.createDirectories(directory);
                var key = entry.getKey(); var draft = entry.getValue();
                var json = new JSONObject().put("schemaVersion", 2).put("batchId", key.batchId).put("targetId", key.targetId)
                        .put("sourceHash", key.sourceHash).put("revision", draft.revision).put("committedHash", draft.committedHash)
                        .put("codeHash", draft.selectedHash()).put("userEdited", draft.userEdited).put("busy", draft.busy)
                        .put("result", ReviewDraftCodec.encode(draft.edit == null ? draft.result : materialize(draft)));
                BatchTarget target; synchronized(this){target=targets.get(key);}
                if(target!=null)json.put("target",new JSONObject().put("sourcePath",target.sourcePath()).put("methodSignature",target.methodSignature()).put("displayName",target.displayName()));
                Path temporary = Files.createTempFile(directory, "draft-", ".tmp");
                try {
                    try (var output = Files.newBufferedWriter(temporary)) { json.write(output); }
                    checkSize(temporary);
                    try { Files.move(temporary, directory.resolve(key.fingerprint() + ".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException unavailable) { Files.move(temporary, directory.resolve(key.fingerprint() + ".json"), StandardCopyOption.REPLACE_EXISTING); }
                } finally { Files.deleteIfExists(temporary); }
            } catch (Exception error) {
                synchronized (this) { dirty.add(entry.getKey()); }
                errors.add(entry.getKey().targetId() + "：" + error.getMessage());
                Logger.getInstance(BatchReviewStore.class).warn("审阅草稿保存失败", error);
            }
        }
        String message = errors.isEmpty() ? "" : "审阅草稿保存失败：" + String.join("；", errors);
        boolean notify;
        synchronized (this) {
            notify = !message.isEmpty() && !message.equals(persistenceError);
            persistenceError = message;
        }
        if (notify) reportSaveFailure.accept(message);
    } }
    private static void checkSize(Path file) throws IOException {
        if (Files.size(file) > MAX_DRAFT_BYTES) throw new IOException("审阅草稿超过 64 MiB 恢复上限。");
    }
    @Override public void dispose() { disposed = true; writer.shutdown(); flush(); }
}
