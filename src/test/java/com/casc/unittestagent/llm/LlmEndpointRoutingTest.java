package com.casc.unittestagent.llm;

import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

public class LlmEndpointRoutingTest extends TestCase {
    public void testBaseEndpointPreservesQueryAndFragmentWhileAppendingOnlyToPath() {
        var config = new LlmConfig();
        var client = new OpenAiCompatibleLlmClient(config);
        for (String path : new String[]{"", "/", "/v1", "/v1/", "/compatible-mode/v1/"}) {
            config.setApiUrl("https://gateway.example" + path + "?api-version=2026&route=a%2Fb#settings");
            String expectedPath = path.isEmpty() || path.equals("/") ? "" : path.replaceAll("/+$", "");
            assertEquals("https://gateway.example" + expectedPath
                    + "/chat/completions?api-version=2026&route=a%2Fb#settings", client.endpointUrl());
        }
        config.setApiUrl("https://gateway.example/custom/chat/completions?route=a%2Fb");
        assertEquals(config.getApiUrl(), client.endpointUrl());
    }

    public void testThirdPartyUrlsCannotSelectOfficialProviderOptionsOrRewriteModels() {
        var config = new LlmConfig();
        config.setModel("deepseek-chat");
        var client = new OpenAiCompatibleLlmClient(config);
        for (String url : new String[]{
                "https://api.deepseek.com.gateway.example/v1",
                "https://gateway.example/api.deepseek.com/v1",
                "https://gateway.example/v1?upstream=https://api.deepseek.com/v1",
                "https://gateway.example/dashscope.aliyuncs.com/v1",
                "https://gateway.example/api.openai.com/v1",
                "https://api.deepseek.com@gateway.example/v1"}) {
            config.setApiUrl(url);
            var body = client.requestBody("JSON", "JSON");
            assertEquals(url, "deepseek-chat", body.getString("model"));
            assertFalse(url, body.has("thinking"));
            assertFalse(url, body.has("enable_thinking"));
            assertFalse(url, body.has("response_format"));
        }
    }

    public void testOfficialBaseHostsAreRecognizedWithoutRequiringTrailingSlash() {
        var config = new LlmConfig();
        config.setModel("configured-model");
        var client = new OpenAiCompatibleLlmClient(config);
        for (String url : new String[]{"https://api.openai.com", "https://DASHSCOPE.ALIYUNCS.COM", "https://api.deepseek.com:443/v1"}) {
            config.setApiUrl(url);
            assertTrue(url, client.requestBody("JSON", "JSON").has("response_format"));
        }
    }

    public void testActualRequestReachesCompletionPathWithUnchangedEncodedQuery() throws Exception {
        var requested = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requested.set(exchange.getRequestURI().toASCIIString());
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            var config = new LlmConfig();
            config.setApiUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1?route=a%2Fb&version=1");
            config.setApiKey("local-fixture-key"); config.setModel("local"); config.setTimeoutSeconds(2);
            assertEquals("连接成功：ok", new OpenAiCompatibleLlmClient(config).testConnection());
            assertEquals("/v1/chat/completions?route=a%2Fb&version=1", requested.get());
        } finally { server.stop(0); }
    }
}
