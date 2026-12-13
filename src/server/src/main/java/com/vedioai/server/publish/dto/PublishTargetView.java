package com.vedioai.server.publish.dto;

public record PublishTargetView(
        String targetId,
        String name,
        String type,
        boolean enabled,
        String createdAt) {
}