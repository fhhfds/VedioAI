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
                (rs, rowNum) -> entry(rs),
                contentSha256);
        return rows.stream().findFirst();
    }

    public boolean insertIgnore(
            String contentSha256,
            String ttsModel,
            String voice,
            double speed,
            String objectKey,
            long sizeBytes,
            Long durationMs) {

        BigDecimal scaledSpeed = BigDecimal.valueOf(speed).setScale(2, RoundingMode.HALF_UP);
        return jdbcTemplate.update(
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
                durationMs) == 1;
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

    public boolean deleteByHashAndObjectKey(String contentSha256, String objectKey) {
        return jdbcTemplate.update(
                "DELETE FROM tts_audio_cache WHERE content_sha256 = ? AND object_key = ?",
                contentSha256,
                objectKey) == 1;
    }

    public List<TtsCacheEntry> findOlderThan(long maxAgeSeconds, int limit) {
        return jdbcTemplate.query(
                """
                SELECT content_sha256, object_key, size_bytes, hit_count
                FROM tts_audio_cache
                WHERE last_hit_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL ? SECOND)
                ORDER BY last_hit_at ASC, id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> entry(rs),
                Math.max(0L, maxAgeSeconds),
                Math.max(1, limit));
    }

    public List<TtsCacheEntry> findOldest(int limit) {
        return jdbcTemplate.query(
                """
                SELECT content_sha256, object_key, size_bytes, hit_count
                FROM tts_audio_cache
                ORDER BY last_hit_at ASC, id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> entry(rs),
                Math.max(1, limit));
    }

    public long countEntries() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tts_audio_cache", Long.class);
        return count == null ? 0L : count;
    }

    private static TtsCacheEntry entry(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TtsCacheEntry(
                rs.getString("content_sha256"),
                rs.getString("object_key"),
                rs.getLong("size_bytes"),
                rs.getLong("hit_count"));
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
