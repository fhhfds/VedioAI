package com.vedioai.server.narration.dto;

public record NarrationSegmentView(
        String segmentId,
        long startMs,
        long endMs,
        String text) {
}