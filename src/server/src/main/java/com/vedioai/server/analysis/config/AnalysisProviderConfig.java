package com.vedioai.server.analysis.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.domain.AnalysisProvider;
import com.vedioai.server.analysis.provider.LocalAnalysisProvider;
import com.vedioai.server.analysis.provider.OpenAiAnalysisProvider;
import com.vedioai.server.common.http.ExternalHttpClient;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AnalysisProviderConfig {

    @Bean
    public ObjectMapper analysisObjectMapper() {
        return new ObjectMapper();
    }

    @Bean
    public AnalysisProvider analysisProvider(
            AnalysisProperties properties,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient) {

        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            return new LocalAnalysisProvider();
        }
        return new OpenAiAnalysisProvider(properties, objectMapper, httpClient);
    }
}