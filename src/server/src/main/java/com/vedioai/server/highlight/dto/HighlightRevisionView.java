package com.vedioai.server.highlight.dto;

import java.util.List;

public record HighlightRevisionView(
        String revisionId,
        int revisionNo,
        int itemCount,
        List<HighlightItemView> items,
        String createdAt) {
}