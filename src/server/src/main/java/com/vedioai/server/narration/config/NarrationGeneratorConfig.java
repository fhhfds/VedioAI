package com.vedioai.server.narration.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.narration.generator.LocalNarrationScriptGenerator;
import com.vedioai.server.narration.generator.NarrationScriptGenerator;
import com.vedioai.server.narration.generator.OpenAiNarrationScriptGenerator;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NarrationGeneratorConfig {

    @Bean
    public NarrationScriptGenerator narrationScriptGenerator(
            NarrationProperties properties,
            AnalysisProperties analysisProperties,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient) {

        if (analysisProperties.getApiKey() == null
                || analysisProperties.getApiKey().isBlank()) {
            return new LocalNarrationScriptGenerator(properties);
        }
        return new OpenAiNarrationScriptGenerator(analysisProperties, objectMapper, httpClient);
    }
}