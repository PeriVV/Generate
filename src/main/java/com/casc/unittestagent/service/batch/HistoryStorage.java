package com.casc.unittestagent.service.batch;

import org.json.JSONObject;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Background-only inventory and conservative, whole-batch retention of local history. */
public final class HistoryStorage {
    private static final long MAX_JSON = 16L * 1024 * 1024;
    private final Path reviews;
    private final Path archives;
    private final Supplier<Set<String>> protectedBatches;
    public record Usage(long reviewBytes, int reviews, long archiveBytes, int archives, int protectedBatches) {
        public long totalBytes() { return reviewBytes + archiveBytes; }
    }
    public record Plan(Usage usage, List<Candidate> candidates) {
        public Plan { candidates = List.copyOf(candidates); }
        public long reclaimableBytes() { return candidates.stream().mapToLong(Candidate::bytes).sum(); }
    }
    public record Cleanup(int deletedBatches, long reclaimedBytes, int skippedBatches) { }
    private record Stamp(long bytes, java.nio.file.attribute.FileTime modified, String fileKey, boolean directory) { }
    public static final class Candidate {
        private final String batchId;
        private final Map<Path, Stamp> entries;
        private Candidate(String batchId, Map<Path, Stamp> entries) { this.batchId = batchId; this.entries = Map.copyOf(entries); }
        public String batchId() { return batchId; }
        public long bytes() { return entries.values().stream().filter(s -> !s.directory).mapToLong(Stamp::bytes).sum(); }
    }
    private static final class Group {
        final String id;
        final Map<Path, Stamp> entries = new HashMap<>();
        final Set<String> drafts = new HashSet<>();
        boolean safe = true;
        long newest;
        Group(String id) { this.id = id; }
        void add(Map<Path, Stamp> files) {
            entries.putAll(files);
            newest = Math.max(newest, files.values().stream().mapToLong(s -> s.modified.toMillis()).max().orElse(0));
        }
    }
    private record Inventory(Usage usage, Map<String, Group> groups) { }

    public HistoryStorage(Path reviews, Path archives, Supplier<Set<String>> protectedBatches) {
        this.reviews = reviews.toAbsolutePath().normalize(); this.archives = archives.toAbsolutePath().normalize();
        this.protectedBatches = protectedBatches;
    }
    public Plan preview(HistoryRetentionPolicy policy, Instant now, BooleanSupplier cancelled) throws IOException {
        Inventory inventory = inventory(cancelled);
        var eligible = inventory.groups.values().stream().filter(g -> g.safe)
                .sorted(Comparator.comparingLong((Group g) -> g.newest).reversed().thenComparing(g -> g.id)).toList();
        long cutoff = now.minus(policy.keepDays(), ChronoUnit.DAYS).toEpochMilli();
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < eligible.size(); i++) {
            Group group = eligible.get(i);
            if (policy.keepDays() > 0 && group.newest < cutoff || policy.keepBatches() > 0 && i >= policy.keepBatches())
                candidates.add(new Candidate(group.id, group.entries));
        }
        return new Plan(inventory.usage, candidates);
    }
    /** Re-scan identities and all files before deletion; never expand the set approved in the preview. */
    public Cleanup clean(Plan plan, BooleanSupplier cancelled) throws IOException {
        Inventory current = inventory(cancelled);
        int deleted = 0, skipped = 0; long reclaimed = 0;
        for (Candidate candidate : plan.candidates) {
            checkCancelled(cancelled);
            Group group = current.groups.get(candidate.batchId);
            if (group == null || !group.safe || protectedBatches.get().contains(group.id)
                    || !candidate.entries.equals(group.entries) || !unchanged(candidate.entries)) { skipped++; continue; }
            // Delete complete archives before review metadata. Cancellation stops between batches.
            var paths = candidate.entries.keySet().stream().sorted(Comparator.<Path>comparingInt(p -> p.startsWith(archives) ? 0 : 1)
                    .thenComparing(Comparator.comparingInt(Path::getNameCount).reversed())).toList();
            for (Path path : paths) Files.delete(path);
            deleted++; reclaimed += candidate.bytes();
        }
        return new Cleanup(deleted, reclaimed, skipped);
    }
    private Inventory inventory(BooleanSupplier cancelled) throws IOException {
        var groups = new HashMap<String, Group>();
        long reviewBytes = 0, archiveBytes = 0; int reviewCount = 0, archiveCount = 0, unknown = 0;
        for (Path file : children(reviews)) {
            checkCancelled(cancelled);
            Map<Path, Stamp> entries = tree(file, cancelled);
            reviewBytes += bytes(entries);
            if (!file.toString().endsWith(".json")) { unknown++; continue; }
            reviewCount++;
            Group parsed = null;
            try {
                JSONObject json = BatchReviewStore.catalogueMetadata(file);
                String id = json.getString("batchId");
                Group group = groups.computeIfAbsent(id, Group::new); parsed = group; group.add(entries);
                group.safe &= Files.size(file) <= BatchReviewStore.MAX_DRAFT_BYTES
                        && json.optInt("schemaVersion") >= 2 && !json.optBoolean("userEdited", true)
                        && !json.optBoolean("busy", true) && !json.optString("codeHash").isBlank()
                        && json.getString("codeHash").equals(json.optString("committedHash"));
                var key = new BatchReviewStore.Key(id, json.getString("targetId"), json.getString("sourceHash"));
                group.safe &= file.getFileName().toString().equals(key.fingerprint() + ".json");
                group.drafts.add(key.targetId() + ":" + key.sourceHash());
            } catch (Exception invalid) {
                if (parsed != null) parsed.safe = false;
                // An unreadable draft may belong to any archive. Keep archives until it can be identified.
                unknown++;
            }
        }
        for (Path directory : children(archives)) {
            checkCancelled(cancelled);
            Map<Path, Stamp> entries = tree(directory, cancelled); archiveBytes += bytes(entries); archiveCount++;
            String id = directory.getFileName().toString();
            Group group = groups.computeIfAbsent(id, Group::new); group.add(entries);
            try {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("归档目录不可读");
                JSONObject report = json(directory.resolve("report.json"));
                group.safe &= id.equals(report.getString("sessionId")) && report.optInt("schemaVersion") == 2
                        && Set.of("COMPLETED", "CANCELLED", "CLOSED").contains(report.getString("status"))
                        && report.getInt("activeCount") == 0 && report.getInt("queuedCount") == 0 && unknown == 0;
                var items = report.getJSONArray("items");
                for (int i = 0; i < items.length(); i++) {
                    var item = items.getJSONObject(i);
                    if (item.getBoolean("hasResult") && !group.drafts.contains(item.getString("id") + ":" + item.getString("sourceHash")))
                        group.safe = false;
                }
            } catch (Exception invalid) { group.safe = false; }
        }
        Set<String> active = protectedBatches.get(); int protectedCount = unknown;
        for (Group group : groups.values()) {
            group.safe &= !active.contains(group.id) && !group.entries.isEmpty();
            for (Path path : group.entries.keySet()) if (Files.isSymbolicLink(path)) group.safe = false;
            if (!group.safe) protectedCount++;
        }
        return new Inventory(new Usage(reviewBytes, reviewCount, archiveBytes, archiveCount, protectedCount), groups);
    }
    private static List<Path> children(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("历史目录不可用：" + root.getFileName());
        try (var paths = Files.list(root)) { return paths.sorted().toList(); }
    }
    private static Map<Path, Stamp> tree(Path root, BooleanSupplier cancelled) throws IOException {
        var entries = new HashMap<Path, Stamp>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            private void add(Path path, BasicFileAttributes attributes) {
                checkCancelled(cancelled);
                entries.put(path, new Stamp(attributes.isRegularFile() ? attributes.size() : 0, attributes.lastModifiedTime(),
                        Objects.toString(attributes.fileKey(), ""), attributes.isDirectory()));
            }
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                add(path, attributes); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                add(path, attributes); return FileVisitResult.CONTINUE;
            }
        });
        return entries;
    }
    private boolean unchanged(Map<Path, Stamp> entries) throws IOException {
        if (Files.isSymbolicLink(reviews) || Files.isSymbolicLink(archives)) return false;
        for (var entry : entries.entrySet()) {
            Path path = entry.getKey();
            if (!path.startsWith(reviews) && !path.startsWith(archives) || Files.isSymbolicLink(path)) return false;
            var attr = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!entry.getValue().equals(new Stamp(attr.isRegularFile() ? attr.size() : 0, attr.lastModifiedTime(),
                    Objects.toString(attr.fileKey(), ""), attr.isDirectory()))) return false;
        }
        return true;
    }
    private static JSONObject json(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_JSON) throw new IOException("历史元数据不可读");
        return new JSONObject(Files.readString(file));
    }
    private static long bytes(Map<Path, Stamp> entries) { return entries.values().stream().mapToLong(Stamp::bytes).sum(); }
    private static void checkCancelled(BooleanSupplier cancelled) { if (cancelled.getAsBoolean()) throw new CancellationException(); }
}
