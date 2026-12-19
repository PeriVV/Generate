package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class BatchReportArchiveTest extends TestCase {
    private Path temporary;
    @Override protected void setUp() throws Exception { temporary = Files.createTempDirectory("unitmind-batch-archive-test-"); }
    @Override protected void tearDown() throws Exception {
        try (var files = Files.walk(temporary)) { for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file); }
        finally { super.tearDown(); }
    }

    public void testArchivePreservesUnicodeAndDraftWithoutWritingOriginalProject() throws Exception {
        Path source = temporary.resolve("业务项目/src/test/java/VictimTest.java");
        Files.createDirectories(source.getParent()); Files.writeString(source, "unchanged user test", StandardCharsets.UTF_8);
        String id = "../../业务项目/src/test/java/VictimTest.java";
        var item = item(id, source.toString(), BatchItemStatus.COMPILED, true);
        String code = "package sample;\nclass SampleTest { // 中文断言\n}\n";
        var result = result(code, "../../VictimTest.java");
        Path root = temporary.resolve("cache");
        Path manifest = BatchReportArchive.write(root, snapshot(1, "优先边界值\n保留业务断言", List.of(item)), ignored -> result);
        var report = new JSONObject(Files.readString(manifest, StandardCharsets.UTF_8));
        assertEquals("优先边界值\n保留业务断言", report.getString("guidance"));
        assertTrue(report.getBoolean("draftOnly")); assertFalse(report.getBoolean("queueRestorable"));
        var saved = report.getJSONArray("items").getJSONObject(0);
        assertEquals("PASSED", saved.getString("validationStatus")); assertEquals("NOT_RUN", saved.getString("junitStatus"));
        assertEquals("当次指导", saved.getJSONArray("attempts").getJSONObject(0).getString("guidance"));
        assertEquals(CodeFingerprint.sha256(code), saved.getString("codeHash"));
        Path draft = manifest.getParent().resolve(saved.getString("draftPath"));
        assertTrue(draft.normalize().startsWith(root)); assertTrue(draft.toString().contains(CodeFingerprint.sha256(id)));
        assertEquals("GeneratedTest.java", draft.getFileName().toString());
        String archivedCode = Files.readString(draft, StandardCharsets.UTF_8);
        assertTrue(archivedCode.startsWith("// UnitMind 批量草稿")); assertTrue(archivedCode.contains("JUnit=NOT_RUN"));
        assertTrue(archivedCode.endsWith(code)); assertEquals(CodeFingerprint.sha256(archivedCode), saved.getString("archiveCodeHash"));
        assertEquals("unchanged user test", Files.readString(source));
        assertFalse(report.has("apiKey")); assertFalse(report.has("llmConfig")); assertFalse(saved.has("symbolSnapshot"));
        String markdown = Files.readString(manifest.resolveSibling("report.md"), StandardCharsets.UTF_8);
        assertTrue(markdown.contains("IDE 重启后保留报告和草稿"));
        assertTrue(markdown.contains("编译通过不代表 JUnit 已运行"));
        assertTrue(markdown.contains(saved.getString("draftPath")));
    }

    public void testQueuedAndFailedItemsDoNotRequireInventedCode() throws Exception {
        var queued = item("queued", "Source.java", BatchItemStatus.QUEUED, false);
        var failed = item("failed", "Source.java", BatchItemStatus.FAILED, true);
        var calls = new AtomicInteger();
        Path reportPath = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "", List.of(queued, failed)), id -> {
            assertEquals("failed", id); calls.incrementAndGet(); var result = new GenerationResult(); result.getWarnings().add("缺少依赖，未生成源码"); return result;
        });
        var report = new JSONObject(Files.readString(reportPath));
        assertEquals(1, calls.get()); assertEquals(2, report.getJSONArray("items").length());
        assertFalse(report.getJSONArray("items").getJSONObject(0).getBoolean("hasCode"));
        assertFalse(report.getJSONArray("items").getJSONObject(1).getBoolean("hasCode"));
        assertEquals(1, report.getJSONObject("itemStatusCounts").getInt("FAILED"));
        assertFalse(Files.exists(reportPath.getParent().resolve("drafts")));
    }

    public void testNewCheckpointReplacesCompleteReportsAndRejectsOlderRevision() throws Exception {
        var item = item("sample", "Source.java", BatchItemStatus.COMPILED, true);
        Path root = temporary.resolve("cache");
        Path manifest = BatchReportArchive.write(root, snapshot(1, "第一轮指导", List.of(guided(item, "第一轮指导", 1))), ignored -> result("class FirstTest {}", "FirstTest.java"));
        var first = new JSONObject(Files.readString(manifest));
        Path originalDraft = manifest.getParent().resolve(first.getJSONArray("items").getJSONObject(0).getString("draftPath"));
        Path firstCheckpoint = manifest.getParent().resolve("checkpoints/revision-1.json");
        String originalCheckpoint = Files.readString(firstCheckpoint);
        BatchReportArchive.write(root, snapshot(2, "第二轮指导", List.of(guided(item, "第二轮指导", 2))), ignored -> result("class SecondTest {}", "SecondTest.java"));
        String latest = Files.readString(manifest);
        assertEquals(2L, new JSONObject(latest).getLong("revision"));
        assertEquals(originalCheckpoint, Files.readString(firstCheckpoint));
        var historical = new JSONObject(originalCheckpoint);
        assertEquals("第一轮指导", historical.getString("guidance"));
        var historicalItem = historical.getJSONArray("items").getJSONObject(0);
        assertEquals("第一轮指导", historicalItem.getString("guidance"));
        assertEquals(CodeFingerprint.sha256("class FirstTest {}"), historicalItem.getString("codeHash"));
        assertEquals(originalDraft, manifest.getParent().resolve(historicalItem.getString("draftPath")));
        var secondCheckpoint = new JSONObject(Files.readString(manifest.getParent().resolve("checkpoints/revision-2.json")));
        assertEquals("第二轮指导", secondCheckpoint.getJSONArray("items").getJSONObject(0).getString("guidance"));
        assertEquals(CodeFingerprint.sha256("class SecondTest {}"), secondCheckpoint.getJSONArray("items").getJSONObject(0).getString("codeHash"));
        assertTrue(Files.readString(originalDraft).endsWith("class FirstTest {}"));
        assertTrue(Files.readString(manifest.resolveSibling("report.md")).contains("第二轮指导"));
        assertTrue(Files.readString(manifest.resolveSibling("report.md")).contains("checkpoints/revision-2.json"));
        try { BatchReportArchive.write(root, snapshot(1, "旧指导", List.of(item)), ignored -> result("class OldTest {}", "OldTest.java")); fail("old revision"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("旧报告")); }
        assertEquals(latest, Files.readString(manifest));
        try (var files = Files.walk(root)) { assertTrue(files.noneMatch(file -> file.getFileName().toString().endsWith(".tmp"))); }
    }

    public void testCompileDiagnosticsAndModelMessageRetainActualLocations() throws Exception {
        String code = "class BrokenTest { void run(){missing();} }";
        var result = result(code, "BrokenTest.java");
        var validation = ValidationResult.status(ValidationStatus.FAILED);
        validation.setCodeHash(CodeFingerprint.sha256(code)); validation.setRepairAttempts(2);
        var diagnostic = new CompileDiagnostic("ERROR", "CANNOT_FIND_SYMBOL", "找不到方法 missing()", 17, 9,
                "missing();", true, "TEST_SOURCE", "/源码/BrokenTest.java");
        diagnostic.setValidationStage(ValidationStage.SOURCE_PREFLIGHT);
        validation.setDiagnostics(List.of(diagnostic)); result.setValidationResult(validation);
        result.setLlmMessage("模型响应截断，保留当前可审阅草稿。");
        var original = item("broken", "Source.java", BatchItemStatus.NEEDS_REVIEW, true);
        var item = new BatchItemSnapshot(original.target(), original.status(), original.attempt(), original.wave(), original.guidance(), original.strategies(),
                original.message(), ValidationStatus.FAILED, ClassJUnitStatus.NOT_RUN, true, 100, 200, original.attempts());
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "核对缺失符号", List.of(item)), ignored -> result);
        var saved = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        var savedDiagnostic = saved.getJSONArray("compileDiagnostics").getJSONObject(0);
        assertEquals("ERROR", savedDiagnostic.getString("severity")); assertEquals("CANNOT_FIND_SYMBOL", savedDiagnostic.getString("code"));
        assertEquals("找不到方法 missing()", savedDiagnostic.getString("message"));
        assertEquals(17, savedDiagnostic.getInt("line")); assertEquals(9, savedDiagnostic.getInt("column"));
        assertEquals("missing();", savedDiagnostic.getString("snippet")); assertTrue(savedDiagnostic.getBoolean("repairable"));
        assertEquals("TEST_SOURCE", savedDiagnostic.getString("sourceOrigin")); assertEquals("/源码/BrokenTest.java", savedDiagnostic.getString("sourcePath"));
        assertEquals("SOURCE_PREFLIGHT", savedDiagnostic.getString("validationStage"));
        assertEquals(CodeFingerprint.sha256(code), saved.getString("validatedCodeHash")); assertEquals(2, saved.getInt("compileRepairAttempts"));
        assertEquals("模型响应截断，保留当前可审阅草稿。", saved.getString("llmMessage"));
        assertFalse(saved.has("llmConfig")); assertFalse(saved.has("apiKey"));
    }

    public void testFullWorkflowEvidenceRetainsExecutedCandidateCoverageAndFailureHistory() throws Exception {
        String code = "class SampleTest {}"; var result = verifiedResult(code);
        var initial = new TestExecutionSummary(); initial.setFound(2); initial.setSucceeded(1); initial.setFailed(1); initial.setExitCode(1);
        initial.setEvidenceArchivePath("/runtime/initial-failed");
        var diagnostic = new RuntimeDiagnostic(); diagnostic.setTestId("SampleTest#boundary()");
        diagnostic.setExceptionType("AssertionFailedError"); diagnostic.setMessage("expected 2 but was 1");
        diagnostic.setExpectedValue("2"); diagnostic.setActualValue("1"); diagnostic.setSourceLine(17);
        diagnostic.setSourceSnippet("assertEquals(2, value);"); diagnostic.setFailurePhase(RuntimeFailurePhase.TEST_BODY);
        diagnostic.setTestFrame("SampleTest.boundary(SampleTest.java:17)"); diagnostic.setProductionFrame("Sample.value(Sample.java:9)");
        initial.setDiagnostics(List.of(diagnostic)); result.getRuntimeValidationReport().setInitialExecution(initial);
        result.getRuntimeValidationReport().incrementRuntimeRepairRounds();
        var gap = new CoverageGap(); gap.setLineNumber(9); gap.setSource("return other;");
        gap.setMissedCount(1); gap.setTotalCount(1); gap.setPathConstraints(List.of("n == 0"));
        result.getCoverageReport().setGaps(List.of(gap)); result.getCoverageReport().incrementRepairRounds();
        result.getCoverageReport().incrementExplorationRounds();
        result.getCoverageReport().setWorkflowRepairRounds(1);
        var original = item("verified", "Source.java", BatchItemStatus.VERIFIED, true);
        var item = executionItem(original, BatchItemStatus.VERIFIED, CoverageStatus.PASSED, .9, 1.0, 2, 1);
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "完整执行", List.of(item)), ignored -> result);
        var report = new JSONObject(Files.readString(manifest)); var saved = report.getJSONArray("items").getJSONObject(0);
        assertEquals(1, report.getInt("workflowVerifiedCount")); assertTrue(saved.getBoolean("workflowVerified"));
        assertTrue(saved.getBoolean("junitVerified")); assertTrue(saved.getBoolean("coverageVerified"));
        assertEquals("FINISHED", saved.getString("phase")); assertEquals("PASSED", saved.getString("coverageStatus"));
        assertEquals(1, saved.getInt("repairRounds")); assertEquals(1, saved.getInt("explorationRounds"));
        assertEquals(1, saved.getInt("totalRepairRounds"));
        var junit = saved.getJSONObject("junit"); assertEquals(CodeFingerprint.sha256(code), junit.getString("codeHash"));
        assertEquals("source-hash", junit.getString("sourceHash")); assertEquals(2, junit.getJSONObject("finalExecution").getInt("passed"));
        assertEquals("/runtime/final-pass", junit.getJSONObject("finalExecution").getString("evidenceArchivePath"));
        assertTrue(junit.getJSONObject("finalExecution").getBoolean("fullySuccessful"));
        var failure = junit.getJSONObject("initialExecution").getJSONArray("failures").getJSONObject(0);
        assertEquals(17, failure.getInt("line")); assertEquals("2", failure.getString("expected"));
        assertEquals("1", failure.getString("actual")); assertEquals("TEST_BODY", failure.getString("phase"));
        var coverage = saved.getJSONObject("coverage"); assertTrue(coverage.getBoolean("matchesCurrentCandidate"));
        assertEquals(9, coverage.getJSONObject("line").getInt("covered")); assertEquals(1, coverage.getJSONObject("line").getInt("missed"));
        assertEquals(10, coverage.getJSONObject("line").getInt("total")); assertEquals(.9, coverage.getDouble("lineThreshold"), .0001);
        assertEquals(.8, coverage.getDouble("branchThreshold"), .0001);
        assertEquals("TARGET_REACHED", coverage.getString("stopReason")); assertEquals(9, coverage.getJSONArray("gaps").getJSONObject(0).getInt("line"));
        assertEquals("environment-hash", coverage.getJSONObject("measurementEvidence").getString("environmentHash"));
        assertFalse(Files.readString(manifest).contains("do-not-export-runtime-setting"));
    }

    public void testNoBranchMeasurementRemainsNotApplicableInsteadOfInventedPerfectCoverage() throws Exception {
        var result = verifiedResult("class SampleTest {}");
        result.getCoverageReport().getGenerated().setBranch(new CoverageMetric());
        var item = executionItem(item("no-branches", "Source.java", BatchItemStatus.VERIFIED, true),
                BatchItemStatus.VERIFIED, CoverageStatus.PASSED, .9, null, 0, 0);
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "", List.of(item)), ignored -> result);
        var saved = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertTrue(saved.getBoolean("workflowVerified")); assertTrue(saved.isNull("branchCoverage"));
        var branch = saved.getJSONObject("coverage").getJSONObject("branch");
        assertFalse(branch.getBoolean("applicable")); assertEquals(0, branch.getInt("total")); assertTrue(branch.isNull("rate"));
    }

    public void testCompileOnlyOrStaleProofCannotBeArchivedAsCompleteWorkflowSuccess() throws Exception {
        String code = "class SampleTest {}"; var compileOnly = result(code, "SampleTest.java");
        compileOnly.getValidationResult().setCodeHash(CodeFingerprint.sha256(code));
        var falselyVerified = executionItem(item("compile-only", "Source.java", BatchItemStatus.VERIFIED, true),
                BatchItemStatus.VERIFIED, CoverageStatus.PASSED, .9, 1.0, 0, 0);
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "", List.of(falselyVerified)), ignored -> compileOnly);
        var report = new JSONObject(Files.readString(manifest)); var saved = report.getJSONArray("items").getJSONObject(0);
        assertFalse(saved.getBoolean("workflowVerified")); assertEquals(0, report.getInt("workflowVerifiedCount"));
        assertEquals("NEEDS_REVIEW", saved.getString("status")); assertEquals("VERIFIED", saved.getString("reportedStatus"));
        assertFalse(saved.getBoolean("junitVerified")); assertFalse(saved.getBoolean("coverageVerified"));
        assertTrue(saved.getJSONObject("coverage").isNull("lineThreshold"));
        var stale = verifiedResult(code); stale.getGeneratedTestFile().setContent("class ChangedTest {}");
        manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(2, "", List.of(falselyVerified)), ignored -> stale);
        saved = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertEquals("NEEDS_REVIEW", saved.getString("status")); assertFalse(saved.getBoolean("workflowVerified"));
        assertFalse(saved.getJSONObject("junit").getBoolean("matchesCurrentCandidate"));
        assertFalse(saved.getJSONObject("coverage").getBoolean("matchesCurrentCandidate"));
    }

    public void testBelowTargetAndOracleStopRetainTheirActualDispositionForPostBatchReview() throws Exception {
        String code = "class SampleTest {}"; var result = verifiedResult(code);
        result.getCoverageReport().setStatus(CoverageStatus.BELOW_THRESHOLD);
        result.getCoverageReport().setStopReason(CoverageStopReason.MAX_ROUNDS);
        result.getCoverageReport().getGenerated().setLine(new CoverageMetric(6, 4));
        var below = executionItem(item("below", "Source.java", BatchItemStatus.BELOW_TARGET, true),
                BatchItemStatus.BELOW_TARGET, CoverageStatus.BELOW_THRESHOLD, .6, 1.0, 0, 5);
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "", List.of(below)), ignored -> result);
        var saved = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertEquals("BELOW_TARGET", saved.getString("status")); assertFalse(saved.getBoolean("workflowVerified"));
        assertTrue(saved.getBoolean("junitVerified")); assertTrue(saved.getBoolean("coverageVerified"));
        assertEquals("MAX_ROUNDS", saved.getJSONObject("coverage").getString("stopReason"));
        result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.NEEDS_REVIEW);
        result.getRuntimeValidationReport().setStopReason(ClassJUnitStopReason.ORACLE_INCONCLUSIVE);
        result.getCoverageReport().setStatus(CoverageStatus.NEEDS_REVIEW);
        result.getCoverageReport().setStopReason(CoverageStopReason.ORACLE_INCONCLUSIVE);
        var oracle = new OracleAssessment(); oracle.setRootCauseCategory("business expectation lacks evidence");
        result.getRuntimeValidationReport().setOracleAssessment(oracle);
        var stopped = executionItem(item("oracle", "Source.java", BatchItemStatus.NEEDS_REVIEW, true),
                BatchItemStatus.NEEDS_REVIEW, CoverageStatus.NEEDS_REVIEW, null, null, 1, 0);
        manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(2, "", List.of(stopped)), ignored -> result);
        saved = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertEquals("NEEDS_REVIEW", saved.getString("status")); assertFalse(saved.getBoolean("workflowVerified"));
        assertEquals("ORACLE_INCONCLUSIVE", saved.getJSONObject("junit").getString("stopReason"));
        assertEquals("business expectation lacks evidence", saved.getJSONObject("junit").getJSONObject("oracleAssessment").getString("rootCauseCategory"));
        assertEquals("NEEDS_REVIEW", saved.getJSONObject("coverage").getString("status"));
    }

    public void testStateChangesCannotRewriteDraftReferencedByAnOlderCheckpoint() throws Exception {
        var first = item("sample", "Source.java", BatchItemStatus.COMPILED, true);
        String code = "class SampleTest {}"; var result = result(code, "SampleTest.java");
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "first", List.of(first)), ignored -> result);
        var original = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        Path firstDraft = manifest.getParent().resolve(original.getString("draftPath")); String firstBytes = Files.readString(firstDraft);
        var stale = new BatchItemSnapshot(first.target(), BatchItemStatus.STALE, first.attempt(), first.wave(), first.guidance(), first.strategies(),
                "源码已改变", ValidationStatus.STALE, ClassJUnitStatus.STALE, true, first.startedAtMillis(), first.finishedAtMillis(), first.attempts());
        BatchReportArchive.write(temporary.resolve("cache"), snapshot(2, "second", List.of(stale)), ignored -> result);
        var current = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertEquals(original.getString("codeHash"), current.getString("codeHash"));
        assertFalse(original.getString("draftPath").equals(current.getString("draftPath")));
        assertEquals(firstBytes, Files.readString(firstDraft));
        assertEquals(original.getString("archiveCodeHash"), CodeFingerprint.sha256(Files.readString(firstDraft)));
        assertTrue(Files.readString(manifest.getParent().resolve(current.getString("draftPath"))).contains("编译=STALE"));
    }

    public void testRepeatedRevisionIsIdempotentAndDifferentContentsAreRejected() throws Exception {
        var item = item("sample", "Source.java", BatchItemStatus.COMPILED, true);
        var snapshot = snapshot(1, "same", List.of(item)); var result = result("class SampleTest {}", "SampleTest.java");
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot, ignored -> result);
        Path checkpoint = manifest.getParent().resolve("checkpoints/revision-1.json");
        String previous = Files.readString(manifest), immutable = Files.readString(checkpoint);
        BatchReportArchive.write(temporary.resolve("cache"), snapshot, ignored -> result);
        assertEquals(immutable, Files.readString(checkpoint));
        assertTrue(new JSONObject(previous).similar(new JSONObject(Files.readString(manifest))));
        try { BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "different", List.of(item)), ignored -> result); fail("same revision changed"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("同一版本")); }
        assertEquals(immutable, Files.readString(checkpoint));
        assertTrue(new JSONObject(previous).similar(new JSONObject(Files.readString(manifest))));
    }

    public void testMissingCapturedResultCannotPublishAFalseCheckpoint() throws Exception {
        var item = item("sample", "Source.java", BatchItemStatus.COMPILED, true);
        Path root = temporary.resolve("cache");
        Path manifest = BatchReportArchive.write(root, snapshot(1, "old", List.of(item)), ignored -> result("class FirstTest {}", "FirstTest.java"));
        String previous = Files.readString(manifest);
        try { BatchReportArchive.write(root, snapshot(2, "new", List.of(item)), ignored -> null); fail("missing result"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("重新捕获")); }
        assertEquals(previous, Files.readString(manifest));
    }

    public void testArchiveWriterReusesFrozenRowsAndInvalidatesChangedEvidence() throws Exception {
        var writer = new BatchReportArchive.Writer();
        var first = item("first", "Source.java", BatchItemStatus.COMPILED, true);
        var second = item("second", "Source.java", BatchItemStatus.COMPILED, true);
        var requested = new AtomicInteger();
        String code = "class SampleTest {}";
        Supplier<GenerationResult> unchanged = () -> {
            requested.incrementAndGet();
            return result(code, "SampleTest.java");
        };
        Path root = temporary.resolve("cache");
        Path manifest = writer.write(root, snapshot(1, "first", List.of(first)), Map.of("first", unchanged));
        var original = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        writer.write(root, snapshot(2, "second", List.of(first, second)),
                Map.of("first", unchanged, "second", () -> result("class SecondTest {}", "SecondTest.java")));
        assertEquals(1, requested.get());
        var carried = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertTrue(original.similar(carried));

        writer.write(root, snapshot(3, "updated evidence", List.of(first)), Map.of("first", () -> {
            var updated = result(code, "SampleTest.java");
            updated.getRuntimeValidationReport().setMessage("新诊断，测试文本保持相同");
            return updated;
        }));
        var updated = new JSONObject(Files.readString(manifest)).getJSONArray("items").getJSONObject(0);
        assertEquals(original.getString("codeHash"), updated.getString("codeHash"));
        assertEquals("新诊断，测试文本保持相同", updated.getJSONObject("junit").getString("message"));
        assertTrue(original.similar(new JSONObject(Files.readString(manifest.resolveSibling("checkpoints/revision-1.json")))
                .getJSONArray("items").getJSONObject(0)));
    }

    public void testSessionPathTraversalIsRejectedBeforeAnyOutput() throws Exception {
        var original = snapshot(1, "", List.of());
        var invalid = new BatchSnapshot("../escaped", original.revision(), original.status(), original.wave(), original.activeCount(),
                original.queuedCount(), original.completedCount(), original.concurrency(), original.waveSize(), original.guidance(),
                original.strategies(), original.pauseReason(), original.items());
        Path root = temporary.resolve("cache");
        try { BatchReportArchive.write(root, invalid, ignored -> null); fail("invalid session path"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("标识无效")); }
        assertFalse(Files.exists(root)); assertFalse(Files.exists(temporary.resolve("escaped")));
    }

    public void testMarkdownGroupsClassesAndKeepsLongSignaturesOutOfTableRows() throws Exception {
        String longName = "calculateVeryLongMethodNameForReadableReports";
        String owner = "a.very.long.java.package.name.ReportService";
        String signature = owner + "#" + longName + "(some.extremely.long.package.InputType)";
        String overload = owner + "#" + longName + "(int)";
        var first = item(new BatchTarget("first", "/src/ReportService.java", signature, "source-hash", signature),
                BatchItemStatus.COMPILED, true);
        var second = item(new BatchTarget("second", "/src/ReportService.java", overload, "source-hash", overload),
                BatchItemStatus.FAILED, false);
        var other = item("other", "/other/Source.java", BatchItemStatus.QUEUED, false);
        Path manifest = BatchReportArchive.write(temporary.resolve("cache"), snapshot(1, "", List.of(first, second, other)),
                ignored -> result("class ReportServiceTest {}", "ReportServiceTest.java"));
        String markdown = Files.readString(manifest.resolveSibling("report.md"));
        assertTrue(markdown.contains("## ReportService\n"));
        assertTrue(markdown.contains("## Source\n"));
        assertTrue(markdown.contains("生成失败 1"));
        var methodRows = markdown.lines().filter(line -> line.startsWith("| calculate")).toList();
        assertEquals(2, methodRows.size());
        assertTrue(methodRows.get(0).contains("…（1） | 仅编译通过 | — | — | [查看][draft-1]"));
        assertTrue(methodRows.get(1).contains("…（2） | 生成失败 | — | — | —"));
        assertTrue(methodRows.stream().allMatch(line -> line.length() < 100));
        assertTrue(markdown.contains(signature));
        assertTrue(markdown.contains(overload));
        assertTrue(markdown.contains("[draft-1]: drafts/"));
        assertEquals(signature, new JSONObject(Files.readString(manifest)).getJSONArray("items")
                .getJSONObject(0).getString("methodSignature"));
    }

    private BatchItemSnapshot item(String id, String source, BatchItemStatus status, boolean hasResult) {
        return item(new BatchTarget(id, source, "sample.Source#value(int)", "source-hash", "Source.value(int)"), status, hasResult);
    }
    private BatchItemSnapshot item(BatchTarget target, BatchItemStatus status, boolean hasResult) {
        return new BatchItemSnapshot(target, status,
                1, 1, "当次指导", TestStrategySelection.defaults(), "任务信息", ValidationStatus.PASSED, ClassJUnitStatus.NOT_RUN, hasResult, 100, 200,
                List.of(new BatchAttemptSnapshot(1, 1, "当次指导", TestStrategySelection.defaults(), status, "任务信息", ValidationStatus.PASSED,
                        ClassJUnitStatus.NOT_RUN, 100, 200)));
    }
    private BatchSnapshot snapshot(long revision, String guidance, List<BatchItemSnapshot> items) {
        int queued = (int)items.stream().filter(item -> item.status() == BatchItemStatus.QUEUED).count();
        return new BatchSnapshot("session-001", revision, BatchStatus.AWAITING_REVIEW, 1, 0, queued, items.size() - queued,
                2, 5, guidance, TestStrategySelection.defaults(), "等待人工指导", items);
    }
    private BatchItemSnapshot guided(BatchItemSnapshot item, String guidance, int attempt) {
        return new BatchItemSnapshot(item.target(), item.status(), attempt, attempt, guidance, item.strategies(), item.message(),
                item.validationStatus(), item.junitStatus(), item.hasResult(), item.startedAtMillis(), item.finishedAtMillis(), item.attempts());
    }
    private GenerationResult result(String code, String fileName) {
        var result = new GenerationResult(); var file = new GeneratedTestFile(); file.setFileName(fileName); file.setContent(code);
        result.setGeneratedTestFile(file); result.setValidationResult(ValidationResult.status(ValidationStatus.PASSED)); return result;
    }
    private BatchItemSnapshot executionItem(BatchItemSnapshot item, BatchItemStatus status, CoverageStatus coverage,
                                            Double line, Double branch, int repairs, int explorations) {
        return new BatchItemSnapshot(item.target(), status, item.attempt(), item.wave(), item.guidance(), item.strategies(), item.message(),
                item.validationStatus(), ClassJUnitStatus.PASSED, true, item.startedAtMillis(), item.finishedAtMillis(), item.attempts(),
                BatchTaskPhase.FINISHED, coverage, line, branch, repairs, explorations);
    }
    private GenerationResult verifiedResult(String code) {
        var result = result(code, "SampleTest.java"); String hash = CodeFingerprint.sha256(code);
        result.getValidationResult().setCodeHash(hash);
        var execution = new TestExecutionSummary(); execution.setFound(2); execution.setSucceeded(2); execution.setExitCode(0);
        execution.setTestCases(List.of(new TestCaseExecution("SampleTest#normal()", true, false), new TestCaseExecution("SampleTest#boundary()", true, false)));
        execution.setEvidenceArchivePath("/runtime/final-pass");
        var evidence = new CandidateEvidence(new CandidateIdentity("source-hash", hash, "environment-hash"), 42,
                Map.of("private-runtime-setting", "do-not-export-runtime-setting"));
        var runtime = ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED); runtime.setCodeHash(hash); runtime.setSourceHash("source-hash");
        runtime.setFinalExecution(execution); runtime.setCandidateEvidence(evidence); result.setRuntimeValidationReport(runtime);
        var coverage = CoverageReport.status(CoverageStatus.PASSED); coverage.setSourceHash("source-hash");
        coverage.setStopReason(CoverageStopReason.TARGET_REACHED); coverage.setCandidateEvidence(evidence);
        coverage.setLineThreshold(.9); coverage.setBranchThreshold(.8);
        var measurement = new CoverageSnapshot(); measurement.setAvailable(true); measurement.setCandidateEvidence(evidence);
        measurement.setMeasurementScope("METHOD"); measurement.setMeasuredMethods(List.of("sample.Source#value(int)"));
        measurement.setLine(new CoverageMetric(9, 1)); measurement.setBranch(new CoverageMetric(2, 0)); measurement.setExecution(execution);
        coverage.setGenerated(measurement); result.setCoverageReport(coverage); return result;
    }
}
