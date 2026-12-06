package com.vedioai.server.narration.domain;

public record NarrationScriptInput(
        String displayName,
        long durationMs,
        String transcript,
        String summary) {
}