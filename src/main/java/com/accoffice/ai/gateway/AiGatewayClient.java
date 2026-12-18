package com.accoffice.ai.gateway;

import com.accoffice.ai.config.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class AiGatewayClient {
    private final AiProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient client;

    public record Message(String role, String content) {}
    public record Completion(String text, String model, long promptTokens, long completionTokens) {}
    public record ModelStatus(String id, boolean configuredChat, boolean configuredOcr, boolean configuredEmbedding) {}
    public record Health(boolean configured, boolean reachable, String status, String safeMessage,
                         boolean chatConfigured, boolean ocrConfigured, boolean embeddingConfigured,
                         boolean chatModelListed, boolean ocrModelListed, boolean embeddingModelListed,
                         Boolean streamingValidated, List<ModelStatus> models) {}
    public record Stream(InputStream body, String model, int status) implements AutoCloseable {
        @Override public void close() throws IOException { body.close(); }
    }

    public AiGatewayClient(AiProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, properties.getRequestTimeoutSeconds())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public String baseV1Url(String base) {
        String value = base == null ? "" : base.strip().replaceAll("/+$", "");
        while (value.endsWith("/v1/v1")) value = value.substring(0, value.length() - 3);
        if (value.endsWith("/v1")) return value;
        return value + "/v1";
    }

    public Completion complete(String model, List<Message> messages, int maxTokens, double temperature) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("model", model);
        payload.put("messages", messages.stream().map(m -> Map.of("role", m.role(), "content", m.content())).toList());
        payload.put("max_tokens", maxTokens);
        payload.put("temperature", temperature);
        JsonNode root = postWithFallback("/chat/completions", payload, List.of(model));
        return completion(root, model);
    }

    public Completion complete(List<String> models, List<Message> messages, int maxTokens, double temperature) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("messages", messages.stream().map(m -> Map.of("role", m.role(), "content", m.content())).toList());
        payload.put("max_tokens", maxTokens);
        payload.put("temperature", temperature);
        JsonNode root = postWithFallback("/chat/completions", payload, models);
        return completion(root, root.path("model").asText(first(models)));
    }

    public Completion completeContent(List<String> models, Object userContent, int maxTokens) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("messages", List.of(
                Map.of("role", "system", "content", "Trích xuất thông tin nhìn thấy rõ. Không suy đoán. Trả đúng JSON được yêu cầu."),
                Map.of("role", "user", "content", userContent)));
        payload.put("max_tokens", maxTokens);
        payload.put("temperature", 0.0);
        payload.put("response_format", Map.of("type", "json_object"));
        JsonNode root;
        try {
            root = postWithFallback("/chat/completions", payload, models);
        } catch (AiGatewayException ex) {
            if (ex.getKind() != AiGatewayException.Kind.PROVIDER || ex.getStatus() != 400) throw ex;
            payload.remove("response_format");
            root = postWithFallback("/chat/completions", payload, models);
        }
        return completion(root, root.path("model").asText(first(models)));
    }

    public Stream stream(List<String> models, List<Message> messages, int maxTokens, double temperature) {
        ensureConfigured();
        AiGatewayException last = null;
        for (String model : models) {
            for (int attempt = 0; attempt <= properties.getMaxRetries(); attempt++) {
                try {
                    var payload = new LinkedHashMap<String, Object>();
                    payload.put("model", model);
                    payload.put("messages", messages.stream().map(m -> Map.of("role", m.role(), "content", m.content())).toList());
                    payload.put("max_tokens", maxTokens);
                    payload.put("temperature", temperature);
                    payload.put("stream", true);
                    payload.put("stream_options", Map.of("include_usage", true));
                    HttpResponse<InputStream> response = client.send(request("/chat/completions", payload), HttpResponse.BodyHandlers.ofInputStream());
                    if (response.statusCode() >= 200 && response.statusCode() < 300) return new Stream(response.body(), model, response.statusCode());
                    String error = readLimited(response.body(), 4096);
                    AiGatewayException failure = classify(response.statusCode(), error);
                    if (failure.getKind() == AiGatewayException.Kind.MODEL_UNAVAILABLE) { last = failure; break; }
                    if (failure.getKind() == AiGatewayException.Kind.RATE_LIMIT && attempt < properties.getMaxRetries()) {
                        pause(response.headers().firstValue("Retry-After").orElse(""), attempt);
                        last = failure;
                        continue;
                    }
                    throw failure;
                } catch (java.net.http.HttpTimeoutException ex) {
                    throw new AiGatewayException(AiGatewayException.Kind.TIMEOUT, "Cổng AI hết thời gian phản hồi.", ex);
                } catch (ConnectException ex) {
                    if (attempt < properties.getMaxRetries()) { pause("", attempt); continue; }
                    throw providerUnavailable(ex);
                } catch (IOException ex) {
                    throw providerUnavailable(ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AiGatewayException(AiGatewayException.Kind.PROVIDER, "Yêu cầu AI bị gián đoạn.", ex);
                }
            }
        }
        if (last != null) throw last;
        throw new AiGatewayException(AiGatewayException.Kind.MODEL_UNAVAILABLE, 503, "Không có model chat nào khả dụng.");
    }

    public List<Double> embed(String text) {
        ensureConfigured();
        if (properties.getEmbeddingModel().isBlank()) throw new AiGatewayException(AiGatewayException.Kind.MODEL_UNAVAILABLE, 0, "Chưa cấu hình model embedding.");
        Map<String,Object> payload = Map.of("model", properties.getEmbeddingModel(), "input", text);
        JsonNode root = properties.getEmbeddingEndpoint().isBlank()
                ? postWithFallback("/embeddings", payload, List.of(properties.getEmbeddingModel()))
                : postEndpoint(properties.getEmbeddingEndpoint(), payload);
        JsonNode vector = root.at("/data/0/embedding");
        if (!vector.isArray() || vector.isEmpty()) throw new AiGatewayException(AiGatewayException.Kind.INVALID_RESPONSE, 502, "Cổng AI không trả vector embedding hợp lệ.");
        var values = new ArrayList<Double>(vector.size());
        for (JsonNode n : vector) {
            if (!n.isNumber() || !Double.isFinite(n.asDouble())) throw new AiGatewayException(AiGatewayException.Kind.INVALID_RESPONSE, 502, "Vector embedding có giá trị không hợp lệ.");
            values.add(n.asDouble());
        }
        return values;
    }

    public Health health() {
        if (!properties.configured()) return new Health(false, false, "NOT_CONFIGURED", "Chưa cấu hình AI Gateway.",
                !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), false, false, false, null, List.of());
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseV1Url(properties.getBaseUrl()) + "/models"))
                    .timeout(Duration.ofSeconds(Math.min(15, properties.getRequestTimeoutSeconds())))
                    .header("Authorization", "Bearer " + properties.getApiKey()).GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 401 || response.statusCode() == 403)
                return new Health(true, false, "AUTHENTICATION", "Gateway từ chối thông tin xác thực.", !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), false, false, false, null, List.of());
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                return new Health(true, false, "PROVIDER_ERROR", "Không kiểm tra được danh sách model từ Gateway.", !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), false, false, false, null, List.of());
            JsonNode data = mapper.readTree(response.body()).path("data");
            var ids = new java.util.LinkedHashSet<String>();
            if (data.isArray()) data.forEach(n -> { if (n.path("id").isTextual()) ids.add(n.path("id").asText()); });
            var all = new java.util.LinkedHashSet<String>();
            all.addAll(properties.chatModels()); all.addAll(properties.ocrModels());
            if (!properties.getEmbeddingModel().isBlank()) all.add(properties.getEmbeddingModel());
            var models = all.stream().map(id -> new ModelStatus(id, properties.chatModels().contains(id), properties.ocrModels().contains(id), id.equals(properties.getEmbeddingModel()))).toList();
            boolean chat = properties.chatModels().stream().anyMatch(ids::contains);
            boolean ocr = properties.ocrModels().stream().anyMatch(ids::contains);
            boolean embedding = !properties.getEmbeddingModel().isBlank() && ids.contains(properties.getEmbeddingModel());
            return new Health(true, true, "CONNECTED", "Kết nối Gateway thành công. Hỗ trợ hình ảnh, embedding và streaming cần xác nhận bằng request nghiệp vụ.",
                    !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), chat, ocr, embedding, null, models);
        } catch (java.net.http.HttpTimeoutException ex) {
            return new Health(true, false, "TIMEOUT", "Gateway hết thời gian phản hồi.", !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), false, false, false, null, List.of());
        } catch (Exception ex) {
            return new Health(true, false, "PROVIDER_ERROR", "Không kết nối được AI Gateway.", !properties.chatModels().isEmpty(), !properties.ocrModels().isEmpty(), !properties.getEmbeddingModel().isBlank(), false, false, false, null, List.of());
        }
    }

    public static String content(JsonNode root) {
        JsonNode value = root.at("/choices/0/message/content");
        if (value.isTextual()) return value.asText();
        if (value.isArray()) {
            var out = new StringBuilder();
            value.forEach(p -> { if (p.path("text").isTextual()) out.append(p.path("text").asText()); });
            return out.toString();
        }
        return "";
    }

    public static String delta(JsonNode root) {
        JsonNode value = root.at("/choices/0/delta/content");
        if (value.isTextual()) return value.asText();
        if (value.isArray()) {
            var out = new StringBuilder();
            value.forEach(p -> { if (p.path("text").isTextual()) out.append(p.path("text").asText()); });
            return out.toString();
        }
        return "";
    }

    private JsonNode postWithFallback(String path, Map<String, Object> payload, List<String> models) {
        ensureConfigured();
        AiGatewayException last = null;
        List<String> candidates = models == null || models.isEmpty() ? List.of("") : models;
        for (String model : candidates) {
            var requestBody = new LinkedHashMap<>(payload);
            if (!model.isBlank()) requestBody.put("model", model);
            for (int attempt = 0; attempt <= properties.getMaxRetries(); attempt++) {
                try {
                    HttpResponse<String> response = client.send(request(path, requestBody), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (response.statusCode() >= 200 && response.statusCode() < 300) return mapper.readTree(response.body());
                    AiGatewayException failure = classify(response.statusCode(), response.body());
                    if (failure.getKind() == AiGatewayException.Kind.MODEL_UNAVAILABLE) { last = failure; break; }
                    if (failure.getKind() == AiGatewayException.Kind.RATE_LIMIT && attempt < properties.getMaxRetries()) {
                        pause(response.headers().firstValue("Retry-After").orElse(""), attempt);
                        last = failure;
                        continue;
                    }
                    throw failure;
                } catch (java.net.http.HttpTimeoutException ex) {
                    throw new AiGatewayException(AiGatewayException.Kind.TIMEOUT, "Cổng AI hết thời gian phản hồi; yêu cầu không được gửi lại tự động.", ex);
                } catch (ConnectException ex) {
                    if (attempt < properties.getMaxRetries()) { pause("", attempt); continue; }
                    throw providerUnavailable(ex);
                } catch (IOException ex) {
                    throw providerUnavailable(ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AiGatewayException(AiGatewayException.Kind.PROVIDER, "Yêu cầu AI bị gián đoạn.", ex);
                }
            }
        }
        if (last != null) throw last;
        throw new AiGatewayException(AiGatewayException.Kind.MODEL_UNAVAILABLE, 503, "Không có model khả dụng trong danh sách cấu hình.");
    }

    private HttpRequest request(String path, Object payload) throws IOException {
        return request(URI.create(baseV1Url(properties.getBaseUrl()) + path), payload, path.equals("/chat/completions"));
    }

    private HttpRequest request(URI uri, Object payload) throws IOException {
        return request(uri,payload,false);
    }

    private HttpRequest request(URI uri, Object payload, boolean streaming) throws IOException {
        String body = mapper.writeValueAsString(payload);
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null)
            throw new AiGatewayException(AiGatewayException.Kind.INVALID_RESPONSE, 0, "Embedding endpoint cần là URL HTTP(S) hợp lệ.");
        return HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(properties.getRequestTimeoutSeconds()))
                .header("Authorization", "Bearer " + properties.getApiKey())
                .header("Content-Type", "application/json")
                .header("Accept", streaming ? "text/event-stream, application/json" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private JsonNode postEndpoint(String endpoint, Object payload) {
        URI uri;
        try { uri = URI.create(endpoint); }
        catch (IllegalArgumentException ex) { throw new AiGatewayException(AiGatewayException.Kind.INVALID_RESPONSE, 0, "Embedding endpoint không hợp lệ."); }
        AiGatewayException last = null;
        for (int attempt=0; attempt<=properties.getMaxRetries(); attempt++) {
            try {
                HttpResponse<String> response = client.send(request(uri,payload),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode()>=200&&response.statusCode()<300) return mapper.readTree(response.body());
                AiGatewayException failure=classify(response.statusCode(),response.body());
                if(failure.getKind()==AiGatewayException.Kind.RATE_LIMIT&&attempt<properties.getMaxRetries()){
                    pause(response.headers().firstValue("Retry-After").orElse(""),attempt);last=failure;continue;
                }
                throw failure;
            } catch(java.net.http.HttpTimeoutException ex){throw new AiGatewayException(AiGatewayException.Kind.TIMEOUT,"Embedding Gateway hết thời gian phản hồi.",ex);}
            catch(ConnectException ex){if(attempt<properties.getMaxRetries()){pause("",attempt);continue;}throw providerUnavailable(ex);}
            catch(IOException ex){throw providerUnavailable(ex);}
            catch(InterruptedException ex){Thread.currentThread().interrupt();throw new AiGatewayException(AiGatewayException.Kind.PROVIDER,"Yêu cầu embedding bị gián đoạn.",ex);}
        }
        if(last!=null)throw last;
        throw new AiGatewayException(AiGatewayException.Kind.PROVIDER,503,"Không gọi được embedding endpoint.");
    }

    private AiGatewayException classify(int status, String body) {
        String code = "";
        String message = "";
        try {
            JsonNode error = mapper.readTree(body).path("error");
            code = error.path("code").asText("").toLowerCase();
            message = error.path("message").asText("").toLowerCase();
        } catch (Exception ignored) { }
        if (status == 401 || status == 403) return new AiGatewayException(AiGatewayException.Kind.AUTHENTICATION, status, "Gateway từ chối thông tin xác thực hoặc quyền dùng model.");
        if (status == 429 && (code.contains("quota") || message.contains("quota") || message.contains("billing")))
            return new AiGatewayException(AiGatewayException.Kind.QUOTA, status, "Gateway đã hết hạn mức hoặc cần kiểm tra thanh toán.");
        if (status == 429) return new AiGatewayException(AiGatewayException.Kind.RATE_LIMIT, status, "Gateway đang giới hạn tốc độ; hệ thống chỉ thử lại theo giới hạn cấu hình.");
        if ((status == 404 || status == 503 || status == 400) && (code.contains("model") || message.contains("model") || message.contains("unavailable") || message.contains("not found")))
            return new AiGatewayException(AiGatewayException.Kind.MODEL_UNAVAILABLE, status, "Model không khả dụng; đang thử model dự phòng nếu có.");
        return new AiGatewayException(AiGatewayException.Kind.PROVIDER, status, "Gateway trả lỗi dịch vụ (HTTP " + status + ").");
    }
    private void ensureConfigured() {
        if (!properties.configured()) throw new AiGatewayException(AiGatewayException.Kind.NOT_CONFIGURED, 0, "AI Gateway chưa được cấu hình; các chức năng khác của AccOffice vẫn hoạt động.");
    }
    private static Completion completion(JsonNode root, String model) {
        return new Completion(content(root), root.path("model").asText(model), root.at("/usage/prompt_tokens").asLong(0), root.at("/usage/completion_tokens").asLong(0));
    }
    private static String first(List<String> models) { return models == null || models.isEmpty() ? "" : models.get(0); }
    private static String readLimited(InputStream stream, int limit) throws IOException {
        try (stream) { byte[] data = stream.readNBytes(limit); return new String(data, StandardCharsets.UTF_8); }
    }
    private static void pause(String retryAfter, int attempt) {
        long millis = 250L * (1L << Math.min(attempt, 3));
        try { long requested = Long.parseLong(retryAfter.strip()) * 1000L; if (requested > 0) millis = Math.min(2_000, requested); } catch (Exception ignored) { }
        try { TimeUnit.MILLISECONDS.sleep(millis); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AiGatewayException(AiGatewayException.Kind.PROVIDER, "Yêu cầu AI bị gián đoạn.", ex); }
    }
    private static AiGatewayException providerUnavailable(Throwable cause) {
        return new AiGatewayException(AiGatewayException.Kind.PROVIDER, "Không kết nối được AI Gateway.", cause);
    }
}
