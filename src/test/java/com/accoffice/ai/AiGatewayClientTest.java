package com.accoffice.ai;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.usage.AiCallBudget;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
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

    @Test void loopbackEmbeddingDoesNotReceiveChatBearerKey() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> path = new AtomicReference<>();
        server.createContext("/custom/embed", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            assertNull(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"data\":[{\"embedding\":[0.25,-0.5]}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        AiProperties properties = new AiProperties(); properties.setBaseUrl("http://127.0.0.1:1");
        properties.setApiKey("mock-secret"); properties.setEmbeddingModel("embed-model");
        properties.setEmbeddingEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/custom/embed");
        var vector = new AiGatewayClient(properties,new ObjectMapper()).embed("synthetic text");
        assertEquals("/custom/embed",path.get()); assertEquals(List.of(0.25,-0.5),vector);
    }

    @Test void plannerReadsOneNativeFunctionCallAndTracksTokens() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions", exchange -> {
            var request = new ObjectMapper().readTree(exchange.getRequestBody());
            assertEquals("auto",request.path("tool_choice").asText());
            assertEquals("function",request.at("/tools/0/type").asText());
            byte[] body = """
                    {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"knowledge","arguments":"{\\"query\\":\\"tam ung\\"}"}}]}}],
                     "usage":{"prompt_tokens":17,"completion_tokens":5}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        var props = new AiProperties();
        props.setBaseUrl("http://127.0.0.1:"+server.getAddress().getPort());
        props.setChatModel("test");
        props.setApiKey("test");
        var call = new AiGatewayClient(props,new ObjectMapper()).plan("Hỏi thủ tục", "");
        assertEquals(new AiGatewayClient.ToolCall("knowledge","tam ung",17,5),call);
    }

    @Test void reservesAndReconcilesEachActualRetryWithFullPlannerPayload() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicInteger requests=new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            int attempt=requests.incrementAndGet();
            byte[] body=(attempt==1
                    ? "{\"error\":{\"code\":\"rate_limit\",\"message\":\"retry\"}}"
                    : "{\"choices\":[{\"message\":{\"tool_calls\":[]}}],\"usage\":{\"prompt_tokens\":17,\"completion_tokens\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(attempt==1?429:200,body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        AiProperties properties=new AiProperties();
        properties.setBaseUrl("http://127.0.0.1:"+server.getAddress().getPort());
        properties.setApiKey("test-only");
        properties.setChatModel("mock");
        properties.setMaxRetries(1);
        AiCallBudget budget=mock(AiCallBudget.class);
        var first=new AiCallBudget.Reservation(UUID.randomUUID(),200,LocalDate.now());
        var second=new AiCallBudget.Reservation(UUID.randomUUID(),200,LocalDate.now());
        when(budget.reserve(anyLong(),anyLong())).thenReturn(first,second);

        var call=new AiGatewayClient(properties,new ObjectMapper()).plan("Thủ tục nội bộ", "Câu trước", budget);

        assertEquals(2,requests.get());
        assertEquals(17,call.promptTokens());
        assertTrue(call.usageKnown());
        var estimatedInput=org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(budget,times(2)).reserve(estimatedInput.capture(),org.mockito.ArgumentMatchers.eq(180L));
        assertTrue(estimatedInput.getAllValues().stream().allMatch(value->value>180),
                "The estimate must include the complete serialized planner request and tool schema.");
        verify(budget).reconcile(first,0,0,false);
        verify(budget).reconcile(second,17,5,true);
    }

    @Test void quotaExhaustionPreventsTheGatewayFallbackRequest() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicInteger requests=new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            byte[] body="{\"error\":{\"message\":\"model not found\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404,body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        AiProperties properties=new AiProperties();
        properties.setBaseUrl("http://127.0.0.1:"+server.getAddress().getPort());
        properties.setApiKey("test-only");
        properties.setChatModel("missing");
        properties.setChatFallbackModels("backup");
        properties.setMaxRetries(0);
        AiCallBudget budget=mock(AiCallBudget.class);
        var first=new AiCallBudget.Reservation(UUID.randomUUID(),200,LocalDate.now());
        when(budget.reserve(anyLong(),anyLong())).thenReturn(first)
                .thenThrow(new BusinessException(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,"Quota fixture exhausted."));

        BusinessException error=assertThrows(BusinessException.class,()->new AiGatewayClient(properties,new ObjectMapper())
                .complete(properties.chatModels(),List.of(new AiGatewayClient.Message("user","synthetic")),100,0.0,budget));

        assertEquals(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,error.getErrorCode());
        assertEquals(1,requests.get());
        verify(budget,times(2)).reserve(anyLong(),anyLong());
        verify(budget).reconcile(first,0,0,false);
    }
}
