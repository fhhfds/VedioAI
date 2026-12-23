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

    public Optional<MediaTranscript> findReady(long mediaId) {
        List<TranscriptHeader> headers = jdbcTemplate.query(
                """
                SELECT media_id, owner_id, asr_model, language, status, full_text, duration_ms
                FROM media_transcript
                WHERE media_id = ? AND status = 'READY'
                """,
                (rs, rowNum) -> header(rs),
                mediaId);
        if (headers.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(attachSegments(headers.get(0)));
    }

    public Optional<MediaTranscript> findReady(String ownerId, long mediaId) {
        List<TranscriptHeader> headers = jdbcTemplate.query(
                """
                SELECT media_id, owner_id, asr_model, language, status, full_text, duration_ms
                FROM media_transcript
                WHERE owner_id = ? AND media_id = ? AND status = 'READY'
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
                SELECT full_text
                FROM media_transcript
                WHERE owner_id = ? AND media_id = ? AND status = 'READY'
                  AND full_text IS NOT NULL AND full_text <> ''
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

    @Transactional
    public boolean tryClaimRunning(
            long mediaId,
            String ownerId,
            String asrModel,
            Long durationMs) {

        int inserted = jdbcTemplate.update(
                """
                INSERT IGNORE INTO media_transcript
                    (media_id, owner_id, asr_model, status, duration_ms)
                VALUES (?, ?, ?, 'RUNNING', ?)
                """,
                mediaId,
                ownerId,
                asrModel,
                durationMs);
        if (inserted == 1) {
            return true;
        }
        int reclaimed = jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET status = 'RUNNING',
                    asr_model = ?,
                    duration_ms = COALESCE(?, duration_ms),
                    failure_message = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ?
                  AND (status IN ('PENDING', 'FAILED')
                       OR (status = 'RUNNING'
                           AND updated_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)))
                """,
                asrModel,
                durationMs,
                mediaId);
        return reclaimed == 1;
    }

    @Transactional
    public void saveReady(
            long mediaId,
            String ownerId,
            String asrModel,
            String language,
            String fullText,
            Long durationMs,
            List<TranscriptSegment> segments) {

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
                WHERE media_id = ?
                """,
                asrModel,
                language,
                fullText,
                safeSegments.size(),
                durationMs,
                mediaId);
        if (updated == 0) {
            jdbcTemplate.update(
                    """
                    INSERT INTO media_transcript
                        (media_id, owner_id, asr_model, language, status,
                         full_text, segment_count, duration_ms)
                    VALUES (?, ?, ?, ?, 'READY', ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        asr_model = VALUES(asr_model),
                        language = VALUES(language),
                        status = 'READY',
                        full_text = VALUES(full_text),
                        segment_count = VALUES(segment_count),
                        duration_ms = COALESCE(VALUES(duration_ms), duration_ms),
                        failure_message = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    """,
                    mediaId,
                    ownerId,
                    asrModel,
                    language,
                    fullText,
                    safeSegments.size(),
                    durationMs);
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
    }

    public void markFailed(long mediaId, String failureMessage) {
        String safeMessage = failureMessage == null
                ? null
                : (failureMessage.length() > 500
                        ? failureMessage.substring(0, 500)
                        : failureMessage);
        jdbcTemplate.update(
                """
                UPDATE media_transcript
                SET status = 'FAILED',
                    failure_message = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND status = 'RUNNING'
                """,
                safeMessage,
                mediaId);
    }

    public void releaseEmptyClaim(long mediaId) {
        jdbcTemplate.update(
                "DELETE FROM media_transcript WHERE media_id = ? AND status = 'RUNNING'",
                mediaId);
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
