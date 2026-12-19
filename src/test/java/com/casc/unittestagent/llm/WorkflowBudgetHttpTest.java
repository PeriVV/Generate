package com.casc.unittestagent.llm;

import com.casc.unittestagent.util.WorkflowBudget;
import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;
import org.json.JSONObject;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

public class WorkflowBudgetHttpTest extends TestCase {
    public void testHttp408RetryConsumesItsOwnRequestAllowance() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            int attempt = requests.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String content = new JSONObject().put("testCode", "class ExampleTest {}").toString();
                String completion = new JSONObject().put("choices", new org.json.JSONArray().put(new JSONObject()
                        .put("message", new JSONObject().put("content", content)))).toString();
                byte[] response = (attempt == 1 ? "{}" : completion).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(attempt == 1 ? 408 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var config = new LlmConfig();
            config.setEnabled(true);
            config.setApiKey("test-key");
            config.setModel("local-fixture");
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setStreaming(false);
            var client = new OpenAiCompatibleLlmClient(config);
            try (var scope = WorkflowBudget.open(new WorkflowBudget(1, 20))) {
                try {
                    client.generateUnitTest(new LlmGenerationRequest());
                    fail("The implicit retry must stop when the workflow has only one request");
                } catch (WorkflowBudget.Exceeded expected) {
                    assertEquals(1, scope.budget().requests());
                    assertEquals(1, requests.get());
                }
            }
            requests.set(0);
            try (var scope = WorkflowBudget.open(new WorkflowBudget(2, 20))) {
                client.generateUnitTest(new LlmGenerationRequest());
                assertEquals(2, scope.budget().requests());
                assertEquals(2, requests.get());
            }
        } finally {
            server.stop(0);
        }
    }

    public void testAuthenticationFailureStopsTheWorkflowBeforeAnotherHttpRequest() throws Exception {
        assertAuthenticationStopsWorkflow(false);
    }

    public void testInterruptedAuthenticationErrorBodyStillStopsFurtherRequests() throws Exception {
        assertAuthenticationStopsWorkflow(true);
    }

    private void assertAuthenticationStopsWorkflow(boolean truncateBody) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"invalid key\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, body.length + (truncateBody ? 64 : 0));
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var config = new LlmConfig(); config.setEnabled(true); config.setApiKey("test-key"); config.setModel("local-fixture");
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"); config.setStreaming(false);
            try (var scope = WorkflowBudget.open(new WorkflowBudget(6, 20))) {
                for (int attempt = 0; attempt < 2; attempt++) try {
                    new OpenAiCompatibleLlmClient(config).generateUnitTest(new LlmGenerationRequest()); fail();
                } catch (WorkflowBudget.Exceeded expected) {
                    assertTrue(expected.reason().contains("LLM-AUTHENTICATION"));
                    assertTrue(scope.budget().hasTerminalModelFailure());
                }
                assertEquals(1, scope.budget().requests());
            }
            // Fixing credentials and explicitly starting another task must remain possible.
            try (var fresh = WorkflowBudget.open(new WorkflowBudget(6, 20))) { fresh.budget().check(); assertFalse(fresh.budget().isExpired()); }
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }
    public void testDeadlineCancelsBlockedResponseAndReleasesModelSlot() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes(); exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{'); exchange.getResponseBody().flush();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start(); long started = System.nanoTime();
        try {
            var config = new LlmConfig(); config.setEnabled(true); config.setApiKey("test-key"); config.setModel("local-fixture");
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"); config.setStreaming(false); config.setTimeoutSeconds(10);
            try (var scope = WorkflowBudget.open(new WorkflowBudget(2, 1))) {
                try { new OpenAiCompatibleLlmClient(config).generateUnitTest(new LlmGenerationRequest()); fail(); }
                catch (WorkflowBudget.Exceeded expected) { assertTrue(expected.reason().contains("时限")); }
            }
            assertTrue("Task deadline did not interrupt a blocked HTTP body", System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(4));
            try (var lease = com.casc.unittestagent.util.WorkLimits.model(() -> false)) { assertNotNull(lease); }
        } finally { release.countDown(); server.stop(0); }
    }
    public void testActualHttpDispatchesShareLimitAndRejectedRequestNeverReachesServer() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            String content = new JSONObject().put("testCode", "class ExampleTest {}").put("warnings", new org.json.JSONArray()).toString();
            byte[] response = new JSONObject().put("choices", new org.json.JSONArray().put(new JSONObject()
                    .put("message", new JSONObject().put("content", content)))).toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            var config = new LlmConfig(); config.setEnabled(true); config.setApiKey("test-key"); config.setModel("local-fixture");
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"); config.setStreaming(false);
            var client = new OpenAiCompatibleLlmClient(config);
            try (var scope = WorkflowBudget.open(new WorkflowBudget(1, 20))) {
                client.generateUnitTest(new LlmGenerationRequest());
                try { client.generateUnitTest(new LlmGenerationRequest()); fail(); }
                catch (WorkflowBudget.Exceeded expected) { assertEquals(1, scope.budget().requests()); }
            }
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }
}
