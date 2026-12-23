package com.vedioai.server.media.service;

import java.util.List;

import com.vedioai.server.media.domain.TranscriptSegment;

/**
 * Port for extracting timestamped ASR transcripts from stored media assets.
 */
public interface AsrTranscriptionPort {

    boolean isEnabled();

    String modelName();

    TranscriptPayload transcribeDetailed(String objectKey, Long durationMs);

    record TranscriptPayload(
            String fullText,
            String language,
            List<TranscriptSegment> segments) {
    }
}
