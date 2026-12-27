package com.vedioai.server.artifact.dto;

public record ArtifactView(
        String artifactId,
        String mediaId,
        String mediaName,
        String workspaceId,
        String workspaceName,
        String kind,
        String sourceType,
        String sourceUid,
        String fileName,
        long sizeBytes,
        String contentType,
        String status,
        long version,
        boolean downloadable,
        String createdAt) {
}
