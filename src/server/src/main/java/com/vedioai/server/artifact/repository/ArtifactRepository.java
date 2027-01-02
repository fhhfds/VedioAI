package com.vedioai.server.artifact.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ArtifactRepository {
    private static final String SCOPES = """
            FROM artifact a LEFT JOIN media m ON m.id = a.media_id
            LEFT JOIN study_workspace w ON w.id = a.workspace_id
            """;

    private final JdbcTemplate jdbcTemplate;

    public ArtifactRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void register(
            String ownerId,
            long mediaId,
            String kind,
            String sourceType,
            String sourceUid,
            String objectKey,
            String contentType,
            String fileName,
            long sizeBytes,
            Timestamp retainUntil) {

        insert(ownerId, mediaId, null, kind, sourceType, sourceUid, objectKey, contentType, fileName, sizeBytes, retainUntil);
    }

    public String registerCourseAudio(String ownerId, long workspaceId, String sourceUid, String objectKey,
            String fileName, long sizeBytes, Timestamp retainUntil) {
        insert(ownerId, null, workspaceId, "AUDIO_MP3", "STUDY_AUDIO", sourceUid,
                objectKey, "audio/mpeg", fileName, sizeBytes, retainUntil);
        return jdbcTemplate.queryForObject("""
                SELECT artifact_uid FROM artifact WHERE owner_id = ? AND source_type = 'STUDY_AUDIO' AND source_uid = ?
                """, String.class, ownerId, sourceUid);
    }

    public String registerCourseNote(String ownerId, long workspaceId, String sourceUid, String objectKey,
            String fileName, long sizeBytes, Timestamp retainUntil) {
        insert(ownerId, null, workspaceId, "STUDY_NOTE_MD", "STUDY_NOTE", sourceUid,
                objectKey, "text/markdown; charset=utf-8", fileName, sizeBytes, retainUntil);
        return jdbcTemplate.queryForObject("""
                SELECT artifact_uid FROM artifact WHERE owner_id = ? AND source_type = 'STUDY_NOTE' AND source_uid = ?
                """, String.class, ownerId, sourceUid);
    }

    private void insert(String ownerId, Long mediaId, Long workspaceId, String kind, String sourceType, String sourceUid,
            String objectKey, String contentType, String fileName, long sizeBytes, Timestamp retainUntil) {

        jdbcTemplate.update(
                """
                INSERT INTO artifact
                    (artifact_uid, owner_id, media_id, workspace_id, kind, source_type, source_uid,
                     object_key, content_type, file_name, size_bytes, status,
                     retain_until, cleanup_state)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?, 'NONE')
                ON DUPLICATE KEY UPDATE artifact_uid = artifact_uid
                """,
                "art_" + UUID.randomUUID().toString().replace("-", ""),
                ownerId,
                mediaId,
                workspaceId,
                kind,
                sourceType,
                sourceUid,
                objectKey,
                contentType,
                fileName,
                sizeBytes,
                retainUntil);
    }

    public Optional<ArtifactRow> find(String ownerId, String artifactUid) {
        List<ArtifactRow> rows = jdbcTemplate.query(
                """
                SELECT a.id, a.artifact_uid, m.media_uid, m.display_name, w.workspace_uid, w.name AS workspace_name,
                       a.kind, a.source_type, a.source_uid, a.file_name,
                       a.size_bytes, a.content_type, a.status, a.version,
                       a.object_key, a.created_at
                """ + SCOPES + """
                WHERE a.owner_id = ? AND a.artifact_uid = ?
                """,
                (rs, rowNum) -> row(rs),
                ownerId,
                artifactUid);
        return rows.stream().findFirst();
    }

    public List<ArtifactRow> list(
            String ownerId,
            String kind,
            String mediaUid,
            String workspaceUid,
            int page,
            int pageSize) {

        List<Object> args = new ArrayList<>();
        String where = where(ownerId, kind, mediaUid, workspaceUid, args);
        args.add(pageSize);
        args.add((page - 1) * pageSize);
        return jdbcTemplate.query(
                """
                SELECT a.id, a.artifact_uid, m.media_uid, m.display_name, w.workspace_uid, w.name AS workspace_name,
                       a.kind, a.source_type, a.source_uid, a.file_name,
                       a.size_bytes, a.content_type, a.status, a.version,
                       a.object_key, a.created_at
                """ + SCOPES + where + """
                ORDER BY a.created_at DESC, a.id DESC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> row(rs),
                args.toArray());
    }

    public long count(String ownerId, String kind, String mediaUid, String workspaceUid) {
        List<Object> args = new ArrayList<>();
        String where = where(ownerId, kind, mediaUid, workspaceUid, args);
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) " + SCOPES + where,
                Long.class,
                args.toArray());
        return total == null ? 0 : total;
    }

    public int markDeleted(
            String ownerId,
            String artifactUid,
            long expectedVersion) {

        return jdbcTemplate.update(
                """
                UPDATE artifact
                SET status = 'DELETED', version = version + 1,
                    cleanup_state = 'QUEUED', cleanup_next_run_at = UTC_TIMESTAMP(3),
                    retain_until = NULL, updated_at = UTC_TIMESTAMP(3)
                WHERE owner_id = ? AND artifact_uid = ?
                  AND status = 'READY' AND version = ?
                """,
                ownerId,
                artifactUid,
                expectedVersion);
    }

    @Transactional
    public Optional<CleanupJob> claimNext() {
        List<ClaimCandidate> rows = jdbcTemplate.query(
                """
                SELECT a.id, a.artifact_uid, a.status, a.object_key,
                       a.cleanup_attempt_no, a.cleanup_fence_token
                FROM artifact a
                WHERE (a.status = 'READY'
                       AND a.retain_until IS NOT NULL
                       AND a.retain_until <= UTC_TIMESTAMP(3))
                   OR (a.status = 'DELETED'
                       AND a.cleanup_state IN ('QUEUED','FAILED')
                       AND (a.cleanup_next_run_at IS NULL
                            OR a.cleanup_next_run_at <= UTC_TIMESTAMP(3)))
                   OR (a.status = 'DELETED'
                       AND a.cleanup_state = 'RUNNING'
                       AND a.cleanup_lease_until IS NOT NULL
                       AND a.cleanup_lease_until < UTC_TIMESTAMP(3))
                ORDER BY a.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new ClaimCandidate(
                        rs.getLong("id"),
                        rs.getString("artifact_uid"),
                        rs.getString("status"),
                        rs.getString("object_key"),
                        rs.getInt("cleanup_attempt_no"),
                        rs.getLong("cleanup_fence_token")));
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        ClaimCandidate row = rows.get(0);
        int nextAttempt = row.cleanupAttemptNo() + 1;
        long nextFence = row.cleanupFenceToken() + 1;
        if ("READY".equals(row.status())) {
            if (hasActiveReference(row.id())) {
                jdbcTemplate.update(
                        """
                        UPDATE artifact
                        SET retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                            updated_at = UTC_TIMESTAMP(3)
                        WHERE id = ?
                        """,
                        row.id());
                return Optional.empty();
            }
            jdbcTemplate.update(
                    """
                    UPDATE artifact
                    SET status = 'DELETED', cleanup_state = 'RUNNING',
                        cleanup_attempt_no = ?,
                        cleanup_fence_token = ?,
                        cleanup_next_run_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 MINUTE),
                        cleanup_lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 MINUTE),
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    nextAttempt,
                    nextFence,
                    row.id());
        } else {
            jdbcTemplate.update(
                    """
                    UPDATE artifact
                    SET cleanup_state = 'RUNNING',
                        cleanup_attempt_no = ?,
                        cleanup_fence_token = ?,
                        cleanup_next_run_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 MINUTE),
                        cleanup_lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 MINUTE),
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    nextAttempt,
                    nextFence,
                    row.id());
        }
        return Optional.of(new CleanupJob(
                row.id(), row.artifactUid(), row.objectKey(), nextFence, nextAttempt));
    }

    public boolean markCleanupDone(long id, long fenceToken) {
        return jdbcTemplate.update(
                """
                UPDATE artifact
                SET cleanup_state = 'DONE', cleanup_error = NULL,
                    cleanup_lease_until = NULL, cleanup_next_run_at = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND cleanup_fence_token = ? AND cleanup_state = 'RUNNING'
                """,
                id,
                fenceToken) == 1;
    }

    public boolean markCleanupFailed(long id, long fenceToken, String message, int attemptNo) {
        int delayMinutes = Math.min(60, Math.max(5, attemptNo * 5));
        return jdbcTemplate.update(
                """
                UPDATE artifact
                SET cleanup_state = 'FAILED', cleanup_error = ?,
                    cleanup_lease_until = NULL,
                    cleanup_next_run_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? MINUTE),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND cleanup_fence_token = ? AND cleanup_state = 'RUNNING'
                """,
                message,
                delayMinutes,
                id,
                fenceToken) == 1;
    }

    public int cleanupAttempts(long id) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT cleanup_attempt_no FROM artifact WHERE id = ?",
                Integer.class,
                id);
        return value == null ? 0 : value;
    }

    private boolean hasActiveReference(long artifactId) {
        Long count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM artifact_ref
                WHERE artifact_id = ?
                  AND (retain_until IS NULL OR retain_until > UTC_TIMESTAMP(3))
                """,
                Long.class,
                artifactId);
        return count != null && count > 0;
    }

    private static String where(
            String ownerId,
            String kind,
            String mediaUid,
            String workspaceUid,
            List<Object> args) {

        StringBuilder where = new StringBuilder(
                "WHERE a.owner_id = ? AND a.status = 'READY'");
        args.add(ownerId);
        if (kind != null && !kind.isBlank()) {
            where.append(" AND a.kind = ?");
            args.add(kind);
        }
        if (mediaUid != null && !mediaUid.isBlank()) {
            where.append(" AND m.media_uid = ?");
            args.add(mediaUid);
        }
        if (workspaceUid != null && !workspaceUid.isBlank()) {
            where.append(" AND w.workspace_uid = ?");
            args.add(workspaceUid);
        }
        return where.toString();
    }

    private static ArtifactRow row(ResultSet rs) throws SQLException {
        return new ArtifactRow(
                rs.getLong("id"),
                rs.getString("artifact_uid"),
                rs.getString("media_uid"),
                rs.getString("display_name"),
                rs.getString("workspace_uid"),
                rs.getString("workspace_name"),
                rs.getString("kind"),
                rs.getString("source_type"),
                rs.getString("source_uid"),
                rs.getString("file_name"),
                rs.getLong("size_bytes"),
                rs.getString("content_type"),
                rs.getString("status"),
                rs.getLong("version"),
                rs.getString("object_key"),
                instant(rs.getTimestamp("created_at")));
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    public record ArtifactRow(
            long id,
            String artifactUid,
            String mediaUid,
            String mediaName,
            String workspaceUid,
            String workspaceName,
            String kind,
            String sourceType,
            String sourceUid,
            String fileName,
            long sizeBytes,
            String contentType,
            String status,
            long version,
            String objectKey,
            String createdAt) {
    }

    public record CleanupJob(
            long id,
            String artifactUid,
            String objectKey,
            long fenceToken,
            int attemptNo) {
    }

    private record ClaimCandidate(
            long id,
            String artifactUid,
            String status,
            String objectKey,
            int cleanupAttemptNo,
            long cleanupFenceToken) {
    }
}
