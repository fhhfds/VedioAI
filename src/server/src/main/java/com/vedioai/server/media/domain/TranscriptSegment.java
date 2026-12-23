package com.vedioai.server.media.domain;

public record TranscriptSegment(
        int seqNo,
        long startMs,
        long endMs,
        String text) {
}
