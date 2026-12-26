package com.vedioai.server.common.mq;

public record MqJobMessage(
        String eventId,
        String jobType,
        String jobId) {
}