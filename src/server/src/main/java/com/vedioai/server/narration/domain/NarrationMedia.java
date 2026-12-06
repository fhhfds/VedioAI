package com.vedioai.server.narration.domain;

public record NarrationMedia(
        long id,
        String mediaUid,
        String displayName,
        long durationMs,
        String status,
        String objectKey,
        String audioCodec) {
}