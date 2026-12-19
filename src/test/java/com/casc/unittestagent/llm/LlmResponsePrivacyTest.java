package com.casc.unittestagent.llm;

import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;
import org.json.JSONObject;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** The normal generation path and its full logged exception chain must also redact gateway echoes. */
public class LlmResponsePrivacyTest extends TestCase {
    private static final String SECRET = "fixture-private-credential-123456789";

    public void testHttpFailureCauseDoesNotRetainCredentials() throws Exception {
        assertSafeFailure(503, "application/json", new JSONObject().put("error", "echo " + SECRET).toString(),
                "LLM-UPSTREAM_FAILURE");
    }

    public void testInterruptedErrorBodyPreservesHttpStatusAndRedactedDetail() throws Exception {
        assertSafeFailure(503, "text/plain", "temporarily unavailable " + SECRET, "LLM-UPSTREAM_FAILURE", true);
    }

    public void testStreamErrorDoesNotLeakCredentialsAndIsBounded() throws Exception {
        String error = new JSONObject().put("error", new JSONObject().put("message", "echo " + SECRET
                + " gateway rejected " + "detail ".repeat(1000))).toString();
        assertSafeFailure(200, "text/event-stream", "data: " + error + "\n\n", "LLM stream error:");
    }

    public void testMalformedSuccessResponseDoesNotLeakCredentials() throws Exception {
        assertSafeFailure(200, "text/html", "<html>upstream echoed " + SECRET + "</html>", "不是合法 JSON");
    }

    private void assertSafeFailure(int status, String type, String response, String expectedMessage) throws Exception {
        assertSafeFailure(status, type, response, expectedMessage, false);
    }

    private void assertSafeFailure(int status, String type, String response, String expectedMessage,
                                   boolean truncateBody) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(status, bytes.length + (truncateBody ? 64 : 0));
            try (var output = exchange.getResponseBody()) { output.write(bytes); output.flush(); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            var config = new LlmConfig();
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setApiKey(SECRET); config.setModel("local"); config.setTimeoutSeconds(2);
            try {
                new OpenAiCompatibleLlmClient(config).generateUnitTest(new LlmGenerationRequest());
                fail("Expected response failure");
            } catch (Exception expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(expectedMessage));
                var trace = new StringWriter();
                expected.printStackTrace(new PrintWriter(trace));
                assertFalse("Exception stack trace contains credential", trace.toString().contains(SECRET));
                assertTrue("Expected a redaction marker", trace.toString().contains("已隐藏"));
                assertTrue("Response diagnostic is unbounded", expected.getMessage().length() < 1000);
            }
        } finally { server.stop(0); }
    }
}
