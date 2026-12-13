package com.vedioai.server.publish.dto;

import java.util.List;

public record PublishBatchView(
        String batchId,
        String targetId,
        String targetName,
        String status,
        int itemCount,
        String failureMessage,
        List<PublishItemView> items,
        String createdAt,
        String updatedAt,
        String finishedAt) {
}