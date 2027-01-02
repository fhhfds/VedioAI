package com.vedioai.server.study.service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.exception.StudyApiException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyNoteService {
    private static final String NOTE_QUERY = """
            SELECT n.id, n.note_uid, n.workspace_id, w.workspace_uid, n.title, n.body, n.version, n.created_at, n.updated_at
            FROM study_note n JOIN study_workspace w ON w.id = n.workspace_id
            WHERE n.owner_id = ? AND w.owner_id = n.owner_id AND w.archived_at IS NULL
            """;

    private final JdbcTemplate db;
    private final StudyWikiService wiki;
    private final StudyChatService chat;
    private final ArtifactService artifacts;
    private final FileStore files;

    public StudyNoteService(JdbcTemplate db, StudyWikiService wiki, StudyChatService chat,
            ArtifactService artifacts, FileStore files) {
        this.db = db;
        this.wiki = wiki;
        this.chat = chat;
        this.artifacts = artifacts;
        this.files = files;
    }

    @Transactional(readOnly = true)
    public List<NoteView> list(String owner, String workspace) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        return db.query(NOTE_QUERY + " AND n.workspace_id = ? ORDER BY n.updated_at DESC, n.id DESC",
                this::row, owner, workspaceId).stream().map(row -> view(owner, row)).toList();
    }

    @Transactional(readOnly = true)
    public NoteView get(String owner, String noteUid) {
        return view(owner, find(owner, noteUid));
    }

    @Transactional
    public NoteView create(String owner, String workspace, String title, String body,
            String turnId, List<String> citationIds, String cardId) {
        String safeTitle = normalizeTitle(title);
        String safeBody = normalizeBody(body);
        long workspaceId = wiki.activeWorkspace(owner, workspace, true);
        List<CitationView> anchors = resolveSeedAnchors(owner, workspace, turnId, citationIds, cardId);
        String uid = "snote_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO study_note (note_uid, workspace_id, owner_id, title, body, version)
                VALUES (?, ?, ?, ?, ?, 1)
                """, uid, workspaceId, owner, safeTitle, safeBody);
        NoteRow inserted = find(owner, uid);
        attachAnchors(owner, workspaceId, inserted.id(), anchors);
        return view(owner, inserted);
    }

    @Transactional
    public NoteView update(String owner, String noteUid, long version, String title, String body) {
        String safeTitle = normalizeTitle(title);
        String safeBody = normalizeBody(body);
        NoteRow row = find(owner, noteUid);
        wiki.activeWorkspace(owner, row.workspaceUid(), true);
        int updated = db.update("""
                UPDATE study_note SET title = ?, body = ?, version = version + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND version = ?
                """, safeTitle, safeBody, row.id(), version);
        if (updated != 1) throw conflict(owner, noteUid);
        return get(owner, noteUid);
    }

    @Transactional
    public NoteView append(String owner, String noteUid, long version, String excerpt,
            String turnId, List<String> citationIds, String cardId) {
        NoteRow row = find(owner, noteUid);
        wiki.activeWorkspace(owner, row.workspaceUid(), true);
        List<CitationView> anchors = resolveSeedAnchors(owner, row.workspaceUid(), turnId, citationIds, cardId);
        String snippet = excerpt == null ? "" : excerpt.strip();
        if (snippet.isEmpty() && cardId != null && !cardId.isBlank()) {
            var card = wiki.get(owner, cardId);
            snippet = "## " + card.title() + "\n" + card.body();
        }
        if (snippet.isEmpty()) throw StudyWikiService.invalid("缺少可追加的内容");
        String nextBody = (row.body().isBlank() ? snippet : row.body().stripTrailing() + "\n\n" + snippet);
        if (nextBody.length() > 60_000) throw StudyWikiService.invalid("笔记正文超过 60000 字");
        int updated = db.update("""
                UPDATE study_note SET body = ?, version = version + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND version = ?
                """, nextBody, row.id(), version);
        if (updated != 1) throw conflict(owner, noteUid);
        attachAnchors(owner, row.workspaceId(), row.id(), anchors);
        return get(owner, noteUid);
    }

    @Transactional
    public void delete(String owner, String noteUid, long expectedVersion) {
        NoteRow row = find(owner, noteUid);
        wiki.activeWorkspace(owner, row.workspaceUid(), true);
        if (db.update("DELETE FROM study_note WHERE id = ? AND version = ?", row.id(), expectedVersion) != 1) {
            throw conflict(owner, noteUid);
        }
    }

    public ExportView exportMarkdown(String owner, String noteUid) {
        NoteRow row = find(owner, noteUid);
        String workspaceName = db.queryForObject(
                "SELECT name FROM study_workspace WHERE id = ? AND owner_id = ? AND archived_at IS NULL",
                String.class, row.workspaceId(), owner);
        NoteView note = view(owner, row);
        String markdown = buildMarkdown(workspaceName == null ? note.workspaceId() : workspaceName, note);
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        String sourceUid = note.noteId() + ":v" + note.version();
        String fileName = "note-" + note.noteId() + "-v" + note.version() + ".md";
        String objectKey = "exports/study-notes/" + fileName;
        try {
            var stored = files.storeExport(objectKey, new ByteArrayInputStream(bytes), bytes.length,
                    "text/markdown; charset=utf-8");
            String artifactId = artifacts.registerCourseNote(
                    owner, row.workspaceId(), sourceUid, stored.objectKey(), fileName, stored.sizeBytes());
            return new ExportView(artifactId, fileName, stored.sizeBytes(), note.version());
        } catch (java.io.IOException error) {
            throw new StudyApiException(HttpStatus.INTERNAL_SERVER_ERROR, "EXPORT_FAILED", "导出笔记失败");
        }
    }

    private List<CitationView> resolveSeedAnchors(String owner, String workspace,
            String turnId, List<String> citationIds, String cardId) {
        if (cardId != null && !cardId.isBlank()) {
            var card = wiki.get(owner, cardId);
            if (!workspace.equals(card.workspaceId())) throw StudyWikiService.missing();
            return card.anchors();
        }
        if (turnId == null || turnId.isBlank()) return List.of();
        var turn = chat.getTurn(owner, turnId);
        if (!workspace.equals(turn.workspaceId())) throw StudyWikiService.missing();
        if (!"COMPLETED".equals(turn.status())) throw StudyWikiService.invalid("请选择已完成的回答");
        if (citationIds == null || citationIds.isEmpty()) {
            return turn.citations().stream().filter(CitationView::clickable).toList();
        }
        Set<String> requested = new LinkedHashSet<>(citationIds);
        return turn.citations().stream().filter(c -> c.clickable() && requested.contains(c.citationId())).toList();
    }

    private void attachAnchors(String owner, long workspaceId, long noteId, List<CitationView> anchors) {
        if (anchors.isEmpty()) return;
        Integer next = db.queryForObject(
                "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM study_note_anchor WHERE note_id = ?",
                Integer.class, noteId);
        int order = next == null ? 0 : next;
        for (CitationView anchor : anchors) {
            String key = anchorKey(anchor);
            db.update("""
                    INSERT IGNORE INTO study_note_anchor (note_id, evidence_id, media_id, sort_order, citation_json)
                    SELECT ?, ?, m.id, ?, ? FROM media m
                    JOIN study_workspace_media wm ON wm.media_id = m.id AND wm.workspace_id = ?
                    WHERE m.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                    """, noteId, key, order++, wiki.encode(anchor), workspaceId, owner, anchor.mediaId());
        }
    }

    private NoteRow find(String owner, String noteUid) {
        return db.query(NOTE_QUERY + " AND n.note_uid = ?", this::row, owner, noteUid)
                .stream().findFirst().orElseThrow(StudyNoteService::missing);
    }

    private NoteRow row(ResultSet rs, int index) throws SQLException {
        return new NoteRow(rs.getLong("id"), rs.getString("note_uid"), rs.getLong("workspace_id"),
                rs.getString("workspace_uid"), rs.getString("title"), rs.getString("body"), rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant().toString(),
                rs.getTimestamp("updated_at").toInstant().toString());
    }

    private NoteView view(String owner, NoteRow row) {
        List<CitationView> anchors = db.query(
                "SELECT citation_json FROM study_note_anchor WHERE note_id = ? ORDER BY sort_order",
                (rs, i) -> wiki.decode(rs.getString(1), CitationView.class), row.id());
        return new NoteView(row.noteUid(), row.workspaceUid(), row.title(), row.body(), row.version(),
                wiki.refreshAnchors(owner, row.workspaceId(), anchors), row.createdAt(), row.updatedAt());
    }

    private StudyApiException conflict(String owner, String noteUid) {
        List<Long> latest = db.queryForList(
                "SELECT version FROM study_note WHERE owner_id = ? AND note_uid = ? FOR UPDATE",
                Long.class, owner, noteUid);
        if (latest.isEmpty()) return missing();
        return new StudyApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "笔记已更新，草稿仍可继续编辑",
                Map.of("latestVersion", latest.getFirst()));
    }

    static String buildMarkdown(String workspaceName, NoteView note) {
        StringBuilder out = new StringBuilder();
        out.append("# ").append(note.title()).append("\n\n");
        out.append("- 课程：").append(workspaceName).append("\n");
        out.append("- 版本：v").append(note.version()).append("\n\n");
        out.append(note.body().stripTrailing()).append("\n");
        if (!note.anchors().isEmpty()) {
            out.append("\n## 来源索引\n\n");
            for (CitationView anchor : note.anchors()) {
                long startMs = anchor.focus() != null ? anchor.focus().startMs() : anchor.startMs();
                String quote = (anchor.focus() != null ? anchor.focus().quote() : anchor.quote())
                        .replace('\n', ' ').replace('\r', ' ');
                String clock = formatClock(startMs) + "–" + formatClock(Math.max(startMs, anchor.endMs()));
                if (anchor.clickable()) {
                    long seconds = Math.max(0L, startMs / 1000L);
                    String link = "/study?workspaceId=" + note.workspaceId()
                            + "&mediaId=" + anchor.mediaId() + "&t=" + seconds;
                    out.append("- [").append(anchor.mediaTitle()).append(' ').append(clock)
                            .append("](").append(link).append(")：").append(quote).append('\n');
                } else {
                    out.append("- ").append(anchor.mediaTitle()).append(' ').append(clock)
                            .append("（来源不可用）：").append(quote).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static String anchorKey(CitationView anchor) {
        String raw = anchor.chunkUid() != null && !anchor.chunkUid().isBlank()
                ? anchor.chunkUid() + ":" + anchor.startMs()
                : anchor.mediaId() + ":" + anchor.startMs() + ":" + anchor.citationId();
        return raw.length() <= 128 ? raw : raw.substring(0, 128);
    }

    private static String formatClock(long ms) {
        long total = Math.max(0L, ms / 1000L);
        long hours = total / 3600;
        long minutes = (total % 3600) / 60;
        long seconds = total % 60;
        return hours > 0
                ? String.format("%d:%02d:%02d", hours, minutes, seconds)
                : String.format("%02d:%02d", minutes, seconds);
    }

    private static String normalizeTitle(String title) {
        String trimmed = title == null ? "" : title.strip();
        if (trimmed.isEmpty() || trimmed.length() > 255) throw StudyWikiService.invalid("笔记标题需为 1 至 255 字");
        return trimmed;
    }

    private static String normalizeBody(String body) {
        String trimmed = body == null ? "" : body;
        if (trimmed.length() > 60_000) throw StudyWikiService.invalid("笔记正文超过 60000 字");
        return trimmed;
    }

    private static StudyApiException missing() {
        return new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "笔记不存在");
    }

    private record NoteRow(long id, String noteUid, long workspaceId, String workspaceUid,
            String title, String body, long version, String createdAt, String updatedAt) { }

    public record NoteView(String noteId, String workspaceId, String title, String body, long version,
            List<CitationView> anchors, String createdAt, String updatedAt) { }

    public record ExportView(String artifactId, String fileName, long sizeBytes, long version) { }
}
