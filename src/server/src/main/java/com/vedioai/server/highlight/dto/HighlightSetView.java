package com.vedioai.server.highlight.dto;

import java.util.List;

public record HighlightSetView(
        String mediaId,
        long revision,
        List<HighlightItemView> items) {
}