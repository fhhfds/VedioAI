package com.vedioai.server.study.config;

import java.time.Duration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "vedioai.study")
public class StudyProperties {

    private boolean workerEnabled = true;

    @Min(100)
    private long workerIntervalMs = 3000;

    @Min(1000)
    private long turnSweepIntervalMs = 60000;

    @NotBlank
    private String provider = "siliconflow";

    @NotBlank
    private String quotaGroup = "siliconflow-default";

    @NotBlank
    private String configVersion = "study-v1";

    @NotBlank
    private String baseUrl = "https://api.siliconflow.cn/v1";

    private String apiKey = "";

    @NotBlank
    private String model = "deepseek-ai/DeepSeek-V3.2";

    @NotBlank
    private String embeddingBaseUrl = "https://api.siliconflow.cn/v1";

    private String embeddingApiKey = "";

    @NotBlank
    private String embeddingModel = "BAAI/bge-m3";

    @Min(8)
    private int embeddingDimension = 1024;

    @Min(1)
    private int embeddingBatchSize = 16;

    @NotBlank
    private String redisIndexName = "idx:study_segments";

    @NotBlank
    private String redisPrefix = "study:seg:";

    @Min(5)
    private int chunkMinSeconds = 45;

    @Min(10)
    private int chunkMaxSeconds = 90;

    @Min(0)
    private int chunkOverlapSeconds = 15;

    @Min(100)
    private long dailyTokenLimit = 200000;

    @Min(1)
    private int maxConcurrentCalls = 4;

    @Min(1)
    private int reserveChatTokens = 4000;

    @Min(1)
    private int reserveEmbeddingTokens = 1000;

    @Min(1)
    private int maxToolCallsPerTurn = 4;

    private Duration toolTimeout = Duration.ofSeconds(15);

    private Duration turnTimeout = Duration.ofSeconds(120);

    @Min(0)
    private int maxHistoryTurns = 6;

    @Min(500)
    private int maxHistoryChars = 8000;

    @Min(1)
    private int rateLimitAskPerMinute = 15;

    @Min(1)
    private int rateLimitIndexPerMinute = 20;

    public boolean isWorkerEnabled() {
        return workerEnabled;
    }

    public void setWorkerEnabled(boolean workerEnabled) {
        this.workerEnabled = workerEnabled;
    }

    public long getWorkerIntervalMs() {
        return workerIntervalMs;
    }

    public void setWorkerIntervalMs(long workerIntervalMs) {
        this.workerIntervalMs = workerIntervalMs;
    }

    public long getTurnSweepIntervalMs() {
        return turnSweepIntervalMs;
    }

    public void setTurnSweepIntervalMs(long turnSweepIntervalMs) {
        this.turnSweepIntervalMs = turnSweepIntervalMs;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getQuotaGroup() {
        return quotaGroup;
    }

    public void setQuotaGroup(String quotaGroup) {
        this.quotaGroup = quotaGroup;
    }

    public String getConfigVersion() {
        return configVersion;
    }

    public void setConfigVersion(String configVersion) {
        this.configVersion = configVersion;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getEmbeddingBaseUrl() {
        return embeddingBaseUrl;
    }

    public void setEmbeddingBaseUrl(String embeddingBaseUrl) {
        this.embeddingBaseUrl = embeddingBaseUrl;
    }

    public String getEmbeddingApiKey() {
        return embeddingApiKey;
    }

    public void setEmbeddingApiKey(String embeddingApiKey) {
        this.embeddingApiKey = embeddingApiKey;
    }

    public String getEmbeddingModel() {
        return embeddingModel;
    }

    public void setEmbeddingModel(String embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public int getEmbeddingDimension() {
        return embeddingDimension;
    }

    public void setEmbeddingDimension(int embeddingDimension) {
        this.embeddingDimension = embeddingDimension;
    }

    public int getEmbeddingBatchSize() {
        return embeddingBatchSize;
    }

    public void setEmbeddingBatchSize(int embeddingBatchSize) {
        this.embeddingBatchSize = embeddingBatchSize;
    }

    public String getRedisIndexName() {
        return redisIndexName;
    }

    public void setRedisIndexName(String redisIndexName) {
        this.redisIndexName = redisIndexName;
    }

    public String getRedisPrefix() {
        return redisPrefix;
    }

    public void setRedisPrefix(String redisPrefix) {
        this.redisPrefix = redisPrefix;
    }

    public int getChunkMinSeconds() {
        return chunkMinSeconds;
    }

    public void setChunkMinSeconds(int chunkMinSeconds) {
        this.chunkMinSeconds = chunkMinSeconds;
    }

    public int getChunkMaxSeconds() {
        return chunkMaxSeconds;
    }

    public void setChunkMaxSeconds(int chunkMaxSeconds) {
        this.chunkMaxSeconds = chunkMaxSeconds;
    }

    public int getChunkOverlapSeconds() {
        return chunkOverlapSeconds;
    }

    public void setChunkOverlapSeconds(int chunkOverlapSeconds) {
        this.chunkOverlapSeconds = chunkOverlapSeconds;
    }

    public long getDailyTokenLimit() {
        return dailyTokenLimit;
    }

    public void setDailyTokenLimit(long dailyTokenLimit) {
        this.dailyTokenLimit = dailyTokenLimit;
    }

    public int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public void setMaxConcurrentCalls(int maxConcurrentCalls) {
        this.maxConcurrentCalls = maxConcurrentCalls;
    }

    public int getReserveChatTokens() {
        return reserveChatTokens;
    }

    public void setReserveChatTokens(int reserveChatTokens) {
        this.reserveChatTokens = reserveChatTokens;
    }

    public int getReserveEmbeddingTokens() {
        return reserveEmbeddingTokens;
    }

    public void setReserveEmbeddingTokens(int reserveEmbeddingTokens) {
        this.reserveEmbeddingTokens = reserveEmbeddingTokens;
    }

    public int getMaxToolCallsPerTurn() {
        return maxToolCallsPerTurn;
    }

    public void setMaxToolCallsPerTurn(int maxToolCallsPerTurn) {
        this.maxToolCallsPerTurn = maxToolCallsPerTurn;
    }

    public Duration getToolTimeout() {
        return toolTimeout;
    }

    public void setToolTimeout(Duration toolTimeout) {
        this.toolTimeout = toolTimeout;
    }

    public Duration getTurnTimeout() {
        return turnTimeout;
    }

    public void setTurnTimeout(Duration turnTimeout) {
        this.turnTimeout = turnTimeout;
    }

    public int getMaxHistoryTurns() {
        return maxHistoryTurns;
    }

    public void setMaxHistoryTurns(int maxHistoryTurns) {
        this.maxHistoryTurns = maxHistoryTurns;
    }

    public int getMaxHistoryChars() {
        return maxHistoryChars;
    }

    public void setMaxHistoryChars(int maxHistoryChars) {
        this.maxHistoryChars = maxHistoryChars;
    }

    public int getRateLimitAskPerMinute() {
        return rateLimitAskPerMinute;
    }

    public void setRateLimitAskPerMinute(int rateLimitAskPerMinute) {
        this.rateLimitAskPerMinute = rateLimitAskPerMinute;
    }

    public int getRateLimitIndexPerMinute() {
        return rateLimitIndexPerMinute;
    }

    public void setRateLimitIndexPerMinute(int rateLimitIndexPerMinute) {
        this.rateLimitIndexPerMinute = rateLimitIndexPerMinute;
    }
}
