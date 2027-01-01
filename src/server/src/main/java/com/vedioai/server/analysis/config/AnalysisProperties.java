package com.vedioai.server.analysis.config;

import java.time.Duration;
import java.util.List;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "vedioai.analysis")
public class AnalysisProperties {

    private boolean workerEnabled = true;

    @Min(1)
    private long workerIntervalMs = 3000;

    @NotBlank
    private String baseUrl = "https://api.siliconflow.cn/v1";

    private String apiKey = "";

    @NotBlank
    private String model = "deepseek-ai/DeepSeek-V3.2";

    @NotEmpty
    private List<String> allowedModels = List.of(
            "deepseek-ai/DeepSeek-V3.2",
            "deepseek-ai/DeepSeek-V3.1-Terminus",
            "Qwen/Qwen3.5-35B-A3B",
            "Qwen/Qwen3.5-27B",
            "Qwen/Qwen3.5-9B",
            "deepseek-ai/DeepSeek-R1",
            "deepseek-ai/DeepSeek-V3",
            "Qwen/Qwen3-VL-32B-Instruct",
            "Qwen/Qwen3-VL-32B-Thinking",
            "Qwen/Qwen3-VL-8B-Instruct",
            "Qwen/Qwen3-VL-8B-Thinking",
            "Qwen/Qwen3-VL-30B-A3B-Instruct",
            "Qwen/Qwen3-VL-30B-A3B-Thinking",
            "Qwen/Qwen3-Omni-30B-A3B-Instruct",
            "Qwen/Qwen3-Omni-30B-A3B-Thinking",
            "inclusionAI/Ling-flash-2.0",
            "inclusionAI/Ling-mini-2.0",
            "ByteDance-Seed/Seed-OSS-36B-Instruct",
            "zai-org/GLM-4.5V",
            "zai-org/GLM-4.5-Air",
            "Qwen/Qwen3-Coder-30B-A3B-Instruct",
            "Qwen/Qwen3-30B-A3B-Instruct-2507",
            "tencent/Hunyuan-A13B-Instruct",
            "Qwen/Qwen3-32B",
            "Qwen/Qwen3-14B",
            "THUDM/GLM-4-32B-0414",
            "Qwen/Qwen2.5-72B-Instruct",
            "Qwen/Qwen2.5-32B-Instruct",
            "Qwen/Qwen2.5-7B-Instruct",
            "Pro/Qwen/Qwen2.5-7B-Instruct",
            "LoRA/Qwen/Qwen2.5-7B-Instruct",
            "LoRA/Qwen/Qwen2.5-14B-Instruct",
            "LoRA/Qwen/Qwen2.5-32B-Instruct",
            "LoRA/Qwen/Qwen2.5-72B-Instruct");

    private Duration timeout = Duration.ofSeconds(90);

    @Min(1000)
    private int maxTranscriptChars = 60000;

    private boolean asrEnabled = false;

    @Pattern(regexp = "siliconflow|tencent")
    private String asrProvider = "siliconflow";

    private String tencentAsrCredentialsFile = "config/secrets/tencent-asr.properties";

    @NotBlank
    private String asrUrl = "https://api.siliconflow.cn/v1/audio/transcriptions";

    @NotBlank
    private String asrModel = "XingChenAGI/XingChenASR-V3.2-Ultra";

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

    public List<String> getAllowedModels() {
        return allowedModels;
    }

    public void setAllowedModels(List<String> allowedModels) {
        this.allowedModels = allowedModels;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public int getMaxTranscriptChars() {
        return maxTranscriptChars;
    }

    public void setMaxTranscriptChars(int maxTranscriptChars) {
        this.maxTranscriptChars = maxTranscriptChars;
    }

    public boolean isAsrEnabled() {
        return asrEnabled;
    }

    public void setAsrEnabled(boolean asrEnabled) {
        this.asrEnabled = asrEnabled;
    }

    public String getAsrProvider() {
        return asrProvider;
    }

    public void setAsrProvider(String asrProvider) {
        this.asrProvider = asrProvider;
    }

    public String getTencentAsrCredentialsFile() {
        return tencentAsrCredentialsFile;
    }

    public void setTencentAsrCredentialsFile(String tencentAsrCredentialsFile) {
        this.tencentAsrCredentialsFile = tencentAsrCredentialsFile;
    }

    public String getAsrUrl() {
        return asrUrl;
    }

    public void setAsrUrl(String asrUrl) {
        this.asrUrl = asrUrl;
    }

    public String getAsrModel() {
        return asrModel;
    }

    public void setAsrModel(String asrModel) {
        this.asrModel = asrModel;
    }
}
