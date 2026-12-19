package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.BatchTarget;
import com.casc.unittestagent.batch.BatchItemSnapshot;
import com.casc.unittestagent.batch.BatchItemStatus;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;
import java.nio.file.Files;
import java.util.*;

public class BatchReviewStoreTest extends TestCase {
    public void testLargeCheckpointIsListedAndRestoresCodeAndEvidenceAfterRestart() throws Exception {
        var directory = Files.createTempDirectory("review-large-checkpoint-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        String code = "class ExampleTest { void userDraft() {} }";
        String diagnostic = "x".repeat(1024 * 1024);
        try {
            var store = new BatchReviewStore(directory);
            try {
                store.register(key, new BatchTarget("target", "Example.java", "Example#work()", "source", "work"));
                var result = draft(code);
                result.getWarnings().addAll(Collections.nCopies(17, diagnostic));
                store.select(key, result, false);
                store.flush();
                assertEquals("", store.persistenceError());
            } finally { store.dispose(); }
            assertTrue(Files.size(directory.resolve(key.fingerprint() + ".json")) > 16L * 1024 * 1024);
            var restored = new BatchReviewStore(directory);
            try {
                assertEquals(List.of(key), restored.savedReviews().stream().map(BatchReviewStore.SavedReview::key).toList());
                var result = restored.selected(key);
                assertEquals(code, result.getGeneratedTestFile().getContent());
                assertEquals(Collections.nCopies(17, diagnostic), result.getWarnings());
                assertEquals(ClassJUnitStatus.STALE, result.getRuntimeValidationReport().getStatus());
            } finally { restored.dispose(); }
        } finally { deleteCheckpoints(directory); }
    }

    public void testOversizedCheckpointPreservesPreviousVersionAndOtherPendingDrafts() throws Exception {
        var directory = Files.createTempDirectory("review-limit-");
        var key = new BatchReviewStore.Key("batch", "large", "source");
        var other = new BatchReviewStore.Key("batch", "other", "source");
        var store = new BatchReviewStore(directory);
        try {
            store.select(key, draft("class Prior {}"), false);
            store.flush();
            var prior = Files.readString(directory.resolve(key.fingerprint() + ".json"));
            var large = draft("class Latest {}");
            large.getWarnings().addAll(Collections.nCopies(64, "x".repeat(1024 * 1024)));
            store.select(key, large, false);
            store.select(other, draft("class Other {}"), false);
            store.flush();
            assertTrue(store.persistenceError(), store.persistenceError().contains("64 MiB"));
            assertEquals(prior, Files.readString(directory.resolve(key.fingerprint() + ".json")));
            assertTrue(Files.isRegularFile(directory.resolve(other.fingerprint() + ".json")));
            store.select(key, draft("class Smaller {}"), false);
            store.flush();
            assertEquals("", store.persistenceError());
        } finally { store.dispose(); deleteCheckpoints(directory); }
    }

    private static void deleteCheckpoints(java.nio.file.Path directory) throws Exception {
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public void testSelectedDraftSurvivesCancellationWithoutMaskingTheCancelledAttempt() throws Exception {
        var store = new BatchReviewStore(Files.createTempDirectory("review-cancelled-attempt-"));
        var key = new BatchReviewStore.Key("batch", "id", "source");
        var target = new BatchTarget("id", "/sample/Subject.java", "Subject#value()", "source", "value");
        try {
            store.select(key, draft("class ExampleTest {}"), false);
            var row = new BatchItemSnapshot(target, BatchItemStatus.CANCELLED, 2, 2, "", TestStrategySelection.defaults(),
                    "已取消", ValidationStatus.NOT_RUN, ClassJUnitStatus.NOT_RUN, false, 10, 20, List.of());
            var reviewed = store.reviewed(key, row);
            assertTrue(reviewed.hasResult());
            assertEquals(BatchItemStatus.CANCELLED, reviewed.status());
            assertEquals(CoverageStatus.CANCELLED, reviewed.coverageStatus());
            assertTrue(reviewed.message().contains("已取消"));
        } finally { store.dispose(); }
    }

    public void testAll105PersistedDraftsAreDiscoverableAfterRestart() throws Exception {
        var directory = Files.createTempDirectory("unitmind-review-catalog-");
        var keys = new HashSet<BatchReviewStore.Key>();
        var first = new BatchReviewStore.Key("batch", "target-0", "source");
        var store = new BatchReviewStore(directory);
        try {
            for (int i = 0; i < 105; i++) {
                var key = new BatchReviewStore.Key("batch", "target-" + i, "source");
                keys.add(key);
                store.register(key, new BatchTarget(key.targetId(), "/sample/Example.java",
                        "Example#m" + i + "()", key.sourceHash(), "Example#m" + i));
                store.select(key, draft("class ExampleTest { void m" + i + "() {} }"), false);
            }
        } finally {
            store.dispose();
        }
        // Keep one file older than all other 104 to exercise the original listing cutoff.
        Files.setLastModifiedTime(directory.resolve(first.fingerprint() + ".json"),
                java.nio.file.attribute.FileTime.fromMillis(1_000));
        Files.writeString(directory.resolve("broken.json"), "{");
        var restored = new BatchReviewStore(directory);
        try {
            var saved = restored.savedReviews();
            assertEquals(105, saved.size());
            assertEquals(keys, new HashSet<>(saved.stream().map(BatchReviewStore.SavedReview::key).toList()));
            assertEquals(first, saved.get(104).key());
            assertTrue(restored.selected(first).getGeneratedTestFile().getContent().contains("void m0()"));
        } finally {
            restored.dispose();
            try (var files = Files.newDirectoryStream(directory)) {
                for (var file : files) Files.delete(file);
            }
            Files.delete(directory);
        }
    }

    public void testSelectedDraftSurvivesViewAndProcessWhileProofIsRevoked() throws Exception {
        var directory = Files.createTempDirectory("unitmind-review-store-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        var original = draft("class ExampleTest { @Test void a(){} }");
        var store = new BatchReviewStore(directory);
        store.register(key,new com.casc.unittestagent.batch.BatchTarget("target","/sample/Example.java","Example#value()","source","Example#value()"));
        store.select(key, original, true); original.getGeneratedTestFile().setContent("mutated outside store");
        var read = store.selected(key); assertTrue(read.getGeneratedTestFile().getContent().contains("void a"));
        read.getGeneratedTestFile().setContent("mutated copy"); assertFalse(store.selected(key).getGeneratedTestFile().getContent().contains("mutated"));
        String hash = CodeFingerprint.sha256(store.selected(key).getGeneratedTestFile().getContent());
        store.committed(key, hash); store.dispose();
        var restored = new BatchReviewStore(directory);
        try {
            assertEquals(1,restored.savedReviews().size()); assertEquals(key,restored.savedReviews().get(0).key());
            var result = restored.selected(key); assertNotNull(result);
            assertEquals(ValidationStatus.STALE, result.getValidationResult().getStatus());
            assertEquals(ClassJUnitStatus.STALE, result.getRuntimeValidationReport().getStatus());
            assertFalse(restored.busy(key)); assertEquals(hash, restored.committedHash(key));
            assertEquals(Set.of(TestStrategy.BRANCH_COVERAGE), result.getTestStrategies().strategies());
            assertEquals(List.of("normal"), result.getFixturePlan().verifiedMethods());
            assertEquals("normal", result.getIncrementalReport().getRevisions().get(0).scenarioIds().get(0));
            assertNull(restored.selected(new BatchReviewStore.Key("other-batch", "target", "source")));
            assertNull(restored.selected(new BatchReviewStore.Key("batch", "target", "changed-source")));
        } finally { restored.dispose(); }
    }
    public void testCheckpointCodecRejectsPlatformAndUntrustedTypes() throws Exception {
        try { ReviewDraftCodec.encode(new Object()); fail(); } catch (IllegalArgumentException expected) { }
        try { ReviewDraftCodec.decode(new org.json.JSONObject().put("model","java.lang.ProcessBuilder").put("fields",new org.json.JSONObject())); fail(); }
        catch (IllegalArgumentException expected) { }
    }
    public void testLateCoverageCannotReplaceManuallyChangedDraft() throws Exception {
        var store = new BatchReviewStore(Files.createTempDirectory("review-race-"));
        var key = new BatchReviewStore.Key("batch","target","source");
        try {
            var selected = draft("class ExampleTest { void selected(){} }"); store.select(key,selected,false);
            var measured = draft("class ExampleTest { void selected(){} }"); measured.getCoverageReport().setStatus(CoverageStatus.BELOW_THRESHOLD);
            assertTrue(store.updateEvidence(key,measured)); assertEquals(CoverageStatus.BELOW_THRESHOLD,store.selected(key).getCoverageReport().getStatus());
            store.select(key,draft("class ExampleTest { void manual(){} }"),false);
            assertFalse(store.updateEvidence(key,measured)); assertTrue(store.selected(key).getGeneratedTestFile().getContent().contains("manual"));
            store.select(key,selected,true); assertFalse(store.updateEvidence(key,measured));
        } finally { store.dispose(); }
    }
    public void testUiLookupsDoNotReadHistoricalFilesAndBackgroundLoadRevokesProof() throws Exception {
        var directory = Files.createTempDirectory("review-background-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        var writer = new BatchReviewStore(directory);
        writer.select(key, draft("class ExampleTest {}"), false); writer.dispose();
        var reader = new BatchReviewStore(directory);
        try {
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                assertFalse(reader.contains(key)); assertFalse(reader.busy(key));
                assertEquals("", reader.committedHash(key)); assertNull(reader.cachedSelected(key));
                assertNull(reader.freezeSelected(key));
                try { reader.selected(key); fail("Disk restoration must not run on the EDT"); }
                catch (IllegalStateException expected) { }
            });
            var loaded = reader.loadSelected(key, () -> false);
            assertEquals(ValidationStatus.STALE, loaded.getValidationResult().getStatus());
            assertEquals(ClassJUnitStatus.STALE, loaded.getRuntimeValidationReport().getStatus());
            javax.swing.SwingUtilities.invokeAndWait(() -> assertNotNull(reader.cachedSelected(key)));
        } finally { reader.dispose(); }
    }
    public void testLateBackgroundRestorationKeepsNewerLiveSelection() throws Exception {
        var directory = Files.createTempDirectory("review-restore-race-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        var writer = new BatchReviewStore(directory);
        writer.select(key, draft("class ExampleTest { void oldVersion(){} }"), false); writer.dispose();
        var reader = new BatchReviewStore(directory);
        var decoding = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var future = worker.submit(() -> reader.loadSelected(key, () -> {
                if (checks.incrementAndGet() == 2) {
                    decoding.countDown();
                    try { if (!resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Restore did not resume"); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                return false;
            }));
            assertTrue(decoding.await(10, java.util.concurrent.TimeUnit.SECONDS));
            javax.swing.SwingUtilities.invokeAndWait(() -> reader.select(key, draft("class ExampleTest { void currentVersion(){} }"), false));
            resume.countDown();
            assertTrue(future.get(10, java.util.concurrent.TimeUnit.SECONDS).getGeneratedTestFile().getContent().contains("currentVersion"));
        } finally { resume.countDown(); worker.shutdownNow(); reader.dispose(); }
    }
    public void testCancelledRestoreDoesNotPopulateCache() throws Exception {
        var directory = Files.createTempDirectory("review-cancel-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        var writer = new BatchReviewStore(directory); writer.select(key, draft("class ExampleTest {}"), false); writer.dispose();
        var reader = new BatchReviewStore(directory);
        try {
            try { reader.loadSelected(key, () -> true); fail(); }
            catch (java.util.concurrent.CancellationException expected) { }
            assertFalse(reader.contains(key));
        } finally { reader.dispose(); }
    }
    public void testManualEditRemainsProtectedAfterValidationAndRestart() throws Exception {
        var directory = Files.createTempDirectory("review-edit-retention-");
        var key = new BatchReviewStore.Key("batch", "target", "source");
        String code = "class ExampleTest { void humanEdit(){} }", hash = CodeFingerprint.sha256(code);
        var store = new BatchReviewStore(directory);
        store.select(key, draft("class ExampleTest {}"), false);
        store.edit(key, code, hash); store.select(key, store.selected(key), false); store.committed(key, hash); store.dispose();
        var restored = new BatchReviewStore(directory);
        try { restored.select(key, restored.selected(key), false); } finally { restored.dispose(); }
        var json = new org.json.JSONObject(Files.readString(directory.resolve(key.fingerprint() + ".json")));
        assertTrue(json.getBoolean("userEdited")); assertEquals(hash, json.getString("codeHash"));
        assertEquals(hash, json.getString("committedHash"));
        var storage = new HistoryStorage(directory, directory.resolve("../archives"), Set::of);
        assertTrue(storage.preview(new HistoryRetentionPolicy(1, 1), java.time.Instant.now().plusSeconds(864000), () -> false).candidates().isEmpty());
    }
    private GenerationResult draft(String code) {
        var result = new GenerationResult(); var method = new MethodModel(); method.setMethodName("value"); method.setAnalyzedSourceHash("source"); result.setMethodModel(method);
        var file = new GeneratedTestFile(); file.setContent(code); file.setClassName("ExampleTest"); result.setGeneratedTestFile(file);
        result.setTestStrategies(new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE)));
        result.setFixturePlan(new FixturePlan("Example","source","environment","policy", List.of(),List.of(),List.of(),"fixture","hash",List.of("normal")));
        var validation = ValidationResult.status(ValidationStatus.PASSED); validation.setCodeHash(CodeFingerprint.sha256(code)); result.setValidationResult(validation);
        result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.PASSED);
        result.getIncrementalReport().setRevisions(List.of(new CandidateRevision(1,"",List.of("normal"),result)));
        return result;
    }
}
