package com.accoffice.ai;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AiGatewayClientTest {
    private HttpServer server;

    @AfterEach void stopServer() { if (server != null) server.stop(0); }

    @Test void normalizesV1AndUsesBearerHeaderAndFallbackModel() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger count = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            assertEquals("Bearer mock-secret", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("/v1/chat/completions", exchange.getRequestURI().getPath());
            int attempt = count.incrementAndGet();
            byte[] body = (attempt == 1
                    ? "{\"error\":{\"message\":\"model not found\"}}"
                    : "{\"model\":\"backup\",\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(attempt == 1 ? 404 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        AiProperties properties = new AiProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/");
        properties.setApiKey("mock-secret");
        properties.setRequestTimeoutSeconds(5);
        AiGatewayClient client = new AiGatewayClient(properties, new ObjectMapper());

        assertEquals("http://example.test/v1", client.baseV1Url("http://example.test/v1/v1/"));
        var result = client.complete(List.of("missing", "backup"), List.of(new AiGatewayClient.Message("user", "hello")), 20, 0.0);
        assertEquals("ok", result.text());
        assertEquals("backup", result.model());
        assertEquals(2, count.get());
    }
}
