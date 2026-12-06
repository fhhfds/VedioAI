package com.vedioai.server.highlight.dto;

public record HighlightExportView(
        String exportId,
        String mediaId,
        long revision,
        String status,
        String stage,
        int itemCount,
        String fileName,
        Long sizeBytes,
        String failureCode,
        String failureMessage,
        boolean downloadable,
        String createdAt,
        String updatedAt) {
}