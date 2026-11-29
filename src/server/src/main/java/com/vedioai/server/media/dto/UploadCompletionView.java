package com.vedioai.server.media.dto;

public record UploadCompletionView(
        String uploadId,
        String status,
        String mediaId,
        String jobId) {
}