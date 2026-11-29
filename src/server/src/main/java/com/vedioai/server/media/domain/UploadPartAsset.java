package com.vedioai.server.media.domain;

public record UploadPartAsset(
        int partNo,
        long sizeBytes,
        String sha256,
        String objectKey) {
}