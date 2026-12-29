package com.vedioai.server.media.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class MediaTranscriptRepository {

    private final JdbcTemplate jdbcTemplate;

    public MediaTranscriptRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<MediaTranscript> findReady(String ownerId, long mediaId) {
        List<TranscriptHeader> headers = jdbcTemplate.query(
                """
                SELECT t.media_id, t.owner_id, t.asr_model, t.language, t.status,
                       t.full_text, t.duration_ms
                FROM media_transcript t
                JOIN media m ON m.id = t.media_id
                WHERE t.owner_id = ? AND t.media_id = ? AND t.status = 'READY'
                  AND m.status <> 'DELETED'
                """,
                (rs, rowNum) -> header(rs),
                ownerId,
                mediaId);
        if (headers.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(attachSegments(headers.get(0)));
    }

    public Optional<String> findReadyText(String ownerId, long mediaId) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT t.full_text
                FROM media_transcript t
                JOIN media m ON m.id = t.media_id
                WHERE t.owner_id = ? AND t.media_id = ? AND t.status = 'READY'
                  AND t.full_text IS NOT NULL AND t.full_text <> ''
                  AND m.status <> 'DELETED'
                """,
                (rs, rowNum) -> rs.getString("full_text"),
                ownerId,
                mediaId);
        return rows.stream().findFirst();
    }

    public List<TranscriptSegment> findSegments(long mediaId) {
        return jdbcTemplate.query(
                """
                SELECT seq_no, start_ms, end_ms, text
                FROM media_transcript_segment
                WHERE media_id = ?
                ORDER BY seq_no
                """,
                (rs, rowNum) -> new TranscriptSegment(
                        rs.getInt("seq_no"),
                        rs.getLong("start_ms"),
                        rs.getLong("end_ms"),
                        rs.getString("text")),
                mediaId);
    }

    /**
     * Atomically claims the media transcript for ASR execution and returns its fencing token.
     * Empty means another worker holds an active claim or the media is not READY.
     */
    @Transactional
    public Optional<Long> tryClaimRunning(
            long mediaId,
            String ownerId,
            String asrModel,
            Long durationMs) {

        List<String> statuses = jdbcTemplate.query(
                "SELECT status FROM media WHERE id = ? AND owner_id = ? FOR SHARE",
                (rs, rowNum) -> rs.getString("status"),
                mediaId,
                ownerId);
        if (statuses.isEmpty() || !"READY".equals(statuses.get(0))) {
            return Optional.empty();
        }

        int inserted = jdbcTemplate.update(
                """
                INSERT IGNORE INTO media_transcript
                    (media_id, owner_id, asr_model, status, duration_ms, claim_fence_token)
                VALUES (?, ?, ?, 'RUNNING', ?, 1)
                """,
                mediaId,
                ownerId,
                asrModel,
                durationMs);
        if (inserted == 1) {
            return Optional.of(1L);
        }

        int reclaimed = jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET status = 'RUNNING',
                    asr_model = ?,
                    duration_ms = COALESCE(?, duration_ms),
                    failure_message = NULL,
                    claim_fence_token = claim_fence_token + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND owner_id = ?
                  AND (status IN ('PENDING', 'FAILED')
                       OR (status = 'RUNNING'
                           AND updated_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)))
                """,
                asrModel,
                durationMs,
                mediaId,
                ownerId);
        if (reclaimed != 1) {
            return Optional.empty();
        }
        List<Long> tokens = jdbcTemplate.query(
                "SELECT claim_fence_token FROM media_transcript WHERE media_id = ?",
                (rs, rowNum) -> rs.getLong("claim_fence_token"),
                mediaId);
        return tokens.stream().findFirst();
    }

    public boolean renewClaim(String ownerId, long mediaId, long fenceToken) {
        return jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND owner_id = ? AND status = 'RUNNING'
                  AND claim_fence_token = ?
                """,
                mediaId,
                ownerId,
                fenceToken) == 1;
    }

    @Transactional
    public boolean saveReady(
            long mediaId,
            String ownerId,
            String asrModel,
            String language,
            String fullText,
            Long durationMs,
            List<TranscriptSegment> segments,
            long fenceToken) {

        List<String> statuses = jdbcTemplate.query(
                "SELECT status FROM media WHERE id = ? AND owner_id = ? FOR SHARE",
                (rs, rowNum) -> rs.getString("status"),
                mediaId,
                ownerId);
        if (statuses.isEmpty() || "DELETED".equals(statuses.get(0))) {
            return false;
        }

        List<TranscriptSegment> safeSegments = segments == null ? List.of() : segments;
        int updated = jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET asr_model = ?,
                    language = ?,
                    status = 'READY',
                    full_text = ?,
                    segment_count = ?,
                    duration_ms = COALESCE(?, duration_ms),
                    failure_message = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND owner_id = ? AND status = 'RUNNING'
                  AND claim_fence_token = ?
                """,
                asrModel,
                language,
                fullText,
                safeSegments.size(),
                durationMs,
                mediaId,
                ownerId,
                fenceToken);
        if (updated != 1) {
            return false;
        }

        jdbcTemplate.update("DELETE FROM media_transcript_segment WHERE media_id = ?", mediaId);
        if (!safeSegments.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    INSERT INTO media_transcript_segment
                        (media_id, seq_no, start_ms, end_ms, text)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    safeSegments.stream()
                            .map(segment -> new Object[] {
                                    mediaId,
                                    segment.seqNo(),
                                    Math.max(0L, segment.startMs()),
                                    Math.max(Math.max(0L, segment.startMs()), segment.endMs()),
                                    segment.text()
                            })
                            .toList());
        }
        return true;
    }

    public boolean markFailed(
            long mediaId,
            String ownerId,
            long fenceToken,
            String failureMessage) {

        String safeMessage = failureMessage == null
                ? null
                : (failureMessage.length() > 500
                        ? failureMessage.substring(0, 500)
                        : failureMessage);
        return jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET status = 'FAILED',
                    failure_message = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND owner_id = ? AND status = 'RUNNING'
                  AND claim_fence_token = ?
                """,
                safeMessage,
                mediaId,
                ownerId,
                fenceToken) == 1;
    }

    @Transactional
    public boolean releaseEmptyClaim(long mediaId, String ownerId, long fenceToken) {
        List<Long> ids = jdbcTemplate.query(
                """
                SELECT id FROM media_transcript
                WHERE media_id = ? AND owner_id = ? AND status = 'RUNNING'
                  AND claim_fence_token = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getLong("id"),
                mediaId,
                ownerId,
                fenceToken);
        if (ids.isEmpty()) {
            return false;
        }
        jdbcTemplate.update("DELETE FROM media_transcript_segment WHERE media_id = ?", mediaId);
        jdbcTemplate.update("DELETE FROM media_transcript WHERE id = ?", ids.get(0));
        return true;
    }

    public boolean isMediaReady(String ownerId, long mediaId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM media
                WHERE id = ? AND owner_id = ? AND status = 'READY'
                """,
                Integer.class,
                mediaId,
                ownerId);
        return count != null && count > 0;
    }

    public boolean isClaimActive(String ownerId, long mediaId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM media_transcript t
                JOIN media m ON m.id = t.media_id
                WHERE t.media_id = ? AND t.owner_id = ? AND t.status = 'RUNNING'
                  AND t.updated_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)
                  AND m.status <> 'DELETED'
                """,
                Integer.class,
                mediaId,
                ownerId);
        return count != null && count > 0;
    }

    @Transactional
    public void deleteForMedia(long mediaId) {
        jdbcTemplate.update("DELETE FROM media_transcription_job WHERE media_id = ?", mediaId);
        jdbcTemplate.update("""
                UPDATE analysis_run SET status = 'FAILED', stage = 'FAILED', failure_code = 'MEDIA_NOT_READY',
                  failure_message = '素材尚未就绪', finished_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND status = 'QUEUED' AND stage = 'WAITING_TRANSCRIPT'
                """, mediaId);
        jdbcTemplate.update("DELETE FROM media_transcript_segment WHERE media_id = ?", mediaId);
        jdbcTemplate.update("DELETE FROM media_transcript WHERE media_id = ?", mediaId);
    }

    private MediaTranscript attachSegments(TranscriptHeader header) {
        List<TranscriptSegment> segments = findSegments(header.mediaId());
        return new MediaTranscript(
                header.mediaId(),
                header.ownerId(),
                header.asrModel(),
                header.language(),
                header.status(),
                header.fullText(),
                segments,
                header.durationMs());
    }

    private static TranscriptHeader header(ResultSet rs) throws SQLException {
        long duration = rs.getLong("duration_ms");
        Long durationMs = rs.wasNull() ? null : duration;
        return new TranscriptHeader(
                rs.getLong("media_id"),
                rs.getString("owner_id"),
                rs.getString("asr_model"),
                rs.getString("language"),
                rs.getString("status"),
                rs.getString("full_text"),
                durationMs);
    }

    private record TranscriptHeader(
            long mediaId,
            String ownerId,
            String asrModel,
            String language,
            String status,
            String fullText,
            Long durationMs) {
    }
}
