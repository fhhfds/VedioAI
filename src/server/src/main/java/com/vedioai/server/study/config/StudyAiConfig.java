package com.vedioai.server.study.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.vedioai.server.study.exception.StudyApiException;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.Response;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;

/**
 * Explicitly wires LangChain4j {@link StreamingChatModel} and {@link EmbeddingModel}
 * without using LangChain4j Spring Boot starters (which conflict with Spring Boot 4.1.x).
 * Tests can inject deterministic models via {@code @TestConfiguration @Primary}.
 */
@Configuration
public class StudyAiConfig {

    @Bean
    public EmbeddingModel studyEmbeddingModel(StudyProperties properties) {
        String apiKey = resolveKey(properties.getEmbeddingApiKey(), properties.getApiKey());
        if (apiKey.isBlank()) {
            return new UnconfiguredEmbeddingModel(properties.getEmbeddingDimension(), properties.getEmbeddingModel());
        }
        return OpenAiEmbeddingModel.builder()
                .baseUrl(properties.getEmbeddingBaseUrl())
                .apiKey(apiKey)
                .modelName(properties.getEmbeddingModel())
                // BGE-M3 has fixed output dimensions and SiliconFlow rejects a dimensions override.
                .dimensions("BAAI/bge-m3".equals(properties.getEmbeddingModel())
                        ? null : properties.getEmbeddingDimension())
                .timeout(properties.getToolTimeout().multipliedBy(3))
                .maxRetries(1)
                .build();
    }

    @Bean
    public StreamingChatModel studyStreamingChatModel(StudyProperties properties) {
        String apiKey = properties.getApiKey() == null ? "" : properties.getApiKey().trim();
        if (apiKey.isBlank()) {
            return new UnconfiguredStreamingChatModel();
        }
        return buildOpenAiStreamingChatModel(properties, properties.getModel());
    }

    @Bean
    public StudyStreamingModelResolver studyStreamingModelResolver(
            StudyProperties properties,
            StreamingChatModel primaryStreamingChatModel) {

        return new StudyStreamingModelResolver(properties, primaryStreamingChatModel);
    }

    static OpenAiStreamingChatModel buildOpenAiStreamingChatModel(
            StudyProperties properties,
            String modelName) {

        return OpenAiStreamingChatModel.builder()
                .baseUrl(properties.getBaseUrl())
                .apiKey(properties.getApiKey().trim())
                .modelName(modelName)
                .temperature(0.2)
                .returnThinking(false)
                .timeout(properties.getTurnTimeout())
                .build();
    }

    private static String resolveKey(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return fallback == null ? "" : fallback.trim();
    }

    public static final class StudyStreamingModelResolver {

        private final StudyProperties properties;
        private final StreamingChatModel primaryModel;
        private final Map<String, StreamingChatModel> modelCache = new ConcurrentHashMap<>();

        public StudyStreamingModelResolver(
                StudyProperties properties,
                StreamingChatModel primaryModel) {

            this.properties = properties;
            this.primaryModel = primaryModel;
        }

        public StreamingChatModel resolve(String requestedModel) {
            if (!(primaryModel instanceof OpenAiStreamingChatModel)) {
                return primaryModel;
            }
            if (requestedModel == null || requestedModel.isBlank()
                    || requestedModel.equals(properties.getModel())) {
                return primaryModel;
            }
            return modelCache.computeIfAbsent(
                    requestedModel,
                    name -> buildOpenAiStreamingChatModel(properties, name));
        }

        public boolean isConfigured() {
            return !(primaryModel instanceof UnconfiguredStreamingChatModel);
        }
    }

    static final class UnconfiguredEmbeddingModel implements EmbeddingModel {

        private final int dimension;
        private final String modelName;

        UnconfiguredEmbeddingModel(int dimension, String modelName) {
            this.dimension = dimension;
            this.modelName = modelName;
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
            throw new StudyApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_NOT_CONFIGURED",
                    "未配置向量模型 API Key，无法生成向量索引");
        }

        @Override
        public int dimension() {
            return dimension;
        }

        @Override
        public String modelName() {
            return modelName;
        }
    }

    static final class UnconfiguredStreamingChatModel implements StreamingChatModel {

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            handler.onError(new StudyApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_NOT_CONFIGURED",
                    "未配置问答模型 API Key"));
        }
    }
}
