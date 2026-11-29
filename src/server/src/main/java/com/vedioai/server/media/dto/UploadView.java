package com.vedioai.server.media.dto;

import java.util.List;

public record UploadView(
        String uploadId,
        String status,
        long sizeBytes,
        int chunkSizeBytes,
        int totalParts,
        int maxConcurrentParts,
        String expiresAt,
        List<ReceivedPartView> receivedParts,
        UploadResultView result) {
}