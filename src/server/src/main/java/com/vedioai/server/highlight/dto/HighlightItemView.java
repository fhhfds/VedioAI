package com.vedioai.server.highlight.dto;

public record HighlightItemView(
        String itemId,
        long startMs,
        long endMs,
        String title,
        String status) {
}