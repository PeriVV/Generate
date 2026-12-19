package com.casc.unittestagent.llm;

import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.util.CodeFingerprint;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.regex.Pattern;

/** Only exact file text may establish a line mapping; pretty-printed method bodies cannot. */
final class FailureReviewSourceContext {
    private static final Pattern FRAME = Pattern.compile("([\\w.$/]+)\\.[^\\s(]+\\(([^():]+):(\\d+)\\)");
    private final String[] sourceLines, testLines;
    private final String sourceOwner, testOwner;
    private final MethodModel method;

    FailureReviewSourceContext(GenerationResult result, String code, String sourceHash, String sourceText) {
        code = code == null ? "" : code; sourceText = sourceText == null ? "" : sourceText;
        method = result.getMethodModel();
        sourceOwner = method == null ? "" : owner(method.getPackageName(), method.getClassName());
        boolean sourceMatches = method != null && !method.getAnalyzedSourceHash().isBlank()
                && method.getAnalyzedSourceHash().equals(sourceHash) && sourceHash.equals(CodeFingerprint.sha256(sourceText));
        sourceLines = sourceMatches ? sourceText.split("\\R", -1) : new String[0];
        var file = result.getGeneratedTestFile();
        testOwner = file == null ? "" : owner(file.getPackageName(), file.getClassName());
        String codeHash = CodeFingerprint.sha256(code);
        boolean testMatches = codeHash.equals(result.getRuntimeValidationReport().getCodeHash())
                || codeHash.equals(result.getValidationResult().getCodeHash());
        testLines = testMatches ? code.split("\\R", -1) : new String[0];
    }

    JSONObject productionFrame(String frame) { return frame(frame, sourceOwner, sourceLines, 2, 2, 1800); }
    JSONObject testFrame(String frame) { return frame(frame, testOwner, testLines, 12, 1, 2200); }

    JSONObject targetMethod() {
        if (sourceLines.length == 0 || method.getSourceStartLine() <= 0 || method.getSourceEndLine() < method.getSourceStartLine())
            return unavailable("未提供与源码指纹匹配的方法位置");
        int start = method.getSourceStartLine(), end = method.getSourceEndLine();
        if (end > sourceLines.length) return unavailable("方法位置超出当前源码范围");
        var result = new JSONObject().put("available", true).put("owner", sourceOwner)
                .put("firstLine", start).put("lastLine", end).put("sourceHashVerified", true);
        // Include nearby declarations/constructors as actual file context, never as inferred initialization claims.
        var preceding = new JSONArray(); int precedingBudget = 2200;
        for (int line = Math.max(1, start - 32); line < start && precedingBudget > 0; line++) {
            String text = sourceLines[line - 1]; int limit = Math.min(250, precedingBudget);
            preceding.put(new JSONObject().put("line", line).put("text", clip(text, limit)).put("truncated", text.length() > limit));
            precedingBudget -= Math.min(text.length(), limit);
        }
        result.put("precedingFileLines", preceding);
        var lines = new JSONArray(); int budget = 3500;
        // A small method is complete. For a long one, retain its entry and return paths with real line numbers.
        for (int line = start; line <= end && budget > 0; line++) {
            if (end - start >= 24 && line >= start + 12 && line < end - 11) continue;
            String text = sourceLines[line - 1]; int limit = Math.min(350, budget);
            lines.put(new JSONObject().put("line", line).put("text", clip(text, limit))
                    .put("truncated", text.length() > limit)); budget -= Math.min(text.length(), limit);
        }
        return result.put("lines", lines).put("partial", lines.length() < end - start + 1);
    }

    JSONObject testFixture() {
        if (testLines.length == 0 || testOwner.isBlank()) return unavailable("未提供指纹匹配的测试准备源码");
        String name = testOwner.substring(testOwner.lastIndexOf('.') + 1);
        var declaration = Pattern.compile("\\bclass\\s+" + Pattern.quote(name) + "\\b");
        int start = -1;
        for (int i = 0; i < testLines.length; i++) if (declaration.matcher(testLines[i]).find()) { start = i; break; }
        if (start < 0) return unavailable("未找到匹配的测试类声明");
        var lines = new JSONArray(); int budget = 2600;
        for (int index = start; index < Math.min(testLines.length, start + 70) && budget > 0; index++) {
            String text = testLines[index];
            if (text.strip().matches("@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\\b.*")) break;
            int limit = Math.min(300, budget);
            lines.put(new JSONObject().put("line", index + 1).put("text", clip(text, limit)).put("truncated", text.length() > limit));
            budget -= Math.min(text.length(), limit);
        }
        return new JSONObject().put("available", true).put("sourceHashVerified", true).put("lines", lines)
                .put("note", "测试类头部、共享准备和辅助类型的有限片段；辅助方法是否执行仍须结合当前测试调用判断。");
    }

    private static JSONObject frame(String value, String owner, String[] lines, int before, int after, int budget) {
        var match = FRAME.matcher(value == null ? "" : value);
        if (!match.find()) return unavailable("未提供可定位的栈帧");
        String actualOwner = match.group(1); actualOwner = actualOwner.substring(actualOwner.lastIndexOf('/') + 1);
        if (owner.isBlank() || !topLevel(actualOwner).equals(topLevel(owner)) || lines.length == 0)
            return unavailable("当前文件或指纹与该栈帧不匹配，请先打开栈帧核对实际语句");
        int line;
        try { line = Integer.parseInt(match.group(3)); } catch (NumberFormatException invalid) { return unavailable("栈帧行号无效"); }
        if (line <= 0 || line > lines.length) return unavailable("栈帧行号超出当前文件范围");
        String statement = lines[line - 1];
        var result = new JSONObject().put("available", true).put("file", match.group(2)).put("line", line)
                .put("owner", actualOwner).put("sourceHashVerified", true).put("statement", clip(statement, 650))
                .put("statementTruncated", statement.length() > 650);
        var context = new JSONArray();
        for (int n = Math.max(1, line - before); n <= Math.min(lines.length, line + after) && budget > 0; n++) {
            int limit = Math.min(300, budget); String text = lines[n - 1];
            context.put(new JSONObject().put("line", n).put("text", clip(text, limit)).put("truncated", text.length() > limit));
            budget -= Math.min(text.length(), limit);
        }
        return result.put("context", context);
    }

    private static JSONObject unavailable(String reason) { return new JSONObject().put("available", false).put("reason", reason); }
    private static String owner(String packageName, String className) {
        if (className == null || className.isBlank()) return "";
        return className.contains(".") || packageName == null || packageName.isBlank() ? className : packageName + "." + className;
    }
    private static String topLevel(String owner) { return owner.split("\\$", 2)[0]; }
    private static String clip(String text, int limit) { return text.substring(0, Math.min(text.length(), limit)); }
}
