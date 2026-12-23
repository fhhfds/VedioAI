package com.vedioai.server.media.dto;

public record MediaFolderView(
        String folderId,
        String name,
        long mediaCount,
        String createdAt) {
}