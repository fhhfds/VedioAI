package com.vedioai.server.narration.domain;

public record NarrationSegment(
        String segmentId,
        long startMs,
        long endMs,
        String text) {
}