package com.vedioai.server.narration.dto;

public record NarrationRenderView(
        String renderId,
        String projectId,
        String mediaId,
        long revision,
        String status,
        String stage,
        int segmentCount,
        String fileName,
        Long sizeBytes,
        String failureCode,
        String failureMessage,
        boolean downloadable,
        String createdAt,
        String updatedAt) {
}