package com.vedioai.server.narration.repository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TtsCacheRepository {

    private final JdbcTemplate jdbcTemplate;

    public TtsCacheRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<TtsCacheEntry> findByHash(String contentSha256) {
        List<TtsCacheEntry> rows = jdbcTemplate.query(
                """
                SELECT content_sha256, object_key, size_bytes, hit_count
                FROM tts_audio_cache
                WHERE content_sha256 = ?
                """,
                (rs, rowNum) -> new TtsCacheEntry(
                        rs.getString("content_sha256"),
                        rs.getString("object_key"),
                        rs.getLong("size_bytes"),
                        rs.getLong("hit_count")),
                contentSha256);
        return rows.stream().findFirst();
    }

    public void insertIgnore(
            String contentSha256,
            String ttsModel,
            String voice,
            double speed,
            String objectKey,
            long sizeBytes,
            Long durationMs) {

        BigDecimal scaledSpeed = BigDecimal.valueOf(speed).setScale(2, RoundingMode.HALF_UP);
        jdbcTemplate.update(
                """
                INSERT IGNORE INTO tts_audio_cache
                    (content_sha256, tts_model, voice, speed, object_key, size_bytes, duration_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                contentSha256,
                truncate(ttsModel, 128),
                truncate(voice, 64),
                scaledSpeed,
                objectKey,
                sizeBytes,
                durationMs);
    }

    public void recordHit(String contentSha256) {
        jdbcTemplate.update(
                """
                UPDATE tts_audio_cache
                SET hit_count = hit_count + 1,
                    last_hit_at = UTC_TIMESTAMP(3)
                WHERE content_sha256 = ?
                """,
                contentSha256);
    }

    public void deleteByHash(String contentSha256) {
        jdbcTemplate.update(
                "DELETE FROM tts_audio_cache WHERE content_sha256 = ?",
                contentSha256);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    public record TtsCacheEntry(
            String contentSha256,
            String objectKey,
            long sizeBytes,
            long hitCount) {
    }
}
