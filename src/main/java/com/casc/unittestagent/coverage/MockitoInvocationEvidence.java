package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.RuntimeDiagnostic;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Mockito's "-> at" entries describe calls and stubs, not the stack of the failing test. */
final class MockitoInvocationEvidence {
    private static final Pattern CALL = Pattern.compile(
            "^(?:\\d+\\.\\s*)?([\\p{L}\\p{N}_$.]{1,120}\\.[\\p{L}\\p{N}_$]{1,80})\\(");
    private static final Pattern LOCATION = Pattern.compile(
            "^->\\s+at\\s+[^\\s(]+\\(([\\p{L}\\p{N}_$.-]{1,100}\\.java:\\d{1,8})\\)$");
    private static final Pattern POSITION = Pattern.compile("positions? (\\[[0-9, ]{1,40}\\])");

    private MockitoInvocationEvidence() { }

    static String describe(RuntimeDiagnostic diagnostic) {
        String details = diagnostic.getFailureDetails();
        // The XML message attribute may have lost line breaks. Prefer the complete failure body.
        String text = details.contains("-> at ") ? details : diagnostic.getMessage();
        List<String> calls = null;
        String pending = "";
        String positions = "";
        boolean zero = false;
        var wanted = new ArrayList<String>();
        var actual = new ArrayList<String>();
        var stubs = new ArrayList<String>();
        for (String raw : text.substring(0, Math.min(16_384, text.length())).lines().limit(160).toList()) {
            var line = raw.strip();
            if (line.startsWith("at ") || line.startsWith("Suppressed:") || line.startsWith("Typically,")) break;
            if (line.endsWith("Argument(s) are different! Wanted:") || line.endsWith("Wanted but not invoked:")) {
                calls = wanted;
            } else if (line.startsWith("Actual invocation") || line.startsWith("- this invocation of '")
                    || line.startsWith("However, there ") && line.endsWith(" with this mock:")) {
                calls = actual;
                var position = POSITION.matcher(line);
                if (position.find()) positions = position.group(1);
            } else if (line.equals("- has following stubbing(s) with different arguments:")) {
                calls = stubs;
            } else if (line.equals("Actually, there were zero interactions with this mock.")) {
                zero = true;
            } else {
                // A matcher such as eq("id") can be printed as null by Mockito. Never infer actual
                // argument values from stub diagnostics or copy arbitrary object text into guidance.
                if (calls == null) continue;
                var location = LOCATION.matcher(line);
                if (location.matches()) {
                    if (!pending.isEmpty() && calls.size() < 3) calls.add(pending + "（" + location.group(1) + "）");
                    pending = "";
                } else if (pending.isEmpty()) {
                    var call = CALL.matcher(line);
                    if (call.find()) pending = call.group(1);
                }
                continue;
            }
            pending = "";
        }
        var result = new StringBuilder();
        if (!positions.isBlank()) result.append("Mockito 报告参数位置 ").append(positions).append(" 不同（从 0 计）。");
        if (!wanted.isEmpty()) result.append("期望调用 ").append(wanted.get(0)).append("。");
        if (!actual.isEmpty()) result.append("实际调用 ").append(String.join("、", actual)).append("。");
        if (!stubs.isEmpty()) result.append("待核对的 stub ").append(String.join("、", stubs)).append("。");
        if (zero && actual.isEmpty() && "MOCKITO_WANTED_BUT_NOT_INVOKED".equals(diagnostic.getCategory())) {
            diagnostic.setActualInvocationCount(0);
            result.append("此 mock 没有任何交互。先确认被测对象使用了同一实例，再检查提前返回的条件。");
        }
        return result.toString();
    }
}
