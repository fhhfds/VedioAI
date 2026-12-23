package com.vedioai.server.narration.config;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "vedioai.narration")
public class NarrationProperties {

    private boolean workerEnabled = true;

    private boolean ttsEnabled = true;

    private boolean ttsCacheEnabled = true;

    @Min(1)
    @Max(16)
    private int ttsParallelism = 4;

    @NotNull
    private Duration ttsCacheTtl = Duration.ofDays(30);

    @Min(1)
    private int ttsCacheMaxEntries = 5000;

    @NotBlank
    private String ttsUrl = "https://api.siliconflow.cn/v1/audio/speech";

    @NotBlank
    private String ttsModel = "FunAudioLLM/CosyVoice2-0.5B";

    @Min(1)
    @Max(30)
    private int maxSegments = 12;

    public boolean isWorkerEnabled() {
        return workerEnabled;
    }

    public void setWorkerEnabled(boolean workerEnabled) {
        this.workerEnabled = workerEnabled;
    }

    public boolean isTtsEnabled() {
        return ttsEnabled;
    }

    public void setTtsEnabled(boolean ttsEnabled) {
        this.ttsEnabled = ttsEnabled;
    }

    public boolean isTtsCacheEnabled() {
        return ttsCacheEnabled;
    }

    public void setTtsCacheEnabled(boolean ttsCacheEnabled) {
        this.ttsCacheEnabled = ttsCacheEnabled;
    }

    public int getTtsParallelism() {
        return ttsParallelism;
    }

    public void setTtsParallelism(int ttsParallelism) {
        this.ttsParallelism = ttsParallelism;
    }

    public Duration getTtsCacheTtl() {
        return ttsCacheTtl;
    }

    public void setTtsCacheTtl(Duration ttsCacheTtl) {
        this.ttsCacheTtl = ttsCacheTtl;
    }

    public int getTtsCacheMaxEntries() {
        return ttsCacheMaxEntries;
    }

    public void setTtsCacheMaxEntries(int ttsCacheMaxEntries) {
        this.ttsCacheMaxEntries = ttsCacheMaxEntries;
    }

    public String getTtsUrl() {
        return ttsUrl;
    }

    public void setTtsUrl(String ttsUrl) {
        this.ttsUrl = ttsUrl;
    }

    public String getTtsModel() {
        return ttsModel;
    }

    public void setTtsModel(String ttsModel) {
        this.ttsModel = ttsModel;
    }

    public int getMaxSegments() {
        return maxSegments;
    }

    public void setMaxSegments(int maxSegments) {
        this.maxSegments = maxSegments;
    }
}