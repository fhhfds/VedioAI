package com.vedioai.server.media.domain;

import java.util.List;

public record MediaTranscript(
        long mediaId,
        String ownerId,
        String asrModel,
        String language,
        String status,
        String fullText,
        List<TranscriptSegment> segments,
        Long durationMs) {
}
