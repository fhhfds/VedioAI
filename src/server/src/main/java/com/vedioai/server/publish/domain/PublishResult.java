package com.vedioai.server.publish.domain;

public record PublishResult(
        String status,
        String remoteId,
        String receipt,
        String error) {

    public static PublishResult sent(String remoteId, String receipt) {
        return new PublishResult("SENT", remoteId, receipt, null);
    }

    public static PublishResult failed(String error) {
        return new PublishResult("FAILED", null, null, error);
    }

    public static PublishResult unknown(String error) {
        return new PublishResult("UNKNOWN", null, null, error);
    }
}