package com.vedioai.server.narration.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.vedioai.server.narration.domain.NarrationMedia;
import com.vedioai.server.narration.domain.NarrationSegment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class NarrationRepository {

    private static final int LEASE_SECONDS = 900;

    private final JdbcTemplate jdbcTemplate;

    public NarrationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<NarrationMedia> findMedia(String ownerId, String mediaUid) {
        List<NarrationMedia> rows = jdbcTemplate.query(
                """
                SELECT m.id, m.media_uid, m.display_name, m.duration_ms, m.status,
                       fa.object_key, m.audio_codec
                FROM media m
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE m.media_uid = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> new NarrationMedia(
                        rs.getLong("id"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getString("status"),
                        rs.getString("object_key"),
                        rs.getString("audio_codec")),
                mediaUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public Optional<ProjectRow> findProject(String ownerId, String mediaUid) {
        List<ProjectRow> rows = jdbcTemplate.query(
                """
                SELECT p.project_uid, m.media_uid, p.status, p.revision, p.voice,
                       p.speed, p.ducking_db, p.script_source, p.script_note,
                       p.script_error, p.created_at, p.updated_at
                FROM narration_project p
                JOIN media m ON m.id = p.media_id
                WHERE p.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> projectRow(rs),
                ownerId,
                mediaUid);
        return rows.stream().findFirst();
    }

    public Optional<ProjectRow> findProjectByUid(String ownerId, String projectUid) {
        List<ProjectRow> rows = jdbcTemplate.query(
                """
                SELECT p.project_uid, m.media_uid, p.status, p.revision, p.voice,
                       p.speed, p.ducking_db, p.script_source, p.script_note,
                       p.script_error, p.created_at, p.updated_at
                FROM narration_project p
                JOIN media m ON m.id = p.media_id
                WHERE p.owner_id = ? AND p.project_uid = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> projectRow(rs),
                ownerId,
                projectUid);
        return rows.stream().findFirst();
    }

    public long projectId(String ownerId, String projectUid) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM narration_project WHERE owner_id = ? AND project_uid = ?",
                Long.class,
                ownerId,
                projectUid);
        return id == null ? -1 : id;
    }

    public ProjectRow ensureProject(String ownerId, long mediaId) {
        String projectUid = "nar_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO narration_project
                    (project_uid, owner_id, media_id, status, revision)
                VALUES (?, ?, ?, 'DRAFT', 0)
                ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)
                """,
                projectUid,
                ownerId,
                mediaId);
        return jdbcTemplate.query(
                """
                SELECT p.project_uid, m.media_uid, p.status, p.revision, p.voice,
                       p.speed, p.ducking_db, p.script_source, p.script_note,
                       p.script_error, p.created_at, p.updated_at
                FROM narration_project p
                JOIN media m ON m.id = p.media_id
                WHERE p.owner_id = ? AND p.media_id = ?
                """,
                (rs, rowNum) -> projectRow(rs),
                ownerId,
                mediaId).stream().findFirst().orElseThrow();
    }

    public List<NarrationSegment> segments(long projectId) {
        return jdbcTemplate.query(
                """
                SELECT segment_uid, start_ms, end_ms, text
                FROM narration_segment
                WHERE project_id = ?
                ORDER BY start_ms, id
                """,
                (rs, rowNum) -> new NarrationSegment(
                        rs.getString("segment_uid"),
                        rs.getLong("start_ms"),
                        rs.getLong("end_ms"),
                        rs.getString("text")),
                projectId);
    }

    @Transactional
    public long saveProject(
            long projectId,
            long expectedRevision,
            String voice,
            double speed,
            int duckingDb,
            List<NarrationSegment> segments,
            String status) {

        int updated = jdbcTemplate.update(
                """
                UPDATE narration_project
                SET revision = revision + 1,
                    voice = ?, speed = ?, ducking_db = ?, status = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND revision = ?
                  AND status NOT IN ('QUEUED','GENERATING')
                """,
                voice,
                speed,
                duckingDb,
                status,
                projectId,
                expectedRevision);
        if (updated != 1) {
            return -1;
        }
        replaceSegments(projectId, segments);
        return expectedRevision + 1;
    }

    public boolean requestGeneration(String ownerId, String projectUid) {
        return jdbcTemplate.update(
                """
                UPDATE narration_project
                SET status = 'QUEUED', script_error = NULL,
                    attempt_no = 0, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE owner_id = ? AND project_uid = ?
                  AND status NOT IN ('QUEUED','GENERATING')
                """,
                ownerId,
                projectUid) == 1;
    }

    @Transactional
    public Optional<ProjectJob> claimProject() {
        return claimProject(null, null);
    }

    @Transactional
    public Optional<ProjectJob> claimProjectByUid(String projectUid, String eventUid) {
        return claimProject(projectUid, eventUid);
    }

    private Optional<ProjectJob> claimProject(String projectUid, String eventUid) {
        String uidCondition = projectUid == null ? "" : " AND p.project_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND p.status = 'QUEUED' AND (p.mq_event_uid IS NULL OR p.mq_event_uid = ?)";
        }
        Object[] claimArgs = eventUid == null ? new Object[] { projectUid } : new Object[] { projectUid, eventUid };
        String sql = """
                SELECT p.id, p.project_uid, p.owner_id, p.media_id, p.status,
                       p.revision, p.voice, p.speed, p.ducking_db,
                       p.attempt_no, p.max_attempts, p.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, p.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       m.media_uid, m.display_name, m.duration_ms
                FROM narration_project p
                JOIN media m ON m.id = p.media_id
                WHERE ((p.status = 'QUEUED') AND COALESCE(p.next_attempt_at <= UTC_TIMESTAMP(3), TRUE)
                   OR (p.status = 'GENERATING' AND p.mq_event_uid IS NULL AND p.lease_until < UTC_TIMESTAMP(3)))
                """ + uidCondition + """
                ORDER BY p.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        java.util.function.Function<java.sql.ResultSet, ProjectJob> mapper = rs -> {
            try {
                return new ProjectJob(
                        rs.getLong("id"),
                        rs.getString("project_uid"),
                        rs.getString("owner_id"),
                        rs.getLong("media_id"),
                        rs.getString("status"),
                        rs.getLong("revision"),
                        rs.getString("voice"),
                        rs.getBigDecimal("speed").doubleValue(),
                        rs.getInt("ducking_db"),
                        rs.getInt("attempt_no"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fence_token"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getLong("queue_wait_ms"));
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        };
        List<ProjectJob> rows = projectUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs), claimArgs);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        ProjectJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE narration_project
                    SET status = 'FAILED', script_error = '生成重试次数已用尽',
                        lease_until = NULL, updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    job.id());
            return Optional.empty();
        }

        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE narration_project
                SET status = 'GENERATING', attempt_no = ?, fence_token = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                nextFence,
                LEASE_SECONDS,
                job.id());
        return Optional.of(new ProjectJob(
                job.id(),
                job.projectUid(),
                job.ownerId(),
                job.mediaId(),
                "GENERATING",
                job.revision(),
                job.voice(),
                job.speed(),
                job.duckingDb(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.queueWaitMs()));
    }

    public boolean renewProjectLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE narration_project
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'GENERATING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    @Transactional
    public boolean completeScript(
            ProjectJob job,
            List<NarrationSegment> segments,
            String source,
            String note) {

        int updated = jdbcTemplate.update(
                """
                UPDATE narration_project
                SET status = 'READY', revision = revision + 1,
                    script_source = ?, script_note = ?, script_error = NULL,
                    lease_until = NULL, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'GENERATING'
                """,
                source,
                note,
                job.id(),
                job.fenceToken());
        if (updated != 1) {
            return false;
        }
        replaceSegments(job.id(), segments);
        return true;
    }

    public void failScript(ProjectJob job, String message) {
        jdbcTemplate.update(
                """
                UPDATE narration_project
                SET status = 'FAILED', script_error = ?, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                message,
                job.id(),
                job.fenceToken());
    }

    public Optional<AnalysisContext> latestAnalysis(String ownerId, long mediaId) {
        List<AnalysisContext> rows = jdbcTemplate.query(
                """
                SELECT transcript,
                       JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.summary')) AS summary
                FROM analysis_run
                WHERE owner_id = ? AND media_id = ? AND status = 'SUCCEEDED'
                  AND transcript IS NOT NULL AND transcript <> ''
                ORDER BY id DESC
                LIMIT 1
                """,
                (rs, rowNum) -> new AnalysisContext(
                        rs.getString("transcript"),
                        rs.getString("summary")),
                ownerId,
                mediaId);
        return rows.stream().findFirst();
    }

    @Transactional
    public String createScriptRevision(long projectId) {
        Integer max = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(revision_no), 0) FROM narration_script_revision WHERE project_id = ?",
                Integer.class,
                projectId);
        int revisionNo = (max == null ? 0 : max) + 1;
        String revisionUid = "nrev_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO narration_script_revision
                        (revision_uid, project_id, revision_no, project_revision,
                         voice, speed, ducking_db, source, note)
                    SELECT ?, id, ?, revision, voice, speed, ducking_db,
                           script_source, script_note
                    FROM narration_project
                    WHERE id = ?
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, revisionUid);
            statement.setInt(2, revisionNo);
            statement.setLong(3, projectId);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("narration revision id was not generated");
        }
        jdbcTemplate.update(
                """
                INSERT INTO narration_script_revision_segment
                    (revision_id, segment_uid, start_ms, end_ms, text)
                SELECT ?, segment_uid, start_ms, end_ms, text
                FROM narration_segment
                WHERE project_id = ?
                """,
                key.longValue(),
                projectId);
        return revisionUid;
    }

    public List<ScriptRevisionRow> listScriptRevisions(long projectId) {
        return jdbcTemplate.query(
                """
                SELECT r.revision_uid, r.revision_no, r.voice, r.speed, r.ducking_db,
                       r.source, r.note, r.approval_status, r.approved_at, r.created_at,
                       (SELECT COUNT(*) FROM narration_script_revision_segment s
                        WHERE s.revision_id = r.id) AS segment_count
                FROM narration_script_revision r
                WHERE r.project_id = ?
                ORDER BY r.revision_no DESC
                """,
                (rs, rowNum) -> new ScriptRevisionRow(
                        rs.getString("revision_uid"),
                        rs.getInt("revision_no"),
                        rs.getString("voice"),
                        rs.getBigDecimal("speed").doubleValue(),
                        rs.getInt("ducking_db"),
                        rs.getString("source"),
                        rs.getString("note"),
                        rs.getString("approval_status"),
                        nullableInstant(rs.getTimestamp("approved_at")),
                        rs.getInt("segment_count"),
                        instant(rs.getTimestamp("created_at"))),
                projectId);
    }

    public Optional<ScriptRevisionDetail> findScriptRevision(
            String ownerId,
            String revisionUid) {

        List<ScriptRevisionDetail> rows = jdbcTemplate.query(
                """
                SELECT r.id, r.project_id, p.project_uid, r.revision_uid, r.revision_no,
                       r.project_revision, r.voice, r.speed, r.ducking_db, r.source, r.note,
                       r.approval_status, r.approved_at, r.created_at
                FROM narration_script_revision r
                JOIN narration_project p ON p.id = r.project_id
                WHERE p.owner_id = ? AND r.revision_uid = ?
                """,
                (rs, rowNum) -> new ScriptRevisionDetail(
                        rs.getLong("id"),
                        rs.getLong("project_id"),
                        rs.getString("project_uid"),
                        rs.getString("revision_uid"),
                        rs.getInt("revision_no"),
                        rs.getLong("project_revision"),
                        rs.getString("voice"),
                        rs.getBigDecimal("speed").doubleValue(),
                        rs.getInt("ducking_db"),
                        rs.getString("source"),
                        rs.getString("note"),
                        rs.getString("approval_status"),
                        nullableInstant(rs.getTimestamp("approved_at")),
                        instant(rs.getTimestamp("created_at"))),
                ownerId,
                revisionUid);
        return rows.stream().findFirst();
    }

    public List<NarrationSegment> revisionSegments(long revisionId) {
        return jdbcTemplate.query(
                """
                SELECT segment_uid, start_ms, end_ms, text
                FROM narration_script_revision_segment
                WHERE revision_id = ?
                ORDER BY start_ms, id
                """,
                (rs, rowNum) -> new NarrationSegment(
                        rs.getString("segment_uid"),
                        rs.getLong("start_ms"),
                        rs.getLong("end_ms"),
                        rs.getString("text")),
                revisionId);
    }

    @Transactional
    public boolean approveScriptRevision(String ownerId, String revisionUid) {
        Optional<ScriptRevisionDetail> found = findScriptRevision(ownerId, revisionUid);
        if (found.isEmpty()) {
            return false;
        }
        ScriptRevisionDetail revision = found.get();
        jdbcTemplate.update(
                """
                UPDATE narration_script_revision
                SET approval_status = 'REVOKED', approved_at = NULL
                WHERE project_id = ? AND approval_status = 'APPROVED'
                """,
                revision.projectId());
        return jdbcTemplate.update(
                """
                UPDATE narration_script_revision
                SET approval_status = 'APPROVED', approved_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                revision.id()) == 1;
    }

    public String createRender(
            String ownerId,
            long projectId,
            long mediaId,
            long revision,
            Long scriptRevisionId,
            int segmentCount,
            String snapshotJson,
            String fileName) {

        String renderUid = "nrd_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO narration_render
                    (render_uid, owner_id, project_id, media_id, project_revision,
                     script_revision_id, segment_count, snapshot_json, file_name,
                     status, stage)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', 'QUEUED')
                """,
                renderUid,
                ownerId,
                projectId,
                mediaId,
                revision,
                scriptRevisionId,
                segmentCount,
                snapshotJson,
                fileName);
        return renderUid;
    }

    public Optional<RenderRow> findRender(String ownerId, String renderUid) {
        List<RenderRow> rows = jdbcTemplate.query(
                """
                SELECT r.render_uid, p.project_uid, m.media_uid, r.project_revision,
                       r.status, r.stage, r.segment_count, r.file_name, r.size_bytes,
                       r.failure_code, r.failure_message, r.object_key,
                       r.created_at, r.updated_at
                FROM narration_render r
                JOIN narration_project p ON p.id = r.project_id
                JOIN media m ON m.id = r.media_id
                WHERE r.render_uid = ? AND r.owner_id = ?
                """,
                (rs, rowNum) -> new RenderRow(
                        rs.getString("render_uid"),
                        rs.getString("project_uid"),
                        rs.getString("media_uid"),
                        rs.getLong("project_revision"),
                        rs.getString("status"),
                        rs.getString("stage"),
                        rs.getInt("segment_count"),
                        rs.getString("file_name"),
                        nullableLong(rs, "size_bytes"),
                        rs.getString("failure_code"),
                        rs.getString("failure_message"),
                        rs.getString("object_key"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                renderUid,
                ownerId);
        return rows.stream().findFirst();
    }

    @Transactional
    public Optional<RenderJob> claimRender() {
        return claimRender(null, null);
    }

    @Transactional
    public Optional<RenderJob> claimRenderByUid(String renderUid, String eventUid) {
        return claimRender(renderUid, eventUid);
    }

    private Optional<RenderJob> claimRender(String renderUid, String eventUid) {
        String uidCondition = renderUid == null ? "" : " AND r.render_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND r.status = 'QUEUED' AND (r.mq_event_uid IS NULL OR r.mq_event_uid = ?)";
        }
        Object[] claimArgs = eventUid == null ? new Object[] { renderUid } : new Object[] { renderUid, eventUid };
        String sql = """
                SELECT r.id, r.render_uid, r.owner_id, r.project_id, r.media_id,
                       r.project_revision, r.segment_count, r.snapshot_json,
                       r.attempt_no, r.max_attempts, r.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, r.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       m.media_uid, m.display_name, m.duration_ms, m.status AS media_status,
                       fa.object_key, m.audio_codec
                FROM narration_render r
                JOIN media m ON m.id = r.media_id
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE ((r.status = 'QUEUED'
                       AND ((r.lease_until IS NULL OR r.lease_until < UTC_TIMESTAMP(3)) AND COALESCE(r.next_attempt_at <= UTC_TIMESTAMP(3), TRUE)))
                   OR (r.status = 'RUNNING' AND r.mq_event_uid IS NULL AND r.lease_until < UTC_TIMESTAMP(3)))
                """ + uidCondition + """
                ORDER BY r.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        java.util.function.Function<java.sql.ResultSet, RenderJob> mapper = rs -> {
            try {
                return new RenderJob(
                        rs.getLong("id"),
                        rs.getString("render_uid"),
                        rs.getString("owner_id"),
                        rs.getLong("project_id"),
                        rs.getLong("media_id"),
                        rs.getLong("project_revision"),
                        rs.getInt("segment_count"),
                        rs.getString("snapshot_json"),
                        rs.getInt("attempt_no"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fence_token"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getString("media_status"),
                        rs.getString("object_key"),
                        rs.getString("audio_codec"),
                        rs.getLong("queue_wait_ms"));
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        };
        List<RenderJob> rows = renderUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs), claimArgs);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        RenderJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE narration_render
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = 'MAX_ATTEMPTS',
                        failure_message = '合成重试次数已用尽',
                        finished_at = UTC_TIMESTAMP(3),
                        lease_owner = NULL, lease_until = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    job.id());
            return Optional.empty();
        }

        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE narration_render
                SET status = 'RUNNING', stage = 'TTS',
                    attempt_no = ?, execution_id = ?, fence_token = ?,
                    lease_owner = 'narration-worker',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "narration_" + UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());
        return Optional.of(new RenderJob(
                job.id(),
                job.renderUid(),
                job.ownerId(),
                job.projectId(),
                job.mediaId(),
                job.revision(),
                job.segmentCount(),
                job.snapshotJson(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.mediaStatus(),
                job.objectKey(),
                job.audioCodec(),
                job.queueWaitMs()));
    }

    public boolean renewRenderLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE narration_render
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public void updateRenderStage(RenderJob job, String stage) {
        jdbcTemplate.update(
                """
                UPDATE narration_render
                SET stage = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                stage,
                job.id(),
                job.fenceToken());
    }

    @Transactional
    public boolean completeRender(
            RenderJob job,
            String objectKey,
            long sizeBytes,
            String fileName) {

        return jdbcTemplate.update(
                """
                UPDATE narration_render
                SET status = 'SUCCEEDED', stage = 'DONE',
                    object_key = ?, size_bytes = ?, file_name = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                  AND lease_until > UTC_TIMESTAMP(3)
                """,
                objectKey,
                sizeBytes,
                fileName,
                job.id(),
                job.fenceToken()) == 1;
    }

    public void failRender(RenderJob job, String code, String message) {
        jdbcTemplate.update(
                """
                UPDATE narration_render
                SET status = 'FAILED', stage = 'FAILED',
                    failure_code = ?, failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                code,
                message,
                job.id(),
                job.fenceToken());
    }

    private void replaceSegments(long projectId, List<NarrationSegment> segments) {
        jdbcTemplate.update("DELETE FROM narration_segment WHERE project_id = ?", projectId);
        if (!segments.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    INSERT INTO narration_segment (project_id, segment_uid, start_ms, end_ms, text)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    segments.stream()
                            .map(segment -> new Object[] {
                                    projectId,
                                    segment.segmentId(),
                                    segment.startMs(),
                                    segment.endMs(),
                                    segment.text()
                            })
                            .toList());
        }
    }

    private ProjectRow projectRow(ResultSet rs) throws SQLException {
        return new ProjectRow(
                rs.getString("project_uid"),
                rs.getString("media_uid"),
                rs.getString("status"),
                rs.getLong("revision"),
                rs.getString("voice"),
                rs.getBigDecimal("speed").doubleValue(),
                rs.getInt("ducking_db"),
                rs.getString("script_source"),
                rs.getString("script_note"),
                rs.getString("script_error"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    private static String nullableInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    public record ProjectRow(
            String projectUid,
            String mediaUid,
            String status,
            long revision,
            String voice,
            double speed,
            int duckingDb,
            String scriptSource,
            String scriptNote,
            String scriptError,
            String createdAt,
            String updatedAt) {
    }

    public record ProjectJob(
            long id,
            String projectUid,
            String ownerId,
            long mediaId,
            String status,
            long revision,
            String voice,
            double speed,
            int duckingDb,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String mediaUid,
            String displayName,
            long durationMs,
            long queueWaitMs) {
    }

    public record AnalysisContext(String transcript, String summary) {
    }

    public record ScriptRevisionRow(
            String revisionUid,
            int revisionNo,
            String voice,
            double speed,
            int duckingDb,
            String source,
            String note,
            String approvalStatus,
            String approvedAt,
            int segmentCount,
            String createdAt) {
    }

    public record ScriptRevisionDetail(
            long id,
            long projectId,
            String projectUid,
            String revisionUid,
            int revisionNo,
            long projectRevision,
            String voice,
            double speed,
            int duckingDb,
            String source,
            String note,
            String approvalStatus,
            String approvedAt,
            String createdAt) {
    }

    public record RenderRow(
            String renderUid,
            String projectUid,
            String mediaUid,
            long revision,
            String status,
            String stage,
            int segmentCount,
            String fileName,
            Long sizeBytes,
            String failureCode,
            String failureMessage,
            String objectKey,
            String createdAt,
            String updatedAt) {
    }

    public record RenderJob(
            long id,
            String renderUid,
            String ownerId,
            long projectId,
            long mediaId,
            long revision,
            int segmentCount,
            String snapshotJson,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String mediaUid,
            String displayName,
            long durationMs,
            String mediaStatus,
            String objectKey,
            String audioCodec,
            long queueWaitMs) {
    }
}