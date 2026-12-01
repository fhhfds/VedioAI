package com.vedioai.server.media.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.exception.MediaApiException;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class PlaybackTicketService {

    private static final String VERSION = "v1";

    private final byte[] key;
    private final String keyId;

    public PlaybackTicketService(MediaProperties properties) {
        MediaProperties.Ticket ticket = properties.getTicket();
        this.keyId = ticket.getKeyId();
        try {
            this.key = Base64.getDecoder().decode(ticket.getKeyBase64().trim());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("media ticket key is not valid Base64", exception);
        }
        if (key.length != 32) {
            throw new IllegalStateException("media ticket key must decode to 32 bytes");
        }
    }

    public String issue(
            String mediaId,
            String ownerId,
            long authVersion,
            String sessionUid,
            long fileAssetId,
            Instant expiresAt) {

        String payload = String.join("|",
                VERSION,
                keyId,
                mediaId,
                ownerId,
                String.valueOf(authVersion),
                sessionUid,
                String.valueOf(fileAssetId),
                String.valueOf(expiresAt.getEpochSecond()));
        String encoded = base64(payload.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + base64(hmac(encoded));
    }

    public Claims parse(String token) {
        if (token == null || token.isBlank()) {
            throw invalid();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 2) {
            throw invalid();
        }
        byte[] expected = hmac(parts[0]);
        byte[] actual;
        try {
            actual = Base64.getUrlDecoder().decode(parts[1]);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            throw invalid();
        }

        String[] fields;
        try {
            fields = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8)
                    .split("\\|", -1);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
        if (fields.length != 8 || !VERSION.equals(fields[0]) || !keyId.equals(fields[1])) {
            throw invalid();
        }

        Instant expiresAt;
        long authVersion;
        long fileAssetId;
        try {
            authVersion = Long.parseLong(fields[4]);
            fileAssetId = Long.parseLong(fields[6]);
            expiresAt = Instant.ofEpochSecond(Long.parseLong(fields[7]));
        } catch (NumberFormatException exception) {
            throw invalid();
        }
        if (expiresAt.isBefore(Instant.now())) {
            throw new MediaApiException(
                    HttpStatus.FORBIDDEN, "PLAYBACK_TICKET_EXPIRED", "播放票据已过期");
        }
        return new Claims(
                fields[2], fields[3], authVersion, fields[5], fileAssetId, expiresAt);
    }

    private byte[] hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", exception);
        }
    }

    private static String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static MediaApiException invalid() {
        return new MediaApiException(
                HttpStatus.FORBIDDEN, "PLAYBACK_TICKET_INVALID", "播放票据无效");
    }

    public record Claims(
            String mediaId,
            String ownerId,
            long authVersion,
            String sessionUid,
            long fileAssetId,
            Instant expiresAt) {
    }
}