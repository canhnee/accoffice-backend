package com.accoffice.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "app.ai")
public class AiProperties {
    private String baseUrl = "";
    private String apiKey = "";
    private String ocrModel = "";
    private String chatModel = "";
    private String embeddingModel = "";
    private String embeddingEndpoint = "";
    private String ocrFallbackModels = "";
    private String chatFallbackModels = "";
    private boolean ocrEnabled = true;
    private boolean chatEnabled = true;
    private boolean ragEnabled = true;
    private int requestTimeoutSeconds = 120;
    private int maxRetries = 2;
    private int dailyChatLimit = 100;
    private int dailyOcrLimit = 25;
    private Long dailyChatTokenLimit;
    private int maxUploadSizeMb = 20;
    private int maxPdfPages = 10;
    private int maxChatCharacters = 4_000;
    private int maxContextCharacters = 12_000;

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String value) { baseUrl = clean(value); }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String value) { apiKey = clean(value); }
    public String getOcrModel() { return ocrModel; }
    public void setOcrModel(String value) { ocrModel = clean(value); }
    public String getChatModel() { return chatModel; }
    public void setChatModel(String value) { chatModel = clean(value); }
    public String getEmbeddingModel() { return embeddingModel; }
    public void setEmbeddingModel(String value) { embeddingModel = clean(value); }
    public String getEmbeddingEndpoint() { return embeddingEndpoint; }
    public void setEmbeddingEndpoint(String value) { embeddingEndpoint = clean(value); }
    public String getOcrFallbackModels() { return ocrFallbackModels; }
    public void setOcrFallbackModels(String value) { ocrFallbackModels = clean(value); }
    public String getChatFallbackModels() { return chatFallbackModels; }
    public void setChatFallbackModels(String value) { chatFallbackModels = clean(value); }
    public boolean isOcrEnabled() { return ocrEnabled; }
    public void setOcrEnabled(boolean value) { ocrEnabled = value; }
    public boolean isChatEnabled() { return chatEnabled; }
    public void setChatEnabled(boolean value) { chatEnabled = value; }
    public boolean isRagEnabled() { return ragEnabled; }
    public void setRagEnabled(boolean value) { ragEnabled = value; }
    public int getRequestTimeoutSeconds() { return bounded(requestTimeoutSeconds, 5, 300, 120); }
    public void setRequestTimeoutSeconds(int value) { requestTimeoutSeconds = value; }
    public int getMaxRetries() { return bounded(maxRetries, 0, 3, 2); }
    public void setMaxRetries(int value) { maxRetries = value; }
    public int getDailyChatLimit() { return bounded(dailyChatLimit, 0, 100_000, 100); }
    public void setDailyChatLimit(int value) { dailyChatLimit = value; }
    public int getDailyOcrLimit() { return bounded(dailyOcrLimit, 0, 10_000, 25); }
    public void setDailyOcrLimit(int value) { dailyOcrLimit = value; }
    public Long getDailyChatTokenLimit() { return dailyChatTokenLimit; }
    public void setDailyChatTokenLimit(Long value) {
        dailyChatTokenLimit = value == null || value >= 0 && value <= 9_007_199_254_740_991L ? value : null;
    }
    public int getMaxUploadSizeMb() { return bounded(maxUploadSizeMb, 1, 100, 20); }
    public void setMaxUploadSizeMb(int value) { maxUploadSizeMb = value; }
    public int getMaxPdfPages() { return bounded(maxPdfPages, 1, 30, 10); }
    public void setMaxPdfPages(int value) { maxPdfPages = value; }
    public int getMaxChatCharacters() { return bounded(maxChatCharacters, 100, 20_000, 4_000); }
    public void setMaxChatCharacters(int value) { maxChatCharacters = value; }
    public int getMaxContextCharacters() { return bounded(maxContextCharacters, 1_000, 100_000, 12_000); }
    public void setMaxContextCharacters(int value) { maxContextCharacters = value; }

    public List<String> ocrModels() { return models(ocrModel, ocrFallbackModels); }
    public List<String> chatModels() { return models(chatModel, chatFallbackModels); }
    public boolean configured() { return !baseUrl.isBlank() && !apiKey.isBlank(); }

    private static List<String> models(String primary, String fallbacks) {
        var all = new LinkedHashSet<String>();
        addModels(all, primary);
        addModels(all, fallbacks);
        return new ArrayList<>(all);
    }
    private static void addModels(LinkedHashSet<String> out, String raw) {
        if (raw == null) return;
        for (String item : raw.split(",")) if (!item.isBlank()) out.add(item.strip());
    }
    private static String clean(String value) { return value == null ? "" : value.strip(); }
    private static int bounded(int value, int min, int max, int fallback) {
        return value < min || value > max ? fallback : value;
    }
}
