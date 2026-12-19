package com.casc.unittestagent.evaluation;

import com.casc.unittestagent.generator.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.json.*;
import junit.framework.TestCase;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Opt-in evaluation: frozen source inputs, observed failures, repeated execution, independent controls. */
public class TargetedRepairEvaluationTest extends TestCase {
    private static final Set<String> FAMILIES = TargetedRepairCatalog.supportedRules();

    public void testRepairCorpus() throws Exception {
        var manifestPath = Path.of(System.getProperty("unitmind.repair.manifest")).toAbsolutePath().normalize();
        var manifest = new JSONObject(Files.readString(manifestPath));
        assertEquals(1, manifest.getInt("schemaVersion"));
        int repetitions = Integer.parseInt(System.getProperty("unitmind.repair.repetitions", "3"));
        assertTrue("重复次数须为 1–10", repetitions >= 1 && repetitions <= 10);
        String familyFilter = System.getProperty("unitmind.repair.family", "");
        assertTrue("未知错误类别", familyFilter.isBlank() || FAMILIES.contains(familyFilter));
        var root = Path.of(System.getProperty("unitmind.repair.reports"));
        var run = Files.createDirectories(root.resolve("run-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8)));
        var observations = new JSONArray(); var results = new JSONArray(); var failures = new ArrayList<String>();
        var corpusFingerprint = new StringBuilder(Files.readString(manifestPath)); var ids = new HashSet<String>();
        var cases = manifest.getJSONArray("cases");
        var selected = new ArrayList<JSONObject>();
        for (int i = 0; i < cases.length(); i++) {
            var item = cases.getJSONObject(i); String id = item.getString("id"), family = item.getString("family");
            assertTrue("重复或非法 case id", id.matches("[a-z0-9-]+") && ids.add(id)); assertTrue(FAMILIES.contains(family));
            var path = manifestPath.getParent().resolve(item.getString("source")).normalize();
            assertTrue("源文件必须位于语料目录", path.startsWith(manifestPath.getParent()));
            String code = Files.readString(path); corpusFingerprint.append(id).append(code);
            if (familyFilter.isBlank() || familyFilter.equals(family)) selected.add(item);
        }
        assertFalse("没有可评测样本", selected.isEmpty());
        for (String family : FAMILIES) {
            if (!familyFilter.isBlank() && !familyFilter.equals(family)) continue;
            for (String expectation : List.of("REPAIR", "PRESERVE"))
                assertTrue(family + " 必须包含正例和阴性对照", selected.stream().anyMatch(item ->
                        family.equals(item.getString("family")) && expectation.equals(item.getString("expectation"))));
        }
        var metadata = new JSONObject().put("mode", "DETERMINISTIC_RULES").put("startedAt", Instant.now().toString())
                .put("dataset", manifest.getString("datasetVersion")).put("corpusHash", CodeFingerprint.sha256(corpusFingerprint.toString()))
                .put("javaVersion", System.getProperty("java.version")).put("repetitions", repetitions)
                .put("compilerHome", System.getProperty("unitmind.test.compilerJavaHome")).put("sourceRelease", 17)
                .put("libraries", FixtureExecutor.libraryFiles().stream().map(path -> Path.of(path).getFileName().toString()).toList())
                .put("repairCodeHash", repairCodeHash()).put("familyFilter", familyFilter)
                .put("scope", "固定回归语料；重复执行不是新增独立样本；不代表未知项目或大模型修复可靠性");
        String activeCase = "";
        try {
        for (var item : selected) {
            String id = item.getString("id"), family = item.getString("family");
            activeCase = id;
            String code = Files.readString(manifestPath.getParent().resolve(item.getString("source")));
            boolean positive = item.getString("expectation").equals("REPAIR");
            assertTrue(Set.of("REPAIR", "PRESERVE").contains(item.getString("expectation")));
            var directory = run.resolve(id); boolean success = true, detected = true, preserved = true, regression = false;
            var baseline = FixtureExecutor.run(code, directory.resolve("before"));
            assertTrue("反例必须原本可运行：" + id + " " + baseline.evidence(), positive || baseline.green());
            assertTrue("正例必须有真实失败基线：" + id, !positive || !baseline.green());
            assertTrue("正例失败类型不符合语料定义：" + id + baseline.evidence(), !positive || baseline.evidence().contains(item.getString("baselineEvidence")));
            int expectedTests = testInventory(code).size(); assertTrue(expectedTests > 0);
            for (int repeat = 1; repeat <= repetitions; repeat++) {
                var repaired = TargetedRepairCatalog.repair(code, true);
                var after = FixtureExecutor.run(repaired.code(), directory.resolve("after-" + repeat));
                boolean invariant = oracleSignature(code).equals(oracleSignature(repaired.code())) && testInventory(code).equals(testInventory(repaired.code()));
                boolean passed = after.green() && after.found() == expectedTests && invariant;
                success &= passed; detected &= repaired.rules().contains(family);
                preserved &= !repaired.changed() && repaired.code().equals(code);
                regression |= !invariant || baseline.outcomes().entrySet().stream().anyMatch(entry ->
                        "PASS".equals(entry.getValue()) && !"PASS".equals(after.outcomes().get(entry.getKey())));
                observations.put(new JSONObject().put("case", id).put("repeat", repeat).put("family", family)
                        .put("rules", repaired.rules()).put("before", execution(baseline)).put("after", execution(after))
                        .put("oraclePreserved", invariant).put("evidenceDirectory", directory.toAbsolutePath().toString()));
                Files.writeString(run.resolve("attempts.json"), observations.toString(2));
            }
            var result = new JSONObject().put("id", id).put("family", family).put("positive", positive)
                    .put("sourceHash", CodeFingerprint.sha256(code)).put("sourceKind", item.getString("sourceKind"))
                    .put("success", success).put("detected", detected).put("preserved", preserved).put("regression", regression);
            results.put(result);
            if (positive ? !success || !detected : !preserved || regression) failures.add(id);
        }
        } catch (Exception | AssertionError failure) {
            var incomplete = new JSONObject().put("metadata", metadata).put("cases", results).put("attempts", observations)
                    .put("families", summarize(results)).put("passed", false).put("status", "INCOMPLETE")
                    .put("error", activeCase + ": " + failure).put("runDirectory", run.toAbsolutePath().toString());
            writeReport(root, run, incomplete);
            throw failure;
        }
        var report = new JSONObject().put("metadata", metadata).put("cases", results).put("attempts", observations)
                .put("families", summarize(results)).put("passed", failures.isEmpty()).put("status", "COMPLETE")
                .put("runDirectory", run.toAbsolutePath().toString());
        writeReport(root, run, report);
        assertTrue("专项修复验收失败：" + failures + "；报告：" + root.resolve("latest.md"), failures.isEmpty());
    }

    private static void writeReport(Path root, Path run, JSONObject report) throws Exception {
        Files.writeString(run.resolve("report.json"), report.toString(2));
        Files.writeString(root.resolve("latest.json"), report.toString(2));
        Files.writeString(root.resolve("latest.md"), markdown(report));
    }
    private static String repairCodeHash() throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        for (var type : List.of(TargetedRepairCatalog.class, TestCodeNormalizationPipeline.class,
                com.casc.unittestagent.coverage.ReflectiveAssertionNormalizer.class)) {
            try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                if (input == null) throw new IllegalStateException("无法定位修复器字节码：" + type.getName());
                digest.update(input.readAllBytes());
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static JSONObject execution(FixtureExecutor.Execution e) {
        return new JSONObject().put("compiled", e.compiled()).put("found", e.found()).put("passed", e.passed())
                .put("failed", e.failed()).put("skipped", e.skipped()).put("millis", e.millis()).put("outcomes", e.outcomes());
    }
    private static List<String> testInventory(String code) {
        return StaticJavaParser.parse(code).findAll(com.github.javaparser.ast.body.MethodDeclaration.class).stream()
                .filter(m -> m.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("Test")))
                .map(m -> m.getSignature().asString()).sorted().toList();
    }
    private static List<String> oracleSignature(String code) {
        // Framework normalization is applied symmetrically; assertion values and verification modes remain evidence.
        var unit = StaticJavaParser.parse(TestCodeNormalizationPipeline.normalize(code).code());
        var result = new ArrayList<String>();
        for (var call : unit.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (name.equals("assertThrows") || name.equals("assertThrowsExactly")) result.add(name + ":" + call.getArgument(0));
            else if (name.startsWith("assert") || name.startsWith("assume") || name.startsWith("verify") || name.equals("invoke")) result.add(call.toString());
        }
        Collections.sort(result); return result;
    }
    private static JSONArray summarize(JSONArray cases) {
        var rows = new JSONArray();
        for (String family : new TreeSet<>(FAMILIES)) {
            int positive = 0, success = 0, detected = 0, controls = 0, falseChanges = 0, regressions = 0;
            for (int i = 0; i < cases.length(); i++) {
                var c = cases.getJSONObject(i); if (!family.equals(c.getString("family"))) continue;
                if (c.getBoolean("positive")) { positive++; if (c.getBoolean("success")) success++; if (c.getBoolean("detected")) detected++; }
                else { controls++; if (!c.getBoolean("preserved")) falseChanges++; }
                if (c.getBoolean("regression")) regressions++;
            }
            if (positive + controls == 0) continue;
            rows.put(new JSONObject().put("family", family).put("positiveCases", positive).put("successCases", success)
                    .put("detectedCases", detected).put("negativeControls", controls).put("falseChanges", falseChanges).put("regressions", regressions)
                    .put("success95", interval(success, positive)).put("falseChange95", interval(falseChanges, controls)));
        }
        return rows;
    }
    private static Object interval(int count, int n) {
        if (n == 0) return JSONObject.NULL;
        double z = 1.959963984540054, p = (double)count / n, d = 1 + z*z/n;
        double center = (p + z*z/(2*n))/d, half = z*Math.sqrt(p*(1-p)/n + z*z/(4.0*n*n))/d;
        return new JSONObject().put("low", Math.max(0, center-half)).put("high", Math.min(1, center+half)).put("n", n);
    }
    private static String markdown(JSONObject report) {
        var text = new StringBuilder("# 特定错误修复评测\n\n固定回归语料，确定性规则；重复次数不计入独立样本量。\n\n")
                .append("语料指纹：`").append(report.getJSONObject("metadata").getString("corpusHash")).append("`\n\n")
                .append("每例重复：").append(report.getJSONObject("metadata").getInt("repetitions")).append(" 轮。运行状态：")
                .append(report.optString("status", "COMPLETE")).append("。\n\n")
                .append("证据目录：`").append(report.getString("runDirectory")).append("`\n\n")
                .append("| 错误类型 | 正例 | 成功 | 规则识别 | 阴性对照 | 误改 | 回归/断言破坏 | 成功率 95% 区间 |\n|---|---:|---:|---:|---:|---:|---:|---|\n");
        var rows = report.getJSONArray("families");
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i); var ci = row.optJSONObject("success95");
            text.append('|').append(row.getString("family"));
            for (String key : List.of("positiveCases", "successCases", "detectedCases", "negativeControls", "falseChanges", "regressions")) text.append('|').append(row.getInt(key));
            text.append('|').append(ci == null ? "N/A" : String.format(Locale.ROOT, "%.1f%%–%.1f%%", ci.getDouble("low")*100, ci.getDouble("high")*100)).append("|\n");
        }
        if (report.has("error")) text.append("\n运行中断：").append(report.getString("error")).append("\n");
        return text.append("\n验收：").append(report.getBoolean("passed") ? "通过" : "未通过")
                .append("。编译诊断、JUnit XML、前后代码与进程日志按 case/repeat 保留在运行目录。\n\n该结果只支持当前语料和库版本上的能力，不能证明未知项目、任意错误或大模型修复的普适可靠性。\n").toString();
    }
}
