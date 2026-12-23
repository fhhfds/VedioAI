package com.vedioai.server.highlight.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.highlight.generator.HighlightCandidateGenerator;
import com.vedioai.server.highlight.generator.LocalHighlightCandidateGenerator;
import com.vedioai.server.highlight.generator.OpenAiHighlightCandidateGenerator;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class HighlightCandidateGeneratorConfig {

    @Bean
    public HighlightCandidateGenerator highlightCandidateGenerator(
            AnalysisProperties analysisProperties,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient) {

        if (analysisProperties.getApiKey() == null
                || analysisProperties.getApiKey().isBlank()) {
            return new LocalHighlightCandidateGenerator();
        }
        return new OpenAiHighlightCandidateGenerator(analysisProperties, objectMapper, httpClient);
    }
}