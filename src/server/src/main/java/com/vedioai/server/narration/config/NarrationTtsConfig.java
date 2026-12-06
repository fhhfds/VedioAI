package com.vedioai.server.narration.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.narration.tts.NarrationTts;
import com.vedioai.server.narration.tts.SiliconFlowNarrationTts;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NarrationTtsConfig {

    @Bean
    public NarrationTts narrationTts(
            NarrationProperties properties,
            AnalysisProperties analysisProperties,
            ObjectMapper objectMapper) {

        return new SiliconFlowNarrationTts(properties, analysisProperties, objectMapper);
    }
}