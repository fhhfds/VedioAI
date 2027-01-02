package com.vedioai.server.study.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Aggregates the signed-in user's recent and active background study tasks for the top-right popover. */
@Service
public class StudyTaskSummaryService {
    private final JdbcTemplate db;

    public StudyTaskSummaryService(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(readOnly = true)
    public List<TaskItem> listRecent(String owner) {
        List<TaskItem> items = new ArrayList<>();

        items.addAll(db.query("""
                SELECT smi.index_job_uid, m.media_uid, m.display_name, smi.status, smi.stage,
                       smi.failure_code, smi.updated_at, tj.done_parts, tj.total_parts,
                       (SELECT w.workspace_uid FROM study_workspace_media wm
                        JOIN study_workspace w ON w.id = wm.workspace_id
                        WHERE wm.media_id = m.id AND w.owner_id = ? AND w.archived_at IS NULL
                        ORDER BY w.updated_at DESC LIMIT 1) AS workspace_uid,
                       (SELECT w.name FROM study_workspace_media wm
                        JOIN study_workspace w ON w.id = wm.workspace_id
                        WHERE wm.media_id = m.id AND w.owner_id = ? AND w.archived_at IS NULL
                        ORDER BY w.updated_at DESC LIMIT 1) AS workspace_name
                FROM study_media_index smi
                JOIN media m ON m.id = smi.media_id
                LEFT JOIN media_transcription_job tj ON tj.media_id = m.id
                WHERE smi.owner_id = ? AND m.deleted_at IS NULL AND smi.status IN ('QUEUED','RUNNING','FAILED')
                  AND smi.id = (SELECT MAX(i2.id) FROM study_media_index i2
                                WHERE i2.media_id = smi.media_id AND i2.status <> 'DELETED')
                  AND smi.updated_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 7 DAY)
                ORDER BY smi.updated_at DESC LIMIT 10
                """, (rs, i) -> {
            int done = rs.getInt("done_parts");
            int total = rs.getInt("total_parts");
            Integer progress = total > 0 ? Math.min(100, (int) Math.round(done * 100.0 / total)) : null;
            return new TaskItem(rs.getString("index_job_uid"), "INDEX", rs.getString("display_name"),
                    rs.getString("status"), rs.getString("stage"), rs.getString("failure_code"),
                    rs.getString("workspace_uid"), rs.getString("workspace_name"),
                    rs.getString("media_uid"), "chat", progress,
                    rs.getTimestamp("updated_at").toInstant().toString());
        }, owner, owner, owner));

        items.addAll(db.query("""
                SELECT j.job_uid, w.workspace_uid, w.name, j.status, j.failure_code, j.updated_at
                FROM study_audio_job j JOIN study_workspace w ON w.id = j.workspace_id
                WHERE j.owner_id = ? AND w.archived_at IS NULL
                  AND j.status IN ('SCRIPT_QUEUED','SCRIPT_RUNNING','DRAFT','RENDER_QUEUED','RENDER_RUNNING','FAILED','UNKNOWN')
                  AND j.updated_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 7 DAY)
                ORDER BY j.updated_at DESC LIMIT 10
                """, (rs, i) -> new TaskItem(rs.getString("job_uid"), "AUDIO", "通勤听背 · " + rs.getString("name"),
                rs.getString("status"), rs.getString("status"), rs.getString("failure_code"),
                rs.getString("workspace_uid"), rs.getString("name"), null, "wiki", null,
                rs.getTimestamp("updated_at").toInstant().toString()), owner));

        items.addAll(db.query("""
                SELECT j.job_uid, w.workspace_uid, w.name, m.media_uid, m.display_name, j.status, j.failure_code, j.updated_at,
                       (SELECT COUNT(*) FROM wiki_extract_candidate c WHERE c.job_id = j.id AND c.status = 'PENDING') AS pending_count
                FROM wiki_extract_job j
                JOIN study_workspace w ON w.id = j.workspace_id
                JOIN media m ON m.id = j.media_id
                WHERE j.owner_id = ? AND w.archived_at IS NULL
                  AND (j.status IN ('QUEUED','RUNNING','FAILED','UNKNOWN')
                       OR (j.status = 'COMPLETED' AND EXISTS (
                           SELECT 1 FROM wiki_extract_candidate c WHERE c.job_id = j.id AND c.status = 'PENDING')))
                  AND j.updated_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 7 DAY)
                ORDER BY j.updated_at DESC LIMIT 8
                """, (rs, i) -> {
            String rawStatus = rs.getString("status");
            String status = "COMPLETED".equals(rawStatus) && rs.getInt("pending_count") > 0
                    ? "DRAFT" : rawStatus;
            return new TaskItem(rs.getString("job_uid"), "EXTRACT", "卡片抽取 · " + rs.getString("display_name"),
                    status, status, rs.getString("failure_code"),
                    rs.getString("workspace_uid"), rs.getString("name"), rs.getString("media_uid"), "wiki", null,
                    rs.getTimestamp("updated_at").toInstant().toString());
        }, owner));

        items.addAll(db.query("""
                SELECT j.job_uid, w.workspace_uid, w.name, j.status, j.failure_code, j.updated_at
                FROM study_quiz_job j JOIN study_workspace w ON w.id = j.workspace_id
                WHERE j.owner_id = ? AND w.archived_at IS NULL
                  AND j.status IN ('QUEUED','RUNNING','FAILED','UNKNOWN')
                  AND j.updated_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 7 DAY)
                ORDER BY j.updated_at DESC LIMIT 8
                """, (rs, i) -> new TaskItem(rs.getString("job_uid"), "QUIZ", "课程自测 · " + rs.getString("name"),
                rs.getString("status"), rs.getString("status"), rs.getString("failure_code"),
                rs.getString("workspace_uid"), rs.getString("name"), null, "quiz", null,
                rs.getTimestamp("updated_at").toInstant().toString()), owner));

        items.sort(Comparator.comparingInt(TaskItem::priority).thenComparing(TaskItem::updatedAt, Comparator.reverseOrder()));
        return items.size() > 16 ? items.subList(0, 16) : items;
    }

    public record TaskItem(String taskId, String kind, String title, String status, String stage,
            String failureCode, String workspaceId, String workspaceName, String mediaId,
            String tab, Integer progress, String updatedAt) {
        int priority() {
            if (status.endsWith("QUEUED") || status.endsWith("RUNNING")) return 0;
            if ("DRAFT".equals(status) || "UNKNOWN".equals(status)) return 1;
            return 2;
        }
    }
}
