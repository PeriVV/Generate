package com.casc.unittestagent.llm;

import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;
import org.json.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.*;

public class FailureReviewTransportTest extends TestCase {
    public void testMalformedAnswerFallsBackToLabeledFactsWithoutAnExtraRequest() throws Exception {
        var calls = new AtomicInteger(); var observed = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            calls.incrementAndGet();
            byte[] body = new JSONObject().put("choices", new JSONArray().put(new JSONObject().put("finish_reason", "stop")
                    .put("message", new JSONObject().put("content", "{\"summary\":\"password=fixture-secret-key\",\"notes\":\"missing required fields\"}"))))
                    .toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        }); server.start();
        try {
            var config = new LlmConfig(); config.setEnabled(true); config.setApiKey("fixture-secret-key"); config.setModel("fixture"); config.setStreaming(false);
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var client = new OpenAiCompatibleLlmClient(config) {
                @Override protected void observeFailureReviewResponse(String response) { observed.set(response); }
            };
            var result = new com.casc.unittestagent.model.GenerationResult();
            result.getRuntimeValidationReport().setStatus(com.casc.unittestagent.model.ClassJUnitStatus.NEEDS_REVIEW);
            var diagnostic = new com.casc.unittestagent.model.RuntimeDiagnostic(); diagnostic.setMessage("expected 3 but was 0; api_key=fixture-secret-key");
            result.getRuntimeValidationReport().getFinalExecution().getDiagnostics().add(diagnostic);
            var answer = client.explainFailure(FailureReviewRequest.capture(result, "code", "source"));
            assertEquals(1, calls.get()); assertTrue(answer.factsOnly()); assertTrue(answer.summary().contains("expected 3 but was 0"));
            assertFalse(answer.displayText().contains("fixture-secret-key")); assertFalse(observed.get().contains("fixture-secret-key"));
            assertTrue(observed.get().contains("missing required fields"));
            assertEquals(com.casc.unittestagent.model.ClassJUnitStatus.NEEDS_REVIEW, result.getRuntimeValidationReport().getStatus());
        } finally { server.stop(0); }
    }

    public void testOneReadOnlyRequestUsesCurrentModelAndRedactsCredentials() throws Exception {
        var calls = new AtomicInteger(); var received = new AtomicReference<JSONObject>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            calls.incrementAndGet(); received.set(new JSONObject(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            var content = new JSONObject().put("summary", "期望 3，实际 0").put("possibleCause", "测试准备可能没有命中查询条件")
                    .put("nextStep", "检查角色输入；api_key=fixture-secret-key");
            byte[] response = new JSONObject().put("choices", new JSONArray().put(new JSONObject().put("finish_reason", "stop")
                    .put("message", new JSONObject().put("content", content.toString())))).toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        }); server.start();
        try {
            var config = new LlmConfig(); config.setEnabled(true); config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setApiKey("fixture-secret-key"); config.setModel("review-fixture"); config.setStreaming(false); config.setMaxTokens(16000);
            var result = new OpenAiCompatibleLlmClient(config).explainFailure(new FailureReviewRequest("key", "failure password=secret api_key=fixture-secret-key"));
            assertEquals(1, calls.get()); assertEquals("review-fixture", received.get().getString("model"));
            assertTrue(received.get().getInt("max_tokens") <= 4000);
            String messages = received.get().getJSONArray("messages").toString();
            assertFalse(messages.contains("fixture-secret-key")); assertFalse(messages.contains("password=secret"));
            assertTrue(messages.contains("不得返回代码")); assertFalse(result.displayText().contains("fixture-secret-key"));
        } finally { server.stop(0); }
    }
}
