package com.vedioai.server.publish.domain;

public record PublishPayload(
        String ownerId,
        String batchUid,
        String rowKey,
        String artifactId,
        String objectKey,
        String fileName,
        String kind,
        String mediaName,
        String contentType,
        long sizeBytes) {
}