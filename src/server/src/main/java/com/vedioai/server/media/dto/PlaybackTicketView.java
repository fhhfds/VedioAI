package com.vedioai.server.media.dto;

public record PlaybackTicketView(
        String mediaId,
        String delivery,
        String url,
        String expiresAt,
        boolean supportsRange) {
}