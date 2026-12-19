package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.BatchItemSnapshot;
import com.casc.unittestagent.batch.BatchSnapshot;
import com.casc.unittestagent.batch.BatchExecutionEvidence;
import com.casc.unittestagent.batch.BatchItemStatus;
import com.casc.unittestagent.batch.BatchStatus;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

/** Local evidence only: the archive never invokes a writer or modifies a target project source file. */
public final class BatchReportArchive {
    private static final String LIMITS = "同一会话内可暂停并继续；IDE 重启后保留报告和草稿，执行队列需重新创建。";
    private BatchReportArchive() { }

    /**
     * Call from a single background archive writer. Results must be captured with this snapshot,
     * before the human can resume/retry: looking them up in a live session later can mix attempts.
     * Returns the report.json manifest; each manifest is replaced only after its drafts are complete.
     */
    public static Path write(Path root, BatchSnapshot snapshot, Function<String, GenerationResult> results) throws IOException {
        return write(root, snapshot, results, null, null);
    }

    /** One worker owns this cache. Frozen suppliers compare equal only for the same preserved result. */
    public static final class Writer {
        private Path directory;
        private Map<String, CachedItem> items = Map.of();

        public Path write(Path root, BatchSnapshot snapshot, Map<String, Supplier<GenerationResult>> results) throws IOException {
            return BatchReportArchive.write(root, snapshot, id -> {
                var result = results.get(id);
                return result == null ? null : result.get();
            }, this, results);
        }
    }

    private static Path write(Path root, BatchSnapshot snapshot, Function<String, GenerationResult> results,
                              Writer cache, Map<String, Supplier<GenerationResult>> frozenResults) throws IOException {
        if (snapshot == null || root == null || results == null) throw new IllegalArgumentException("缺少批量归档上下文。");
        if (snapshot.id() == null || !snapshot.id().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
            throw new IOException("批量会话标识无效，未写入归档。");
        if (snapshot.revision() < 0) throw new IOException("批量检查点版本无效。");
        Path directory = root.toAbsolutePath().normalize().resolve(snapshot.id());
        if (Files.isSymbolicLink(directory)) throw new IOException("批量归档目录不能是符号链接。");
        if (cache != null && !directory.equals(cache.directory)) {
            cache.directory = directory;
            cache.items = Map.of();
        }
        var report = new JSONObject().put("schemaVersion", 2).put("sessionId", snapshot.id())
                .put("revision", snapshot.revision()).put("archivedAt", Instant.now().toString())
                .put("status", snapshot.status().name()).put("wave", snapshot.wave())
                .put("activeCount", snapshot.activeCount()).put("queuedCount", snapshot.queuedCount())
                .put("completedCount", snapshot.completedCount()).put("concurrency", snapshot.concurrency())
                .put("waveSize", snapshot.waveSize()).put("guidance", text(snapshot.guidance()))
                .put("strategies", strategies(snapshot.strategies())).put("pauseReason", text(snapshot.pauseReason()))
                .put("draftOnly", true).put("queueRestorable", false).put("limitations", LIMITS);
        var items = new JSONArray();
        var drafts = new ArrayList<Draft>();
        var ids = new HashSet<String>();
        var counts = new TreeMap<String, Integer>();
        var updatedCache = cache == null ? null : new HashMap<String, CachedItem>();
        for (var item : snapshot.items()) {
            String id = item.target().id();
            if (!ids.add(id)) throw new IOException("批量归档包含重复目标，未更新报告。");
            Supplier<GenerationResult> frozen = item.hasResult() && frozenResults != null ? frozenResults.get(id) : null;
            var previous = cache == null ? null : cache.items.get(id);
            var rendered = previous != null && previous.item().equals(item)
                    && java.util.Objects.equals(previous.result(), frozen) ? previous.rendered()
                    : renderItem(item, item.hasResult() ? results.apply(id) : null);
            if (updatedCache != null) updatedCache.put(id, new CachedItem(item, frozen, rendered));
            drafts.addAll(rendered.drafts());
            counts.merge(rendered.row().getString("status"), 1, Integer::sum);
            items.put(rendered.row());
        }
        int verified = 0;
        for (int i = 0; i < items.length(); i++) if (items.getJSONObject(i).getBoolean("workflowVerified")) verified++;
        report.put("items", items).put("itemStatusCounts", counts).put("workflowVerifiedCount", verified);
        Files.createDirectories(directory);
        Path manifest = directory.resolve("report.json");
        if (Files.isRegularFile(manifest)) {
            try {
                long previous = new JSONObject(Files.readString(manifest, StandardCharsets.UTF_8)).getLong("revision");
                if (previous > snapshot.revision()) throw new IOException("已保留更新的批量检查点，拒绝旧报告覆盖。");
            } catch (org.json.JSONException malformed) {
                throw new IOException("现有批量报告无法读取，未覆盖原有证据。", malformed);
            }
        }
        Path checkpointDirectory = directory.resolve("checkpoints");
        createSafeDirectories(directory, checkpointDirectory);
        Path checkpoint = checkpointDirectory.resolve("revision-" + snapshot.revision() + ".json");
        boolean checkpointExists = Files.exists(checkpoint);
        if (checkpointExists) {
            if (Files.isSymbolicLink(checkpoint)) throw new IOException("历史检查点不能是符号链接。");
            JSONObject saved;
            try { saved = new JSONObject(Files.readString(checkpoint, StandardCharsets.UTF_8)); }
            catch (org.json.JSONException malformed) { throw new IOException("历史检查点无法读取，未覆盖原有证据。", malformed); }
            var previous = new JSONObject(saved.toString()); previous.remove("archivedAt");
            var current = new JSONObject(report.toString()); current.remove("archivedAt");
            if (!previous.similar(current)) throw new IOException("同一版本检查点内容发生变化，未覆盖历史证据。");
            report = saved; // Repeated delivery of the same revision keeps its original archive timestamp.
        }
        for (var draft : drafts) {
            Path destination = directory.resolve(draft.relative());
            createSafeDirectories(directory, destination.getParent());
            immutableWrite(destination, draft.code());
        }
        String json = report.toString(2) + "\n";
        if (!checkpointExists) immutableWrite(checkpoint, json);
        atomicWrite(directory.resolve("report.md"), markdown(report));
        atomicWrite(manifest, json);
        if (cache != null) cache.items = updatedCache;
        return manifest;
    }

    private static ArchivedItem renderItem(BatchItemSnapshot item, GenerationResult result) throws IOException {
        var row = item(item);
        String id = item.target().id();
        var drafts = new ArrayList<Draft>();
        if (item.hasResult()) {
            if (result == null) throw new IOException("检查点结果已变化，请重新捕获结果后归档。");
            row.put("junit", junit(result.getRuntimeValidationReport()))
                    .put("coverage", coverage(result.getCoverageReport()))
                    .put("classCoverage", new JSONObject().put("available",result.getFinalTestFileReport().getClassCoverage().isAvailable())
                            .put("scope",result.getFinalTestFileReport().getClassCoverage().getMeasurementScope())
                            .put("line",metric(result.getFinalTestFileReport().getClassCoverage().getLine()))
                            .put("branch",metric(result.getFinalTestFileReport().getClassCoverage().getBranch())))
                    .put("totalRepairRounds", result.getCoverageReport().getWorkflowRepairRounds() >= 0
                            ? result.getCoverageReport().getWorkflowRepairRounds()
                            : result.getRuntimeValidationReport().getRuntimeRepairRounds() + result.getCoverageReport().getRepairRounds());
            var file = result.getGeneratedTestFile();
            String code = file == null || file.getContent() == null ? "" : file.getContent();
            var quality = code.isBlank() ? TestQualityReport.empty()
                    : com.casc.unittestagent.validation.TestQualityAnalyzer.assess(result, code);
            var assessment = BatchExecutionEvidence.assess(result, item.target().sourceHash(), quality);
            boolean current = item.status() != BatchItemStatus.STALE && item.status() != BatchItemStatus.CANCELLED;
            row.put("compileVerified", current && assessment.compileVerified())
                    .put("junitVerified", current && assessment.junitVerified())
                    .put("coverageVerified", current && assessment.coverageVerified())
                    .put("workflowVerified", current && ((item.status() == BatchItemStatus.VERIFIED && assessment.status() == BatchItemStatus.VERIFIED)
                            || (item.status() == BatchItemStatus.TEST_PASSED && assessment.status() == BatchItemStatus.TEST_PASSED)))
                    .put("repairRounds", assessment.repairRounds()).put("explorationRounds", assessment.explorationRounds())
                    .put("lineCoverage", current && assessment.coverageVerified() ? finite(assessment.lineCoverage()) : JSONObject.NULL)
                    .put("branchCoverage", current && assessment.coverageVerified() ? finite(assessment.branchCoverage()) : JSONObject.NULL)
                    .put("evidenceAssessment", assessment.status().name()).put("evidenceMessage", assessment.message());
            row.getJSONObject("junit").put("matchesCurrentCandidate", current && assessment.junitVerified());
            row.getJSONObject("coverage").put("matchesCurrentCandidate", current && assessment.coverageVerified());
            if ((item.status() == BatchItemStatus.VERIFIED || item.status() == BatchItemStatus.BELOW_TARGET)
                    && assessment.status() != BatchItemStatus.VERIFIED && assessment.status() != BatchItemStatus.BELOW_TARGET)
                row.put("reportedStatus", item.status().name()).put("status", BatchItemStatus.NEEDS_REVIEW.name());
            row.put("generatedByLlm", result.isGeneratedByLlm()).put("ruleBasedFallback", result.isRuleBasedFallback())
                    .put("warnings", result.getWarnings()).put("llmMessage", text(result.getLlmMessage()));
            var workflow = result.getWorkflowReport();
            var findings=new JSONArray();for(var finding:quality.findings())findings.put(new JSONObject().put("method",finding.method()).put("kind",finding.kind().name()).put("line",finding.line()).put("message",finding.message()));
            row.put("testQuality",new JSONObject().put("codeHash",quality.codeHash()).put("behaviorChecks",quality.checked()).put("weakChecks",quality.weak())
                    .put("uncertainChecks",quality.uncertain()).put("planningGaps",quality.planningGaps()).put("findings",findings));
            row.put("workflow", new JSONObject().put("modelRequests", workflow.getModelRequests())
                    .put("requestLimit", workflow.getRequestLimit()).put("durationMillis", workflow.getDurationMillis())
                    .put("firstReadyMillis", workflow.getFirstReadyMillis())
                    .put("stopReason", workflow.getStopReason()));
            var incremental = result.getIncrementalReport(); var revisions = new JSONArray();
            var scenarios=new JSONArray();
            for(var scene:result.getScenarios())scenarios.put(new JSONObject().put("id",scene.getScenarioId())
                    .put("methodName",text(scene.getMethodNameEn())).put("type",text(scene.getType()))
                    .put("enabled",scene.isEnabled()).put("readiness",scene.getReadiness().name()));
            row.put("scenarios",scenarios);
            var candidates = new ArrayList<>(incremental.getRevisions());
            candidates.addAll(incremental.getRejectedCandidates());
            for (var revision : candidates) {
                var candidate=revision.snapshot(); var test=candidate.getGeneratedTestFile();
                if(test==null || test.getContent().isBlank())continue;
                String candidateHash=CodeFingerprint.sha256(test.getContent());
                String candidateName=test.getFileName();
                if(candidateName==null || !candidateName.matches("[A-Za-z_$][A-Za-z0-9_$]*\\.java"))candidateName="GeneratedTest.java";
                Path path=Path.of("revisions",CodeFingerprint.sha256(id),candidateHash,candidateName);
                drafts.add(new Draft(path,test.getContent()));
                revisions.put(new JSONObject().put("number",revision.number()).put("parentCodeHash",revision.parentCodeHash())
                        .put("codeHash",candidateHash).put("scenarioIds",revision.scenarioIds()).put("path",path.toString().replace('\\','/'))
                        .put("rejected",incremental.getRejectedCandidates().contains(revision)).put("junit",junit(candidate.getRuntimeValidationReport())));
            }
            row.put("incremental",new JSONObject().put("enabled",incremental.isEnabled()).put("requested",incremental.getRequested())
                    .put("caseMappings",incremental.getCaseMappings()).put("blocked",incremental.getBlocked())
                    .put("completed",incremental.getCompleted()).put("deferred",incremental.getDeferred()).put("pending",incremental.getPending())
                    .put("stopReason",incremental.getStopReason()).put("revisions",revisions));
            var validation = result.getValidationResult();
            if (validation != null) {
                var diagnostics = new JSONArray();
                for (var diagnostic : validation.getDiagnostics()) diagnostics.put(new JSONObject()
                        .put("severity", text(diagnostic.getSeverity())).put("code", text(diagnostic.getCode()))
                        .put("message", text(diagnostic.getMessage())).put("line", diagnostic.getLine())
                        .put("column", diagnostic.getColumn()).put("snippet", text(diagnostic.getSnippet()))
                        .put("repairable", diagnostic.isRepairable()).put("sourceOrigin", text(diagnostic.getSourceOrigin()))
                        .put("sourcePath", text(diagnostic.getSourcePath())).put("validationStage", diagnostic.getValidationStage().name()));
                row.put("compileDiagnostics", diagnostics).put("validatedCodeHash", text(validation.getCodeHash()))
                        .put("compileRepairAttempts", validation.getRepairAttempts());
            }
            boolean hasCode = !code.isBlank();
            row.put("hasCode", hasCode);
            if (hasCode) {
                String codeHash = quality.codeHash();
                String fileName = file.getFileName();
                if (fileName == null || !fileName.matches("[A-Za-z_$][A-Za-z0-9_$]*\\.java")) fileName = "GeneratedTest.java";
                String copy = "// UnitMind 批量草稿；批量状态=" + row.getString("status") + "；编译=" + item.validationStatus().name()
                        + "；JUnit=" + item.junitStatus().name() + "；覆盖率=" + item.coverageStatus().name()
                        + "。写入项目仍需最终完整测试文件验证。\n" + code;
                String archiveCodeHash = CodeFingerprint.sha256(copy);
                Path relative = Path.of("drafts", CodeFingerprint.sha256(id), archiveCodeHash, fileName);
                drafts.add(new Draft(relative, copy));
                row.put("codeHash", codeHash).put("archiveCodeHash", archiveCodeHash)
                        .put("draftPath", relative.toString().replace('\\', '/'));
            }
        } else row.put("hasCode", false);
        return new ArchivedItem(row, List.copyOf(drafts));
    }

    private static JSONObject item(BatchItemSnapshot item) {
        var attempts = new JSONArray();
        for (var attempt : item.attempts()) attempts.put(new JSONObject().put("number", attempt.number()).put("wave", attempt.wave())
                .put("guidance", text(attempt.guidance())).put("strategies", strategies(attempt.strategies()))
                .put("status", attempt.status().name()).put("message", text(attempt.message()))
                .put("validationStatus", attempt.validationStatus().name()).put("junitStatus", attempt.junitStatus().name())
                .put("phase", attempt.phase().name()).put("coverageStatus", attempt.coverageStatus().name())
                .put("lineCoverage", finite(attempt.lineCoverage())).put("branchCoverage", finite(attempt.branchCoverage()))
                .put("repairRounds", attempt.repairRounds()).put("explorationRounds", attempt.explorationRounds())
                .put("startedAtMillis", attempt.startedAtMillis()).put("finishedAtMillis", attempt.finishedAtMillis()));
        return new JSONObject().put("id", item.target().id()).put("sourcePath", item.target().sourcePath())
                .put("methodSignature", item.target().methodSignature()).put("sourceHash", item.target().sourceHash())
                .put("displayName", item.target().displayName()).put("status", item.status().name())
                .put("attempt", item.attempt()).put("wave", item.wave()).put("guidance", text(item.guidance()))
                .put("strategies", strategies(item.strategies())).put("message", text(item.message()))
                .put("validationStatus", item.validationStatus().name()).put("junitStatus", item.junitStatus().name())
                .put("phase", item.phase().name()).put("coverageStatus", item.coverageStatus().name())
                .put("lineCoverage", finite(item.lineCoverage())).put("branchCoverage", finite(item.branchCoverage()))
                .put("repairRounds", item.repairRounds()).put("explorationRounds", item.explorationRounds())
                .put("hasResult", item.hasResult()).put("startedAtMillis", item.startedAtMillis())
                .put("finishedAtMillis", item.finishedAtMillis()).put("attempts", attempts)
                .put("compileDiagnostics", new JSONArray()).put("llmMessage", "")
                .put("compileVerified", false).put("junitVerified", false).put("coverageVerified", false).put("workflowVerified", false)
                .put("junit", junit(ClassJUnitRepairReport.status(item.junitStatus())))
                .put("coverage", coverage(CoverageReport.status(item.coverageStatus())));
    }
    private static JSONObject junit(ClassJUnitRepairReport report) {
        var attempts = new JSONArray();
        for (var attempt : report.getAttempts()) attempts.put(new JSONObject()
                .put("round", attempt.getRound()).put("scope", attempt.getRepairScope().name())
                .put("candidateHash", text(attempt.getCandidateHash())).put("accepted", attempt.isAccepted())
                .put("diagnosticOnly",attempt.isDiagnosticOnly()).put("candidateCode",attempt.getCandidateCode())
                .put("diagnosis", text(attempt.getDiagnosis())).put("rejectionReason", text(attempt.getRejectionReason()))
                .put("focusedTestIds", attempt.getFocusedTestIds()).put("changedTestIds", attempt.getChangedTestIds())
                .put("fixtureChanged", attempt.isFixtureChanged()).put("execution", execution(attempt.getExecution())));
        return new JSONObject().put("status", report.getStatus().name()).put("stopReason", report.getStopReason().name())
                .put("codeHash", report.getCodeHash()).put("sourceHash", report.getSourceHash())
                .put("evidence", evidence(report.getCandidateEvidence())).put("message", report.getMessage())
                .put("runtimeConfigurationOrigin", report.getRuntimeConfigurationOrigin())
                .put("runtimeRepairRounds", report.getRuntimeRepairRounds()).put("compileRepairRounds", report.getCompileRepairRounds())
                .put("fixtureRepairRounds", report.getFixtureRepairRounds()).put("modelRequests", report.getModelRequests())
                .put("mechanicalCleanupRounds", report.getMechanicalCleanupRounds())
                .put("regressionRejections", report.getRegressionRejections()).put("durationMillis", report.getDurationMillis())
                .put("initialExecution", execution(report.getInitialExecution())).put("finalExecution", execution(report.getFinalExecution()))
                .put("attempts", attempts).put("oracleAssessment", oracle(report.getOracleAssessment()))
                .put("sourceBugAnalysis", sourceBug(report.getSourceBugAnalysis()));
    }
    private static JSONObject coverage(CoverageReport report) {
        var generated = report.getGenerated(); var gaps = new JSONArray();
        for (var gap : report.getGaps()) gaps.put(new JSONObject().put("kind", gap.getKind().name())
                .put("line", gap.getLineNumber()).put("source", gap.getSource()).put("context", gap.getContext())
                .put("missed", gap.getMissedCount()).put("total", gap.getTotalCount()).put("branchId", gap.getBranchId())
                .put("predicate", gap.getPredicate()).put("missingDirection", gap.getMissingDirection())
                .put("pathConstraints", gap.getPathConstraints()).put("branchAlternatives", gap.getBranchAlternatives()));
        return new JSONObject().put("status", report.getStatus().name()).put("stopReason", report.getStopReason().name())
                .put("phase", report.getPhase().name()).put("message", report.getMessage())
                .put("codeHash", report.getCodeHash()).put("sourceHash", report.getSourceHash())
                .put("evidence", evidence(report.getCandidateEvidence())).put("measurementEvidence", evidence(generated.getCandidateEvidence()))
                .put("available", generated.isAvailable()).put("measurementScope", generated.getMeasurementScope())
                .put("measuredMethods", generated.getMeasuredMethods()).put("line", metric(generated.getLine()))
                .put("branch", metric(generated.getBranch())).put("lineThreshold", finite(report.getLineThreshold()))
                .put("branchThreshold", finite(report.getBranchThreshold())).put("execution", execution(generated.getExecution()))
                .put("rounds", report.getRounds()).put("repairRounds", report.getRepairRounds()).put("explorationRounds", report.getExplorationRounds())
                .put("workflowRepairRounds", report.getWorkflowRepairRounds() >= 0 ? report.getWorkflowRepairRounds() : JSONObject.NULL)
                .put("modelRequests", report.getModelRequests()).put("acceptedCandidates", report.getAcceptedCandidates())
                .put("compileFailures", report.getCompileFailures()).put("runtimeFailures", report.getRuntimeFailures())
                .put("noProgressCandidates", report.getNoProgressCandidates()).put("transportRetries", report.getTransportRetries())
                .put("formatRetries", report.getFormatRetries()).put("durationMillis", report.getDurationMillis())
                .put("runtimeConfigurationOrigin", report.getRuntimeConfigurationOrigin()).put("gaps", gaps)
                .put("failingTestNamesAtStop", report.getFailingTestNamesAtStop()).put("oracleAssessment", oracle(report.getOracleAssessment()))
                .put("sourceBugAnalysis", sourceBug(report.getSourceBugAnalysis()));
    }
    private static JSONObject metric(CoverageMetric metric) {
        return new JSONObject().put("covered", metric.getCovered()).put("missed", metric.getMissed()).put("total", metric.getTotal())
                .put("applicable", metric.isApplicable()).put("rate", metric.isApplicable() ? finite(metric.getRate()) : JSONObject.NULL);
    }
    private static JSONObject execution(TestExecutionSummary summary) {
        var tests = new JSONArray(); var diagnostics = new JSONArray();
        for (var test : summary.getTestCases()) tests.put(new JSONObject().put("testId", test.getTestId())
                .put("successful", test.isSuccessful()).put("skipped", test.isSkipped()));
        for (var diagnostic : summary.getDiagnostics()) diagnostics.put(new JSONObject()
                .put("testId", diagnostic.getTestId()).put("category", diagnostic.getCategory())
                .put("exceptionType", diagnostic.getExceptionType()).put("message", diagnostic.getMessage())
                .put("failureDetails", diagnostic.getFailureDetails()).put("phase", diagnostic.getFailurePhase().name())
                .put("line", diagnostic.getSourceLine()).put("snippet", diagnostic.getSourceSnippet())
                .put("expected", diagnostic.getExpectedValue()).put("actual", diagnostic.getActualValue())
                .put("expectedException", diagnostic.getExpectedExceptionType()).put("actualException", diagnostic.getActualExceptionType())
                .put("rootCauseType", diagnostic.getRootCauseType()).put("rootCauseMessage", diagnostic.getRootCauseMessage())
                .put("testFrame", diagnostic.getTestFrame()).put("productionFrame", diagnostic.getProductionFrame())
                .put("rootCauseFrame", diagnostic.getRootCauseFrame()).put("suggestion", diagnostic.getSuggestion())
                .put("causeChain", diagnostic.getCauseChain()).put("evidenceArchivePath", diagnostic.getEvidenceArchivePath()));
        return new JSONObject().put("found", summary.getFound()).put("passed", summary.getSucceeded())
                .put("failed", summary.getFailed()).put("skipped", summary.getSkipped()).put("timedOut", summary.isTimedOut())
                .put("exitCode", summary.getExitCode()).put("fullySuccessful", summary.isFullySuccessful())
                .put("evidenceArchivePath", summary.getEvidenceArchivePath()).put("evidenceArchiveError", summary.getEvidenceArchiveError())
                .put("evidenceFailures", summary.getEvidenceFailures()).put("testCases", tests).put("failures", diagnostics);
    }
    private static Object evidence(CandidateEvidence evidence) {
        if (evidence == null) return JSONObject.NULL;
        return new JSONObject().put("codeHash", evidence.identity().codeHash()).put("sourceHash", evidence.identity().sourceHash())
                .put("environmentHash", evidence.identity().environmentHash()).put("projectRootsRevision", evidence.projectRootsRevision());
    }
    private static Object oracle(OracleAssessment assessment) {
        if (assessment == null) return JSONObject.NULL;
        return new JSONObject().put("disposition", assessment.getDisposition().name()).put("decision", assessment.getDecision().name())
                .put("authority", assessment.getAuthority().name()).put("authorityRef", assessment.getAuthorityRef())
                .put("rootCauseCategory", assessment.getRootCauseCategory()).put("evidence", assessment.getEvidence());
    }
    private static JSONObject sourceBug(SourceBugAnalysis analysis) {
        return new JSONObject().put("attempted", analysis.isAttempted()).put("available", analysis.isAvailable())
                .put("summary", analysis.getSummary()).put("confidence", analysis.getConfidence()).put("evidence", analysis.getEvidence())
                .put("hypotheses", analysis.getHypotheses()).put("recommendedChecks", analysis.getRecommendedChecks()).put("error", analysis.getError());
    }
    private static Object finite(Double value) { return value == null || !Double.isFinite(value) ? JSONObject.NULL : value; }
    private static List<String> strategies(com.casc.unittestagent.model.TestStrategySelection selection) {
        return selection.strategies().stream().sorted().map(Enum::name).toList();
    }
    private static String markdown(JSONObject report) {
        var result = new StringBuilder("# 批次报告\n\n");
        var items = report.getJSONArray("items");
        var groups = new LinkedHashMap<ReportClass, List<JSONObject>>();
        for (int i = 0; i < items.length(); i++) {
            var item = items.getJSONObject(i);
            String signature = item.getString("methodSignature");
            int separator = signature.indexOf('#');
            String source = item.getString("sourcePath");
            String className = separator >= 0 ? signature.substring(0, separator)
                    : source.substring(Math.max(source.lastIndexOf('/'), source.lastIndexOf('\\')) + 1).replaceFirst("\\.java$", "");
            groups.computeIfAbsent(new ReportClass(source, className), key -> new ArrayList<>()).add(item);
        }
        String status = switch (BatchStatus.valueOf(report.getString("status"))) {
            case READY -> "待开始";
            case RUNNING -> "运行中";
            case PAUSING -> "正在暂停";
            case AWAITING_REVIEW -> "等待人工复核";
            case COMPLETED -> "已完成";
            case CANCELLED -> "已取消";
            case CLOSED -> "已关闭";
        };
        result.append("**").append(status).append("** · 已处理 ").append(report.getInt("completedCount")).append('/')
                .append(items.length()).append(" 个方法 · 运行中 ").append(report.getInt("activeCount"))
                .append(" · 排队 ").append(report.getInt("queuedCount")).append("\n\n");
        var counts = report.getJSONObject("itemStatusCounts");
        var results = new ArrayList<String>();
        for (var state : BatchItemStatus.values()) {
            int count = counts.optInt(state.name());
            if (count > 0) results.add(state.label() + " " + count);
        }
        if (!results.isEmpty()) result.append(String.join(" · ", results)).append("\n\n");
        if (!report.getString("pauseReason").isBlank())
            result.append("**暂停原因** ").append(cell(report.getString("pauseReason"))).append("\n\n");
        if (!report.getString("guidance").isBlank())
            result.append("**当前指导** ").append(cell(report.getString("guidance"))).append("\n\n");
        result.append("覆盖率列中，— 表示无可用结果，不适用表示没有可测分支。\n\n");
        var draftLinks = new ArrayList<String>();
        groups.forEach((group, methods) -> appendMethods(result, group, methods, draftLinks));

        long revision = report.getLong("revision");
        result.append("## 归档与验证\n\n")
                .append("会话 `").append(report.getString("sessionId")).append("` · 波次 ").append(report.getInt("wave"))
                .append(" · 并发 ").append(report.getInt("concurrency")).append(" · 每波 ").append(report.getInt("waveSize"))
                .append(" · [检查点 ").append(revision).append("](checkpoints/revision-").append(revision).append(".json)\n\n")
                .append("完整方法签名、JUnit 执行记录、失败诊断和覆盖缺口见 [report.json](report.json)。\n\n")
                .append("编译通过不代表 JUnit 已运行。写入项目需要验证最终合并的测试文件。")
                .append(LIMITS).append("\n\n");
        for (int i = 0; i < draftLinks.size(); i++)
            result.append("[draft-").append(i + 1).append("]: ").append(draftLinks.get(i)).append('\n');
        return result.toString();
    }

    private static void appendMethods(StringBuilder result, ReportClass group, List<JSONObject> methods, List<String> draftLinks) {
        result.append("## ").append(cell(group.name().substring(group.name().lastIndexOf('.') + 1))).append("\n\n")
                .append(cell(group.sourcePath())).append("\n\n")
                .append("| 方法 | 结果 | 行覆盖 | 分支覆盖 | 草稿 |\n|---|---|---:|---:|---|\n");
        var totals = new HashMap<String, Integer>();
        var seen = new HashMap<String, Integer>();
        var details = new ArrayList<String>();
        for (var item : methods) totals.merge(abbreviate(methodName(item), 32), 1, Integer::sum);
        for (var item : methods) {
            String name = methodName(item);
            String shortName = abbreviate(name, 32);
            boolean repeated = totals.get(shortName) > 1;
            String label = cell(shortName + (repeated ? "（" + seen.merge(shortName, 1, Integer::sum) + "）" : ""));
            var status = BatchItemStatus.valueOf(item.getString("status"));
            String draft = "—";
            if (item.has("draftPath")) {
                draftLinks.add(item.getString("draftPath"));
                draft = "[查看][draft-" + draftLinks.size() + "]";
            }
            result.append("| ").append(label).append(" | ").append(status.label())
                    .append(" | ").append(percent(item, "lineCoverage", "—"))
                    .append(" | ").append(percent(item, "branchCoverage", item.getBoolean("coverageVerified") ? "不适用" : "—"))
                    .append(" | ").append(draft).append(" |\n");
            if (repeated || !name.equals(shortName))
                details.add("- " + label + " · " + cell(item.getString("methodSignature")));
            if (status == BatchItemStatus.BELOW_TARGET || status == BatchItemStatus.NEEDS_REVIEW
                    || status == BatchItemStatus.FAILED || status == BatchItemStatus.STALE) {
                String message = item.optString("evidenceMessage");
                if (status == BatchItemStatus.STALE || message.isBlank()) message = item.getString("message");
                if (!message.isBlank()) details.add("- **" + label + "** · " + cell(abbreviate(message.replaceAll("\\s+", " ").strip(), 160)));
            }
        }
        result.append('\n');
        if (!details.isEmpty()) result.append(String.join("\n", details)).append("\n\n");
    }

    private static String methodName(JSONObject item) {
        String signature = item.getString("methodSignature");
        String method = signature.substring(signature.indexOf('#') + 1);
        int parameters = method.indexOf('(');
        return parameters < 0 ? method : method.substring(0, parameters);
    }

    private static String abbreviate(String value, int limit) {
        if (value.codePointCount(0, value.length()) <= limit) return value;
        return value.substring(0, value.offsetByCodePoints(0, limit - 1)) + "…";
    }

    private static String percent(JSONObject item, String key, String unavailable) {
        return item.isNull(key) ? unavailable : String.format(Locale.ROOT, "%.1f%%", item.getDouble(key) * 100);
    }
    private static String cell(String value) {
        return text(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\\", "&#92;").replace("|", "&#124;").replace("`", "&#96;").replace("*", "&#42;")
                .replace("_", "&#95;").replace("[", "&#91;").replace("]", "&#93;").replace("\r", "").replace("\n", "<br>");
    }
    private record ReportClass(String sourcePath, String name) { }
    private static String text(String value) { return value == null ? "" : value; }

    private static void createSafeDirectories(Path root, Path directory) throws IOException {
        Path current = root;
        for (Path part : root.relativize(directory)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IOException("批量草稿目录不能是符号链接。");
            Files.createDirectories(current);
        }
    }
    private static void atomicWrite(Path target, String value) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".unitmind-archive-", ".tmp");
        try {
            Files.writeString(temporary, value, StandardCharsets.UTF_8);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unavailable) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    private static void immutableWrite(Path target, String value) throws IOException {
        if (Files.exists(target)) {
            if (Files.isSymbolicLink(target) || !Files.readString(target, StandardCharsets.UTF_8).equals(value))
                throw new IOException("历史检查点或草稿内容不一致，未覆盖原有证据。");
            return;
        }
        atomicWrite(target, value);
    }
    private record Draft(Path relative, String code) { }
    private record ArchivedItem(JSONObject row, List<Draft> drafts) { }
    private record CachedItem(BatchItemSnapshot item, Supplier<GenerationResult> result, ArchivedItem rendered) { }
}
