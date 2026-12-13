package com.vedioai.server.publish.dto;

public record PublishItemView(
        String rowKey,
        String artifactId,
        String fileName,
        String status,
        String remoteId,
        String receipt,
        String lastError,
        int attemptNo) {
}