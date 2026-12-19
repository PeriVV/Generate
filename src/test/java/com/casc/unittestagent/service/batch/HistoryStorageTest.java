package com.casc.unittestagent.service.batch;

import junit.framework.TestCase;
import org.json.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;

public class HistoryStorageTest extends TestCase {
    private Path root, reviews, archives;
    private final Set<String> active = new HashSet<>();
    private final Instant now = Instant.parse("2026-11-12T00:00:00Z");
    private HistoryStorage storage;
    @Override protected void setUp() throws Exception {
        root = Files.createTempDirectory("unitmind-history-");
        reviews = Files.createDirectory(root.resolve("reviews")); archives = Files.createDirectory(root.resolve("archives"));
        storage = new HistoryStorage(reviews, archives, () -> Set.copyOf(active));
    }
    @Override protected void tearDown() throws Exception {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
    public void testUsageAndAgeCleanupDeleteCompleteBatchButKeepRecentHistory() throws Exception {
        draft("old", 100, false, true); archive("old", 100, "COMPLETED", true);
        Path current = draft("recent", 10, false, true); archive("recent", 10, "COMPLETED", true);
        var plan = storage.preview(new HistoryRetentionPolicy(90, 50), now, () -> false);
        assertEquals(2, plan.usage().reviews()); assertEquals(2, plan.usage().archives());
        long total;
        try (var paths = Files.walk(root)) { total = paths.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum(); }
        assertEquals(total, plan.usage().totalBytes()); assertEquals(List.of("old"), ids(plan));
        long reclaimed = plan.reclaimableBytes();
        var result = storage.clean(plan, () -> false);
        assertEquals(1, result.deletedBatches()); assertEquals(reclaimed, result.reclaimedBytes());
        assertFalse(Files.exists(archives.resolve("old"))); assertTrue(Files.exists(current));
        assertEquals(total - reclaimed, storage.preview(new HistoryRetentionPolicy(0, 0), now, () -> false).usage().totalBytes());
    }
    public void testCountRetainsNewestEligibleBatchesAndZeroDisablesLimits() throws Exception {
        draft("old", 100, false, true); draft("middle", 50, false, true); draft("new", 1, false, true);
        assertEquals(List.of("middle", "old"), ids(storage.preview(new HistoryRetentionPolicy(0, 1), now, () -> false)));
        assertTrue(storage.preview(new HistoryRetentionPolicy(0, 0), now, () -> false).candidates().isEmpty());
    }
    public void testEditedUncommittedAndActiveBatchesAreProtectedBeyondLimits() throws Exception {
        draft("edited", 100, true, true); archive("edited", 100, "COMPLETED", true);
        draft("pending", 100, false, false); archive("pending", 100, "COMPLETED", true);
        draft("active", 100, false, true); active.add("active");
        var plan = storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false);
        assertTrue(plan.candidates().isEmpty()); assertEquals(3, plan.usage().protectedBatches());
    }
    public void testUndeliveredAndRunningArchivesAreProtected() throws Exception {
        archive("unreviewed", 100, "COMPLETED", true);
        draft("running", 100, false, true); archive("running", 100, "RUNNING", true);
        assertTrue(storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false).candidates().isEmpty());
    }
    public void testLegacyAndMalformedMetadataCannotBecomeCleanupCandidates() throws Exception {
        Path legacy = draft("legacy", 100, false, true);
        var data = new JSONObject(Files.readString(legacy)); data.remove("userEdited"); data.put("schemaVersion", 1);
        Files.writeString(legacy, data.toString()); age(legacy, 100);
        Files.writeString(reviews.resolve("broken.json"), "{invalid");
        archive("unknown", 100, "COMPLETED", false);
        assertTrue(storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false).candidates().isEmpty());
    }
    public void testDraftChangedAfterPreviewIsSkipped() throws Exception {
        Path file = draft("old", 100, false, true);
        var plan = storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false);
        Files.writeString(file, Files.readString(file) + "\n");
        var result = storage.clean(plan, () -> false);
        assertEquals(0, result.deletedBatches()); assertEquals(1, result.skippedBatches()); assertTrue(Files.exists(file));
    }
    public void testArchiveNewCheckpointAfterPreviewIsSkippedAsAUnit() throws Exception {
        Path file = draft("old", 100, false, true); archive("old", 100, "COMPLETED", true);
        var plan = storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false);
        Path checkpoint = Files.writeString(archives.resolve("old/checkpoints/new.json"), "new evidence");
        var result = storage.clean(plan, () -> false);
        assertEquals(0, result.deletedBatches()); assertTrue(Files.exists(checkpoint)); assertTrue(Files.exists(file));
    }
    public void testBatchOpenedAfterPreviewIsSkipped() throws Exception {
        Path file = draft("old", 100, false, true);
        var plan = storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false);
        active.add("old");
        assertEquals(1, storage.clean(plan, () -> false).skippedBatches()); assertTrue(Files.exists(file));
    }
    public void testSymlinkInsideArchiveProtectsBatchAndExternalTarget() throws Exception {
        draft("linked", 100, false, true); archive("linked", 100, "COMPLETED", true);
        Path external = Files.writeString(root.resolve("keep.txt"), "human data");
        Files.createSymbolicLink(archives.resolve("linked/link"), external);
        age(archives.resolve("linked"), 100);
        assertTrue(storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false).candidates().isEmpty());
        assertEquals("human data", Files.readString(external));
    }
    public void testCancelledCleanupDoesNotDeleteRecords() throws Exception {
        Path file = draft("old", 100, false, true);
        var plan = storage.preview(new HistoryRetentionPolicy(1, 1), now, () -> false);
        try { storage.clean(plan, () -> true); fail(); } catch (java.util.concurrent.CancellationException expected) { }
        assertTrue(Files.exists(file));
    }
    private Path draft(String batch, int days, boolean edited, boolean committed) throws Exception {
        var key = new BatchReviewStore.Key(batch, "target", "source");
        var json = new JSONObject().put("schemaVersion", 2).put("batchId", batch).put("targetId", "target")
                .put("sourceHash", "source").put("userEdited", edited).put("busy", false)
                .put("codeHash", "code").put("committedHash", committed ? "code" : "");
        Path file = Files.writeString(reviews.resolve(key.fingerprint() + ".json"), json.toString()); age(file, days); return file;
    }
    private void archive(String batch, int days, String status, boolean hasResult) throws Exception {
        Path directory = Files.createDirectory(archives.resolve(batch));
        Files.createDirectory(directory.resolve("checkpoints"));
        Files.writeString(directory.resolve("checkpoints/revision-1.json"), "evidence");
        var items = new JSONArray().put(new JSONObject().put("id", "target").put("sourceHash", "source").put("hasResult", hasResult));
        Files.writeString(directory.resolve("report.json"), new JSONObject().put("schemaVersion", 2).put("sessionId", batch)
                .put("status", status).put("activeCount", 0).put("queuedCount", 0).put("items", items).toString());
        try (var paths = Files.walk(directory)) { for (Path path : paths.toList()) age(path, days); }
    }
    private void age(Path path, int days) throws Exception { Files.setLastModifiedTime(path, FileTime.from(now.minusSeconds(days * 86400L))); }
    private List<String> ids(HistoryStorage.Plan plan) { return plan.candidates().stream().map(HistoryStorage.Candidate::batchId).toList(); }
}
