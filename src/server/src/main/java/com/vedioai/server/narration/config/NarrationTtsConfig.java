package com.vedioai.server.narration.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.tts.CachedNarrationTts;
import com.vedioai.server.narration.tts.NarrationTts;
import com.vedioai.server.narration.tts.SiliconFlowNarrationTts;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NarrationTtsConfig {

    @Bean
    public NarrationTts narrationTts(
            NarrationProperties properties,
            AnalysisProperties analysisProperties,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient,
            TtsCacheRepository cacheRepository,
            FileStore fileStore,
            MeterRegistry meterRegistry) {

        NarrationTts delegate = new SiliconFlowNarrationTts(
                properties, analysisProperties, objectMapper, httpClient);
        if (!properties.isTtsCacheEnabled()) {
            return delegate;
        }
        return new CachedNarrationTts(
                delegate, cacheRepository, fileStore, properties, meterRegistry);
    }
}