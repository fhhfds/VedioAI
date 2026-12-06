package com.vedioai.server.highlight.domain;

public record HighlightMedia(
        long id,
        String mediaUid,
        String displayName,
        long durationMs,
        String status,
        String objectKey) {
}