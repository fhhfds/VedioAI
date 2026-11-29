package com.vedioai.server.media.domain;

import java.time.Instant;

public record UploadSession(
        long id,
        String uploadUid,
        String ownerId,
        String originalName,
        long expectedSizeBytes,
        int chunkSizeBytes,
        int totalParts,
        int receivedPartCount,
        long receivedBytes,
        String status,
        long version,
        Instant expiresAt) {
}