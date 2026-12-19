package com.casc.unittestagent.llm;

import org.json.JSONObject;
import java.util.Set;

/** Display-only interpretation. It carries no code, execution status or write permission. */
public record FailureReviewExplanation(String summary, String possibleCause, String nextStep, boolean factsOnly) {
    public FailureReviewExplanation(String summary, String possibleCause, String nextStep) { this(summary, possibleCause, nextStep, false); }
    public FailureReviewExplanation {
        summary = checked(summary); possibleCause = checked(possibleCause); nextStep = checked(nextStep);
    }
    public static FailureReviewExplanation parse(String response) {
        if (response == null || response.length() > 6000) throw new LlmResponseFormatException("报错解读未返回简短结果。");
        String text = response.strip();
        if (text.startsWith("```json") && text.endsWith("```")) text = text.substring(7, text.length() - 3).strip();
        else if (text.startsWith("```") && text.endsWith("```")) text = text.substring(3, text.length() - 3).strip();
        try {
            var json = new JSONObject(text);
            if (json.keySet().stream().map(key -> key.replaceAll("[_-]", "").toLowerCase(java.util.Locale.ROOT))
                    .anyMatch(Set.of("testcode", "code", "patch", "validationstatus", "writeallowed", "canwrite", "status")::contains))
                throw new LlmResponseFormatException("报错解读包含不支持的内容。");
            // Only the three display fields are read. Harmless extra metadata cannot affect code or execution proof.
            return new FailureReviewExplanation(field(json, "summary", "failureSummary"),
                    field(json, "possibleCause", "possible_cause"), field(json, "nextStep", "next_step"));
        } catch (org.json.JSONException invalid) { throw new LlmResponseFormatException("报错解读格式不完整。"); }
    }
    private static String field(JSONObject json, String key, String alias) {
        return json.getString(json.has(key) ? key : alias);
    }
    private static String checked(String value) {
        if (value == null || value.isBlank() || value.length() > 400 || value.contains("```"))
            throw new LlmResponseFormatException("报错解读需要简短、完整的文字结论。");
        return value.strip();
    }
    public String displayText() { return "失败表现：" + summary + "\n可能原因：" + possibleCause + "\n先检查：" + nextStep; }
}
