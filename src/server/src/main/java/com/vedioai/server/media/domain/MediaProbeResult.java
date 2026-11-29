package com.vedioai.server.media.domain;

public record MediaProbeResult(
        long durationMs,
        String container,
        String videoCodec,
        String audioCodec,
        Integer width,
        Integer height) {
}