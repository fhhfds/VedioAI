package com.vedioai.server.study.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.study.domain.TranscriptChunker.TranscriptChunk;
import com.vedioai.server.study.dto.StudyDtos.IndexJobView;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class StudyIndexRepository {

    private static final int LEASE_SECONDS = 600;
    private static final String TRANSCRIPT_VERSION =
            "CONCAT('tv_', t.claim_fence_token, '_', t.segment_count, '_', UNIX_TIMESTAMP(t.updated_at))";
    private static final String AUTHORIZED_CHUNKS = """
            FROM study_index_chunk c
            JOIN study_media_index smi ON smi.id = c.media_index_id
                 AND smi.is_active = 1 AND smi.status = 'READY'
            JOIN media m ON m.id = c.media_id
            JOIN study_workspace_media wm ON wm.media_id = m.id AND wm.workspace_id = ?
            JOIN study_workspace w ON w.id = wm.workspace_id AND w.owner_id = ? AND w.archived_at IS NULL
            """;
    private static final String VERIFIED_CHUNK_COLUMNS = """
            SELECT c.chunk_uid, c.media_id, m.media_uid, m.display_name, m.duration_ms,
                   c.index_version, smi.transcript_version, c.chunk_no,
                   c.start_ms, c.end_ms, c.chunk_text,
                   CASE WHEN c.granularity = 'SEGMENT' AND c.start_ms = 0 AND m.duration_ms > 0
                          AND c.segment_start_seq = c.segment_end_seq AND c.end_ms + 1000 >= m.duration_ms
                        THEN 'COARSE' ELSE c.granularity END AS granularity
            """;
    private static final String AUTHORIZED_CHUNK_FILTER = """
            WHERE c.owner_id = ? AND m.owner_id = c.owner_id
              AND m.status = 'READY' AND m.deleted_at IS NULL
            """;

    private final JdbcTemplate jdbcTemplate;

    public StudyIndexRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<IndexRow> findInFlightJob(long mediaId) {
        List<IndexRow> rows = jdbcTemplate.query(
                """
                SELECT smi.*, m.media_uid
                FROM study_media_index smi
                JOIN media m ON m.id = smi.media_id
                WHERE smi.media_id = ? AND smi.status IN ('QUEUED','RUNNING')
                ORDER BY smi.index_version DESC
                LIMIT 1
                """,
                (rs, rowNum) -> indexRow(rs),
                mediaId);
        return rows.stream().findFirst();
    }

    public Optional<IndexRow> findActiveIndex(long mediaId) {
        List<IndexRow> rows = jdbcTemplate.query(
                """
                SELECT smi.*, m.media_uid
                FROM study_media_index smi
                JOIN media m ON m.id = smi.media_id
                WHERE smi.media_id = ? AND smi.is_active = 1 AND smi.status = 'READY'
                LIMIT 1
                """,
                (rs, rowNum) -> indexRow(rs),
                mediaId);
        return rows.stream().findFirst();
    }

    public Optional<IndexRow> findByJobUid(String ownerId, String indexJobUid) {
        List<IndexRow> rows = jdbcTemplate.query(
                """
                SELECT smi.*, m.media_uid
                FROM study_media_index smi
                JOIN media m ON m.id = smi.media_id
                WHERE smi.owner_id = ? AND smi.index_job_uid = ?
                """,
                (rs, rowNum) -> indexRow(rs),
                ownerId,
                indexJobUid);
        return rows.stream().findFirst();
    }

    @Transactional
    public IndexRow insertQueuedJob(
            String ownerId,
            long mediaId,
            String mediaUid,
            String embeddingModel,
            int embeddingDimension) {

        // Lock media row to serialize version numbering per media.
        jdbcTemplate.queryForList(
                "SELECT id FROM media WHERE id = ? AND owner_id = ? FOR UPDATE",
                Long.class,
                mediaId,
                ownerId);
        Integer maxVersion = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(index_version), 0) FROM study_media_index WHERE media_id = ?",
                Integer.class,
                mediaId);
        int nextVersion = (maxVersion == null ? 0 : maxVersion) + 1;
        String jobUid = "sidx_" + UUID.randomUUID().toString().replace("-", "");

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO study_media_index
                        (index_job_uid, owner_id, media_id, index_version, status, stage,
                         transcript_granularity, embedding_model, embedding_dimension, chunk_count)
                    VALUES (?, ?, ?, ?, 'QUEUED', 'QUEUED', 'NONE', ?, ?, 0)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, jobUid);
            statement.setString(2, ownerId);
            statement.setLong(3, mediaId);
            statement.setInt(4, nextVersion);
            statement.setString(5, embeddingModel);
            statement.setInt(6, embeddingDimension);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("study_media_index id was not generated");
        }
        return findByJobUid(ownerId, jobUid).orElseThrow();
    }

    @Transactional
    public Optional<IndexJob> claimNext() {
        return claim(null, null);
    }

    @Transactional
    public Optional<IndexJob> claimByUid(String indexJobUid, String eventUid) {
        return claim(indexJobUid, eventUid);
    }

    private Optional<IndexJob> claim(String indexJobUid, String eventUid) {
        String uidCondition = indexJobUid == null ? "" : " AND smi.index_job_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND smi.status = 'QUEUED' AND (smi.mq_event_uid IS NULL OR smi.mq_event_uid = ?)";
        }
        Object[] args = eventUid == null
                ? new Object[] {indexJobUid}
                : new Object[] {indexJobUid, eventUid};
        String sql = """
                SELECT smi.id, smi.index_job_uid, smi.owner_id, smi.media_id, smi.index_version,
                       smi.embedding_model, smi.embedding_dimension,
                       smi.attempt_no, smi.max_attempts, smi.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, smi.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       m.media_uid, m.display_name, m.duration_ms, m.status AS media_status,
                       fa.object_key
                FROM study_media_index smi
                JOIN media m ON m.id = smi.media_id
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE ((smi.status = 'QUEUED'
                       AND (smi.lease_until IS NULL OR smi.lease_until < UTC_TIMESTAMP(3))
                       AND COALESCE(smi.next_attempt_at <= UTC_TIMESTAMP(3), TRUE))
                   OR (smi.status = 'RUNNING' AND smi.mq_event_uid IS NULL AND smi.lease_until < UTC_TIMESTAMP(3)))
                  AND smi.stage <> 'WAITING_TRANSCRIPT'
                """ + uidCondition + """
                ORDER BY smi.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        List<IndexJob> rows = indexJobUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> indexJob(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> indexJob(rs), args);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        IndexJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE study_media_index
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = 'MAX_ATTEMPTS',
                        failure_message = '索引重试次数已用尽',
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
                UPDATE study_media_index
                SET status = 'RUNNING',
                    stage = 'TRANSCRIBING',
                    attempt_no = ?,
                    execution_id = ?,
                    fence_token = ?,
                    lease_owner = 'study-index-worker',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    started_at = COALESCE(started_at, UTC_TIMESTAMP(3)),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "sidx_exec_" + UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());

        return Optional.of(new IndexJob(
                job.id(),
                job.indexJobUid(),
                job.ownerId(),
                job.mediaId(),
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.mediaStatus(),
                job.objectKey(),
                job.indexVersion(),
                job.embeddingModel(),
                job.embeddingDimension(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.queueWaitMs()));
    }

    public boolean renewLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public void updateStage(IndexJob job, String stage) {
        jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET stage = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                stage,
                job.id(),
                job.fenceToken());
    }

    public Optional<String> currentTranscriptVersion(String ownerId, long mediaId) {
        List<String> rows = jdbcTemplate.query(
                "SELECT " + TRANSCRIPT_VERSION + " AS tv\n" + """
                FROM media_transcript t
                WHERE t.owner_id = ? AND t.media_id = ? AND t.status = 'READY'
                """,
                (rs, rowNum) -> rs.getString("tv"),
                ownerId,
                mediaId);
        return rows.stream().findFirst();
    }

    @Transactional
    public boolean replaceChunks(IndexJob job, List<TranscriptChunk> chunks) {
        if (!lockReadyMedia(job) || !lockRunningClaim(job)) {
            return false;
        }
        jdbcTemplate.update("DELETE FROM study_index_chunk WHERE media_index_id = ?", job.id());
        if (chunks.isEmpty()) {
            return true;
        }
        List<Object[]> batch = new ArrayList<>(chunks.size());
        for (TranscriptChunk chunk : chunks) {
            batch.add(new Object[] {
                    chunk.chunkUid(),
                    job.id(),
                    job.ownerId(),
                    job.mediaId(),
                    job.indexVersion(),
                    chunk.chunkNo(),
                    chunk.startMs(),
                    chunk.endMs(),
                    chunk.segmentStartSeq(),
                    chunk.segmentEndSeq(),
                    chunk.granularity(),
                    chunk.text()
            });
        }
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO study_index_chunk
                    (chunk_uid, media_index_id, owner_id, media_id, index_version, chunk_no,
                     start_ms, end_ms, segment_start_seq, segment_end_seq, granularity, chunk_text)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                batch);
        return true;
    }

    /**
     * Atomically publishes the newly built index version as active after re-checking that the
     * media is still READY, the transcript version has not drifted, and our fence token still holds.
     */
    @Transactional
    public CutoverResult activateVersion(
            IndexJob job,
            String transcriptVersion,
            String granularity,
            int chunkCount) {

        if (!lockReadyMedia(job)) {
            return CutoverResult.rejected("MEDIA_NOT_READY");
        }
        if (!lockRunningClaim(job)) {
            return CutoverResult.rejected("STALE_FENCE");
        }
        String currentTv = currentTranscriptVersion(job.ownerId(), job.mediaId()).orElse(null);
        if (currentTv == null || !currentTv.equals(transcriptVersion)) {
            return CutoverResult.rejected("TRANSCRIPT_VERSION_CHANGED");
        }

        List<OldActive> previous = jdbcTemplate.query(
                """
                SELECT id, index_version FROM study_media_index
                WHERE media_id = ? AND is_active = 1 AND id <> ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new OldActive(rs.getLong("id"), rs.getInt("index_version")),
                job.mediaId(),
                job.id());
        Integer previousVersion = previous.isEmpty() ? null : previous.get(0).indexVersion();
        if (previousVersion != null && previousVersion >= job.indexVersion()) {
            return CutoverResult.rejected("INDEX_SUPERSEDED");
        }
        List<String> oldChunkUids = previous.isEmpty()
                ? List.of()
                : jdbcTemplate.queryForList(
                        "SELECT chunk_uid FROM study_index_chunk WHERE media_index_id = ?",
                        String.class,
                        previous.get(0).id());

        if (!previous.isEmpty()) {
            jdbcTemplate.update(
                    "UPDATE study_media_index SET is_active = NULL, updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                    previous.get(0).id());
        }

        int updated = jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET status = 'READY',
                    stage = 'DONE',
                    is_active = 1,
                    transcript_version = ?,
                    transcript_granularity = ?,
                    chunk_count = ?,
                    failure_code = NULL,
                    failure_message = NULL,
                    indexed_at = UTC_TIMESTAMP(3),
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL,
                    lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                transcriptVersion,
                granularity,
                chunkCount,
                job.id(),
                job.fenceToken());
        if (updated != 1) {
            throw new IllegalStateException("Locked index claim was not updated");
        }
        return new CutoverResult(true, null, previousVersion, oldChunkUids);
    }

    private boolean lockReadyMedia(IndexJob job) {
        return jdbcTemplate.queryForList(
                "SELECT id FROM media WHERE id = ? AND owner_id = ? AND deleted_at IS NULL AND status = 'READY' FOR UPDATE",
                Long.class,
                job.mediaId(), job.ownerId()).size() == 1;
    }

    private boolean lockRunningClaim(IndexJob job) {
        return jdbcTemplate.queryForList(
                """
                SELECT id FROM study_media_index
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                FOR UPDATE
                """,
                Long.class,
                job.id(), job.fenceToken()).size() == 1;
    }

    @Transactional
    public boolean fail(IndexJob job, String code, String message) {
        String safeMsg = message == null ? null : (message.length() > 500 ? message.substring(0, 500) : message);
        return jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET status = 'FAILED',
                    stage = 'FAILED',
                    failure_code = ?,
                    failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL,
                    lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                code,
                safeMsg,
                job.id(),
                job.fenceToken()) == 1;
    }

    public boolean release(IndexJob job, int delaySeconds) {
        return jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET status = 'QUEUED',
                    stage = 'QUEUED',
                    lease_owner = NULL,
                    lease_until = NULL,
                    next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                Math.max(1, delaySeconds),
                job.id(),
                job.fenceToken()) == 1;
    }

    /**
     * Called inside MediaDeleteService's transaction to immediately revoke all active and in-flight
     * index versions for a deleted media asset and return known chunk UIDs for after-commit cleanup.
     */
    public List<String> markDeletedForMedia(long mediaId) {
        List<String> chunkUids = jdbcTemplate.queryForList(
                "SELECT chunk_uid FROM study_index_chunk WHERE media_id = ?",
                String.class,
                mediaId);
        jdbcTemplate.update(
                """
                UPDATE study_media_index
                SET status = 'DELETED',
                    stage = 'DELETED',
                    is_active = NULL,
                    lease_owner = NULL,
                    lease_until = NULL,
                    finished_at = COALESCE(finished_at, UTC_TIMESTAMP(3)),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE media_id = ? AND status <> 'DELETED'
                """,
                mediaId);
        return chunkUids;
    }

    public List<ActiveIndexedMedia> findActiveIndexedMembers(String ownerId, long workspaceId) {
        return jdbcTemplate.query(
                """
                SELECT m.id AS media_id, m.media_uid, m.display_name, m.duration_ms,
                       smi.index_version, smi.transcript_version, smi.transcript_granularity
                FROM study_workspace_media wm
                JOIN study_workspace w ON w.id = wm.workspace_id
                JOIN media m ON m.id = wm.media_id
                JOIN study_media_index smi ON smi.media_id = m.id
                     AND smi.is_active = 1 AND smi.status = 'READY'
                WHERE wm.workspace_id = ? AND w.owner_id = ? AND w.archived_at IS NULL
                  AND m.owner_id = ? AND m.status = 'READY' AND m.deleted_at IS NULL
                ORDER BY wm.sort_order ASC, wm.id ASC
                """,
                (rs, rowNum) -> new ActiveIndexedMedia(
                        rs.getLong("media_id"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getInt("index_version"),
                        rs.getString("transcript_version"),
                        rs.getString("transcript_granularity")),
                workspaceId,
                ownerId,
                ownerId);
    }

    public List<VerifiedChunkRow> findVerifiedChunksByUids(
            String ownerId,
            long workspaceId,
            Collection<String> chunkUids) {

        if (chunkUids == null || chunkUids.isEmpty()) {
            return List.of();
        }
        return jdbcTemplate.query(VERIFIED_CHUNK_COLUMNS + AUTHORIZED_CHUNKS
                        + AUTHORIZED_CHUNK_FILTER + chunkUidFilter(chunkUids.size()),
                (rs, rowNum) -> verifiedChunkRow(rs),
                chunkQueryArgs(ownerId, workspaceId, chunkUids));
    }

    public Map<String, List<TranscriptSegment>> findVerifiedSubtitles(
            String ownerId, long workspaceId, Collection<String> chunkUids) {

        if (chunkUids.isEmpty()) {
            return Map.of();
        }
        Map<String, List<TranscriptSegment>> subtitles = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT c.chunk_uid, s.seq_no, s.start_ms, s.end_ms, s.text\n"
                        + AUTHORIZED_CHUNKS + """
                        JOIN media_transcript t ON t.media_id = c.media_id AND t.owner_id = c.owner_id
                             AND t.status = 'READY' AND smi.transcript_version =
                        """ + TRANSCRIPT_VERSION + "\n" + """
                        JOIN media_transcript_segment s ON s.media_id = t.media_id
                             AND s.seq_no BETWEEN c.segment_start_seq AND c.segment_end_seq
                        """ + AUTHORIZED_CHUNK_FILTER + """
                        AND c.granularity = 'SEGMENT' AND s.start_ms >= c.start_ms AND s.end_ms <= c.end_ms
                        AND s.end_ms > s.start_ms AND TRIM(s.text) <> ''
                        """ + chunkUidFilter(chunkUids.size()) + " ORDER BY c.chunk_uid, s.seq_no",
                rs -> {
                    subtitles.computeIfAbsent(rs.getString("chunk_uid"), ignored -> new ArrayList<>()).add(
                            new TranscriptSegment(rs.getInt("seq_no"), rs.getLong("start_ms"),
                                    rs.getLong("end_ms"), rs.getString("text")));
                },
                chunkQueryArgs(ownerId, workspaceId, chunkUids));
        return subtitles;
    }

    public Optional<String> findCitationAudioKey(String ownerId, long workspaceId, String chunkUid, int indexVersion,
            String transcriptVersion) {
        return jdbcTemplate.queryForList("SELECT a.object_key\n" + AUTHORIZED_CHUNKS + """
                        JOIN file_asset a ON a.id = m.file_asset_id AND a.owner_id = m.owner_id
                        JOIN media_transcript t ON t.media_id = c.media_id AND t.owner_id = c.owner_id AND t.status = 'READY'
                        """ + AUTHORIZED_CHUNK_FILTER + """
                        AND c.chunk_uid = ? AND smi.index_version = ? AND smi.transcript_version = ?
                        AND a.status IN ('STORED','REFERENCED') AND smi.transcript_version =
                        """ + TRANSCRIPT_VERSION, String.class, workspaceId, ownerId, ownerId, chunkUid, indexVersion,
                transcriptVersion).stream().findFirst();
    }

    public List<VerifiedChunkRow> findNeighborChunks(
            String ownerId,
            long workspaceId,
            long mediaId,
            int indexVersion,
            int minChunkNo,
            int maxChunkNo) {

        return jdbcTemplate.query(VERIFIED_CHUNK_COLUMNS + AUTHORIZED_CHUNKS + AUTHORIZED_CHUNK_FILTER + """
                  AND c.media_id = ? AND c.index_version = ?
                  AND c.chunk_no BETWEEN ? AND ?
                ORDER BY c.chunk_no ASC
                """,
                (rs, rowNum) -> verifiedChunkRow(rs),
                workspaceId,
                ownerId,
                ownerId,
                mediaId,
                indexVersion,
                Math.max(0, minChunkNo),
                Math.max(0, maxChunkNo));
    }

    private static String chunkUidFilter(int size) {
        return " AND c.chunk_uid IN (" + String.join(",", Collections.nCopies(size, "?")) + ")";
    }

    private static Object[] chunkQueryArgs(String ownerId, long workspaceId, Collection<String> chunkUids) {
        List<Object> args = new ArrayList<>(chunkUids.size() + 3);
        args.add(workspaceId);
        args.add(ownerId);
        args.add(ownerId);
        args.addAll(chunkUids);
        return args.toArray();
    }

    public Optional<VerifiedChunkRow> findVerifiedChunkByUid(
            String ownerId,
            long workspaceId,
            String chunkUid) {

        List<VerifiedChunkRow> rows = findVerifiedChunksByUids(ownerId, workspaceId, List.of(chunkUid));
        return rows.stream().findFirst();
    }

    public IndexJobView toView(IndexRow row) {
        return new IndexJobView(
                row.indexJobUid(),
                row.mediaUid(),
                row.indexVersion(),
                row.status(),
                row.stage(),
                row.chunkCount(),
                row.transcriptGranularity(),
                row.failureCode(),
                row.failureMessage(),
                row.createdAt(),
                row.updatedAt());
    }

    private static IndexRow indexRow(ResultSet rs) throws SQLException {
        return new IndexRow(
                rs.getLong("id"),
                rs.getString("index_job_uid"),
                rs.getString("owner_id"),
                rs.getLong("media_id"),
                rs.getString("media_uid"),
                rs.getInt("index_version"),
                rs.getObject("is_active") != null,
                rs.getString("status"),
                rs.getString("stage"),
                rs.getString("transcript_version"),
                rs.getString("transcript_granularity"),
                rs.getInt("chunk_count"),
                rs.getString("failure_code"),
                rs.getString("failure_message"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static IndexJob indexJob(ResultSet rs) throws SQLException {
        Object dur = rs.getObject("duration_ms");
        Long durationMs = dur == null ? null : ((Number) dur).longValue();
        return new IndexJob(
                rs.getLong("id"),
                rs.getString("index_job_uid"),
                rs.getString("owner_id"),
                rs.getLong("media_id"),
                rs.getString("media_uid"),
                rs.getString("display_name"),
                durationMs,
                rs.getString("media_status"),
                rs.getString("object_key"),
                rs.getInt("index_version"),
                rs.getString("embedding_model"),
                rs.getInt("embedding_dimension"),
                rs.getInt("attempt_no"),
                rs.getInt("max_attempts"),
                rs.getLong("fence_token"),
                rs.getLong("queue_wait_ms"));
    }

    private static VerifiedChunkRow verifiedChunkRow(ResultSet rs) throws SQLException {
        return new VerifiedChunkRow(
                rs.getString("chunk_uid"),
                rs.getLong("media_id"),
                rs.getString("media_uid"),
                rs.getString("display_name"),
                rs.getLong("duration_ms"),
                rs.getInt("index_version"),
                rs.getString("transcript_version"),
                rs.getInt("chunk_no"),
                rs.getLong("start_ms"),
                rs.getLong("end_ms"),
                rs.getString("granularity"),
                rs.getString("chunk_text"));
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    private record OldActive(long id, int indexVersion) {
    }

    public record IndexRow(
            long id,
            String indexJobUid,
            String ownerId,
            long mediaId,
            String mediaUid,
            int indexVersion,
            boolean active,
            String status,
            String stage,
            String transcriptVersion,
            String transcriptGranularity,
            int chunkCount,
            String failureCode,
            String failureMessage,
            String createdAt,
            String updatedAt) {
    }

    public record IndexJob(
            long id,
            String indexJobUid,
            String ownerId,
            long mediaId,
            String mediaUid,
            String displayName,
            Long durationMs,
            String mediaStatus,
            String objectKey,
            int indexVersion,
            String embeddingModel,
            int embeddingDimension,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            long queueWaitMs) {
    }

    public record CutoverResult(
            boolean activated,
            String rejectReason,
            Integer previousVersion,
            List<String> previousChunkUids) {

        static CutoverResult rejected(String reason) {
            return new CutoverResult(false, reason, null, List.of());
        }
    }

    public record ActiveIndexedMedia(
            long mediaId,
            String mediaUid,
            String displayName,
            long durationMs,
            int indexVersion,
            String transcriptVersion,
            String granularity) {

        public String mediaVer() {
            return mediaUid + "_v" + indexVersion;
        }
    }

    public record VerifiedChunkRow(
            String chunkUid,
            long mediaId,
            String mediaUid,
            String displayName,
            long durationMs,
            int indexVersion,
            String transcriptVersion,
            int chunkNo,
            long startMs,
            long endMs,
            String granularity,
            String chunkText) {
    }
}
