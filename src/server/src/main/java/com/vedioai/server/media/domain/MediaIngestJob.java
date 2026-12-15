package com.vedioai.server.media.domain;

public record MediaIngestJob(
        long id,
        String jobUid,
        long mediaId,
        String mediaUid,
        String ownerId,
        long uploadSessionId,
        String uploadUid,
        long expectedSizeBytes,
        int totalParts,
        long inputMediaVersion,
        int attemptNo,
        int maxAttempts,
        long fenceToken,
        long queueWaitMs) {
}