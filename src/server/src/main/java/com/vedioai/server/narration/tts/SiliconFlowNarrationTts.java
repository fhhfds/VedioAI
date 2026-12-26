package com.vedioai.server.narration.tts;

import com.vedioai.server.common.http.ModelRateLimitException;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.narration.config.NarrationProperties;

public class SiliconFlowNarrationTts implements NarrationTts {

    private final NarrationProperties properties;
    private final AnalysisProperties analysisProperties;
    private final ObjectMapper objectMapper;
    private final ExternalHttpClient httpClient;

    public SiliconFlowNarrationTts(
            NarrationProperties properties,
            AnalysisProperties analysisProperties,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient) {

        this.properties = properties;
        this.analysisProperties = analysisProperties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public void synthesize(String text, String voiceId, double speed, Path output) {
        if (!properties.isTtsEnabled()) {
            throw new IllegalStateException("TTS 已关闭");
        }
        if (analysisProperties.getApiKey() == null
                || analysisProperties.getApiKey().isBlank()) {
            throw new IllegalStateException("未配置 AI Key，无法生成解说配音");
        }
        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "model", properties.getTtsModel(),
                    "input", text,
                    "voice", voiceId,
                    "response_format", "mp3",
                    "speed", Math.max(0.25, Math.min(4.0, speed))));
            HttpRequest request = HttpRequest.newBuilder(URI.create(properties.getTtsUrl()))
                    .timeout(analysisProperties.getTimeout().multipliedBy(2))
                    .header("Authorization", "Bearer " + analysisProperties.getApiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<byte[]> response = httpClient.send(
                    "tts", request, HttpResponse.BodyHandlers.ofByteArray());
            ModelRateLimitException.check(response.statusCode());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("TTS 服务返回 HTTP " + response.statusCode());
            }
            if (response.body().length == 0) {
                throw new IllegalStateException("TTS 返回空音频");
            }
            Files.write(output, response.body());
        } catch (Exception exception) {
            if (exception instanceof IllegalStateException stateException) {
                throw stateException;
            }
            throw new IllegalStateException("TTS 请求失败", exception);
        }
    }
}