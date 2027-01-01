package com.vedioai.server.media.service;

import java.util.List;

import com.vedioai.server.media.domain.TranscriptSegment;

/**
 * Port for extracting timestamped ASR transcripts from stored media assets.
 */
public interface AsrTranscriptionPort {

    boolean isEnabled();

    default String providerName() { return "siliconflow"; }

    String modelName();

    TranscriptPayload transcribeDetailed(String objectKey, Long durationMs);

    default WindowResult transcribeWindow(String objectKey, long startMs, long durationMs,
            String requestId, Runnable beforeSend) {
        throw new UnsupportedOperationException("Segmented ASR is unavailable");
    }

    record WindowResult(TranscriptPayload payload, String providerTraceId, Long billedMs) { }

    final class WindowFailure extends RuntimeException {
        private final String code;
        private final Integer retryAfterSeconds;
        private final String providerTraceId;

        public WindowFailure(String code, Integer retryAfterSeconds, String providerTraceId) {
            super(code);
            this.code = code;
            this.retryAfterSeconds = retryAfterSeconds;
            this.providerTraceId = providerTraceId;
        }

        public String code() { return code; }
        public Integer retryAfterSeconds() { return retryAfterSeconds; }
        public String providerTraceId() { return providerTraceId; }
    }

    record TranscriptPayload(
            String fullText,
            String language,
            List<TranscriptSegment> segments) {
    }
}
