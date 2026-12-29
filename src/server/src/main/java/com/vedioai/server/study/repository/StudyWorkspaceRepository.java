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

import com.vedioai.server.study.dto.StudyDtos.LegacyLink;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceMember;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceSummary;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class StudyWorkspaceRepository {

    private final JdbcTemplate jdbcTemplate;

    public StudyWorkspaceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public long insertWorkspace(
            String workspaceUid,
            String ownerId,
            String name,
            String category,
            String sourceLocalKey,
            String legacyLinksJson) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO study_workspace
                        (workspace_uid, owner_id, name, category, source_local_key, legacy_links_json, version)
                    VALUES (?, ?, ?, ?, ?, ?, 1)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, workspaceUid);
            statement.setString(2, ownerId);
            statement.setString(3, name);
            statement.setString(4, category);
            statement.setString(5, sourceLocalKey);
            statement.setString(6, legacyLinksJson);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("study_workspace id was not generated");
        }
        return key.longValue();
    }

    public Optional<WorkspaceRow> findActiveWorkspace(String ownerId, String workspaceUid) {
        List<WorkspaceRow> rows = jdbcTemplate.query(
                """
                SELECT id, workspace_uid, owner_id, name, category, source_local_key,
                       legacy_links_json, version, created_at, updated_at
                FROM study_workspace
                WHERE workspace_uid = ? AND owner_id = ? AND archived_at IS NULL
                """,
                (rs, rowNum) -> workspaceRow(rs),
                workspaceUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public boolean existsByOwnerAndLocalKey(String ownerId, String sourceLocalKey) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM study_workspace
                WHERE owner_id = ? AND source_local_key = ?
                """,
                Integer.class,
                ownerId,
                sourceLocalKey);
        return count != null && count > 0;
    }

    public int updateWorkspaceOptimistic(
            long workspaceId,
            String ownerId,
            String name,
            String category,
            long expectedVersion) {

        return jdbcTemplate.update(
                """
                UPDATE study_workspace
                SET name = ?, category = ?, version = version + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND owner_id = ? AND archived_at IS NULL AND version = ?
                """,
                name,
                category,
                workspaceId,
                ownerId,
                expectedVersion);
    }

    public int archiveWorkspace(String ownerId, String workspaceUid) {
        return jdbcTemplate.update(
                """
                UPDATE study_workspace
                SET archived_at = UTC_TIMESTAMP(3),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE workspace_uid = ? AND owner_id = ? AND archived_at IS NULL
                """,
                workspaceUid,
                ownerId);
    }

    public void replaceMembers(long workspaceId, List<Long> mediaIds) {
        jdbcTemplate.update("DELETE FROM study_workspace_media WHERE workspace_id = ?", workspaceId);
        if (mediaIds.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<>(mediaIds.size());
        for (int i = 0; i < mediaIds.size(); i++) {
            batch.add(new Object[] {workspaceId, mediaIds.get(i), i});
        }
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO study_workspace_media (workspace_id, media_id, sort_order)
                VALUES (?, ?, ?)
                """,
                batch);
    }

    public Map<String, OwnedMedia> findOwnedMediaByUids(String ownerId, Collection<String> mediaUids) {
        if (mediaUids == null || mediaUids.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(mediaUids.size(), "?"));
        List<Object> args = new ArrayList<>(mediaUids.size() + 1);
        args.add(ownerId);
        args.addAll(mediaUids);
        List<OwnedMedia> rows = jdbcTemplate.query(
                """
                SELECT id, media_uid, display_name, duration_ms, size_bytes, status
                FROM media
                WHERE owner_id = ? AND deleted_at IS NULL AND media_uid IN (""" + placeholders + ")",
                (rs, rowNum) -> new OwnedMedia(
                        rs.getLong("id"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        nullableLong(rs, "duration_ms"),
                        rs.getLong("size_bytes"),
                        rs.getString("status")),
                args.toArray());
        Map<String, OwnedMedia> result = new LinkedHashMap<>();
        for (OwnedMedia row : rows) {
            result.put(row.mediaUid(), row);
        }
        return result;
    }

    public Optional<OwnedMedia> findWorkspaceMemberMedia(
            String ownerId,
            long workspaceId,
            String mediaUid) {

        List<OwnedMedia> rows = jdbcTemplate.query(
                """
                SELECT m.id, m.media_uid, m.display_name, m.duration_ms, m.size_bytes, m.status
                FROM study_workspace_media wm
                JOIN media m ON m.id = wm.media_id
                WHERE wm.workspace_id = ? AND m.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> new OwnedMedia(
                        rs.getLong("id"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        nullableLong(rs, "duration_ms"),
                        rs.getLong("size_bytes"),
                        rs.getString("status")),
                workspaceId,
                ownerId,
                mediaUid);
        return rows.stream().findFirst();
    }

    public List<WorkspaceSummary> listSummaries(String ownerId) {
        return jdbcTemplate.query(
                """
                SELECT w.id, w.workspace_uid, w.name, w.category, w.version,
                       w.created_at, w.updated_at,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL) AS media_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status = 'READY') AS ready_index_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status IN ('QUEUED','RUNNING')) AS indexing_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status = 'FAILED') AS failed_index_count,
                       (SELECT COUNT(*) FROM study_thread t WHERE t.workspace_id = w.id) AS thread_count
                FROM study_workspace w
                WHERE w.owner_id = ? AND w.archived_at IS NULL
                ORDER BY w.updated_at DESC, w.id DESC
                """,
                (rs, rowNum) -> new WorkspaceSummary(
                        rs.getString("workspace_uid"),
                        rs.getString("name"),
                        rs.getString("category"),
                        rs.getLong("version"),
                        rs.getInt("media_count"),
                        rs.getInt("ready_index_count"),
                        rs.getInt("indexing_count"),
                        rs.getInt("failed_index_count"),
                        rs.getInt("thread_count"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                ownerId);
    }

    public Optional<WorkspaceSummary> findSummary(String ownerId, String workspaceUid) {
        List<WorkspaceSummary> rows = jdbcTemplate.query(
                """
                SELECT w.id, w.workspace_uid, w.name, w.category, w.version,
                       w.created_at, w.updated_at,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL) AS media_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status = 'READY') AS ready_index_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status IN ('QUEUED','RUNNING')) AS indexing_count,
                       (SELECT COUNT(*)
                        FROM study_workspace_media wm
                        JOIN media m ON m.id = wm.media_id
                        LEFT JOIN study_media_index smi ON smi.id = (
                            SELECT MAX(i.id) FROM study_media_index i
                            WHERE i.media_id = m.id AND i.status <> 'DELETED')
                        WHERE wm.workspace_id = w.id AND m.deleted_at IS NULL
                          AND smi.status = 'FAILED') AS failed_index_count,
                       (SELECT COUNT(*) FROM study_thread t WHERE t.workspace_id = w.id) AS thread_count
                FROM study_workspace w
                WHERE w.owner_id = ? AND w.workspace_uid = ? AND w.archived_at IS NULL
                """,
                (rs, rowNum) -> new WorkspaceSummary(
                        rs.getString("workspace_uid"),
                        rs.getString("name"),
                        rs.getString("category"),
                        rs.getLong("version"),
                        rs.getInt("media_count"),
                        rs.getInt("ready_index_count"),
                        rs.getInt("indexing_count"),
                        rs.getInt("failed_index_count"),
                        rs.getInt("thread_count"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                ownerId,
                workspaceUid);
        return rows.stream().findFirst();
    }

    public List<WorkspaceMember> listMembers(long workspaceId) {
        return jdbcTemplate.query(
                """
                SELECT m.media_uid, m.display_name, m.duration_ms, m.size_bytes,
                       m.status AS media_status, wm.sort_order,
                       smi.index_job_uid, smi.status AS index_status, smi.stage AS index_stage,
                       smi.index_version, smi.chunk_count, smi.transcript_granularity,
                       smi.failure_code, smi.failure_message, smi.indexed_at,
                       tj.done_parts, tj.total_parts
                FROM study_workspace_media wm
                JOIN media m ON m.id = wm.media_id
                LEFT JOIN study_media_index smi ON smi.id = (
                    SELECT MAX(i.id) FROM study_media_index i
                    WHERE i.media_id = m.id AND i.status <> 'DELETED'
                )
                LEFT JOIN media_transcription_job tj ON tj.media_id = m.id
                WHERE wm.workspace_id = ? AND m.deleted_at IS NULL
                ORDER BY wm.sort_order ASC, wm.id ASC
                """,
                (rs, rowNum) -> new WorkspaceMember(
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        nullableLong(rs, "duration_ms"),
                        rs.getLong("size_bytes"),
                        rs.getString("media_status"),
                        rs.getInt("sort_order"),
                        rs.getString("index_job_uid"),
                        rs.getString("index_status") == null ? "NONE" : rs.getString("index_status"),
                        rs.getString("index_stage"),
                        nullableInt(rs, "done_parts"),
                        nullableInt(rs, "total_parts"),
                        nullableInt(rs, "index_version"),
                        rs.getObject("chunk_count") == null ? 0 : rs.getInt("chunk_count"),
                        rs.getString("transcript_granularity") == null
                                ? "NONE"
                                : rs.getString("transcript_granularity"),
                        rs.getString("failure_code"),
                        rs.getString("failure_message"),
                        nullableInstant(rs.getTimestamp("indexed_at"))),
                workspaceId);
    }

    public List<String> filterOwnedAnalysisRunUids(String ownerId, Collection<String> analysisUids) {
        if (analysisUids == null || analysisUids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(analysisUids.size(), "?"));
        List<Object> args = new ArrayList<>(analysisUids.size() + 1);
        args.add(ownerId);
        args.addAll(analysisUids);
        return jdbcTemplate.queryForList(
                """
                SELECT r.run_uid
                FROM analysis_run r
                JOIN media m ON m.id = r.media_id
                WHERE r.owner_id = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                  AND r.run_uid IN (""" + placeholders + ")",
                String.class,
                prepend(ownerId, args));
    }

    public List<LegacyLink> findOwnedLegacyLinks(String ownerId, Collection<String> analysisUids) {
        if (analysisUids == null || analysisUids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(analysisUids.size(), "?"));
        List<Object> args = new ArrayList<>(analysisUids.size() + 2);
        args.add(ownerId);
        args.add(ownerId);
        args.addAll(analysisUids);
        return jdbcTemplate.query(
                """
                SELECT r.run_uid, m.media_uid, r.goal, r.status, r.created_at
                FROM analysis_run r
                JOIN media m ON m.id = r.media_id
                WHERE r.owner_id = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                  AND r.run_uid IN (""" + placeholders + ") ORDER BY r.created_at DESC, r.id DESC",
                (rs, rowNum) -> new LegacyLink(
                        rs.getString("run_uid"),
                        rs.getString("media_uid"),
                        rs.getString("goal"),
                        rs.getString("status"),
                        instant(rs.getTimestamp("created_at"))),
                args.toArray());
    }

    public boolean isMediaInAnyActiveWorkspace(String ownerId, long mediaId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM study_workspace_media wm
                JOIN study_workspace w ON w.id = wm.workspace_id
                WHERE wm.media_id = ? AND w.owner_id = ? AND w.archived_at IS NULL
                """,
                Integer.class,
                mediaId,
                ownerId);
        return count != null && count > 0;
    }

    private static Object[] prepend(String first, List<Object> rest) {
        List<Object> all = new ArrayList<>(rest.size() + 1);
        all.add(first);
        all.addAll(rest);
        return all.toArray();
    }

    private static WorkspaceRow workspaceRow(ResultSet rs) throws SQLException {
        return new WorkspaceRow(
                rs.getLong("id"),
                rs.getString("workspace_uid"),
                rs.getString("owner_id"),
                rs.getString("name"),
                rs.getString("category"),
                rs.getString("source_local_key"),
                rs.getString("legacy_links_json"),
                rs.getLong("version"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        Object value = rs.getObject(col);
        return value == null ? null : ((Number) value).longValue();
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        Object value = rs.getObject(col);
        return value == null ? null : ((Number) value).intValue();
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    private static String nullableInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    public record WorkspaceRow(
            long id,
            String workspaceUid,
            String ownerId,
            String name,
            String category,
            String sourceLocalKey,
            String legacyLinksJson,
            long version,
            String createdAt,
            String updatedAt) {
    }

    public record OwnedMedia(
            long id,
            String mediaUid,
            String displayName,
            Long durationMs,
            long sizeBytes,
            String status) {
    }
}
