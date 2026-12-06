package com.vedioai.server.highlight.domain;

public record HighlightItem(
        String itemId,
        long startMs,
        long endMs,
        String title,
        String status) {
}