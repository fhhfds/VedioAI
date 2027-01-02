package com.vedioai.server.study.service;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.study.domain.StudyCitationVerifier;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.exception.StudyApiException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyWikiService {
    private static final Set<String> KINDS = Set.of("CONCEPT", "FORMULA", "PITFALL", "EXAMPLE");
    private static final Set<String> RELATION_TYPES = Set.of("RELATED", "PREREQUISITE", "CONTRASTS");
    private static final String CARD_QUERY = """
            SELECT c.id, c.card_uid, c.workspace_id, w.workspace_uid, c.kind, c.title,
                   c.body, c.version, c.manually_edited, c.updated_at, t.turn_uid
            FROM wiki_card c JOIN study_workspace w ON w.id = c.workspace_id
            LEFT JOIN study_turn t ON t.id = c.turn_id
            WHERE c.owner_id = ? AND w.owner_id = c.owner_id AND w.archived_at IS NULL
            """;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StudyChatService chat;
    private final StudyCitationVerifier verifier;

    public StudyWikiService(JdbcTemplate db, ObjectMapper json, StudyChatService chat, StudyCitationVerifier verifier) {
        this.db = db;
        this.json = json;
        this.chat = chat;
        this.verifier = verifier;
    }

    @Transactional(readOnly = true)
    public List<Card> list(String owner, String workspace) {
        long workspaceId = activeWorkspace(owner, workspace, false);
        return db.query(CARD_QUERY + " AND c.workspace_id = ? ORDER BY c.updated_at DESC, c.id DESC",
                this::row, owner, workspaceId).stream().map(row -> card(owner, row)).toList();
    }

    @Transactional(readOnly = true)
    public Card get(String owner, String cardId) {
        return card(owner, find(owner, cardId));
    }

    @Transactional
    public Card create(String owner, String workspace, String turnId, List<String> citationIds,
            String kind, String title, String body) {
        validate(kind, title, body);
        long workspaceId = activeWorkspace(owner, workspace, true);
        var turn = chat.getTurn(owner, turnId);
        if (!workspace.equals(turn.workspaceId())) throw missing();
        if (!"COMPLETED".equals(turn.status())) throw invalid("请选择已完成的回答");
        Set<String> requested = new HashSet<>(citationIds);
        List<CitationView> attachments = turn.citations().stream()
                .filter(citation -> citation.clickable() && requested.contains(citation.citationId())).toList();
        if (requested.isEmpty() || attachments.size() != requested.size()) throw invalid("请选择当前课程可访问的引用");
        String uid = "card_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO wiki_card (card_uid, workspace_id, owner_id, turn_id, kind, title, body)
                SELECT ?, ?, ?, t.id, ?, ?, ? FROM study_turn t
                WHERE t.turn_uid = ? AND t.workspace_id = ? AND t.owner_id = ?
                """, uid, workspaceId, owner, kind, title.strip(), body.strip(), turnId, workspaceId, owner);
        CardRow inserted = find(owner, uid);
        int order = 0;
        for (CitationView citation : attachments) {
            int added = db.update("""
                    INSERT INTO wiki_card_anchor (card_id, evidence_id, media_id, sort_order, citation_json)
                    SELECT ?, ?, m.id, ?, ? FROM media m
                    JOIN study_workspace_media wm ON wm.media_id = m.id AND wm.workspace_id = ?
                    WHERE m.owner_id = ? AND m.media_uid = ? AND m.status = 'READY' AND m.deleted_at IS NULL
                    """, inserted.id(), citation.citationId(), order++, encode(citation), workspaceId, owner, citation.mediaId());
            if (added != 1) throw invalid("引用素材已不可用");
        }
        return card(owner, inserted);
    }

    @Transactional
    public Card update(String owner, String uid, long version, String kind, String title, String body) {
        validate(kind, title, body);
        CardRow row = find(owner, uid);
        activeWorkspace(owner, row.workspaceUid(), true);
        int updated = db.update("""
                UPDATE wiki_card SET kind = ?, title = ?, body = ?, manually_edited = TRUE, version = version + 1
                WHERE id = ? AND version = ?
                """, kind, title.strip(), body.strip(), row.id(), version);
        if (updated != 1) throw conflict(owner, uid);
        return get(owner, uid);
    }

    @Transactional
    public void delete(String owner, String uid, long version) {
        CardRow row = find(owner, uid);
        activeWorkspace(owner, row.workspaceUid(), true);
        if (db.update("DELETE FROM wiki_card WHERE id = ? AND version = ?", row.id(), version) != 1) {
            throw conflict(owner, uid);
        }
    }

    @Transactional
    public Card createFromExtract(String owner, long workspaceId, long sourceMediaId,
            String kind, String title, String body, List<CitationView> anchors) {
        validate(kind, title, body);
        if (anchors.isEmpty()) throw invalid("候选卡片缺少有效出处");
        String uid = "card_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO wiki_card (card_uid, workspace_id, owner_id, turn_id, source_media_id, kind, title, body)
                VALUES (?, ?, ?, NULL, ?, ?, ?, ?)
                """, uid, workspaceId, owner, sourceMediaId, kind, title.strip(), body.strip());
        CardRow inserted = find(owner, uid);
        int order = 0;
        for (CitationView citation : anchors) {
            String key = anchorKey(citation);
            int added = db.update("""
                    INSERT IGNORE INTO wiki_card_anchor (card_id, evidence_id, media_id, sort_order, citation_json)
                    SELECT ?, ?, m.id, ?, ? FROM media m
                    JOIN study_workspace_media wm ON wm.media_id = m.id AND wm.workspace_id = ?
                    WHERE m.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                    """, inserted.id(), key, order++, encode(citation), workspaceId, owner, citation.mediaId());
            if (added != 1) throw invalid("引用素材已不可用");
        }
        return card(owner, inserted);
    }

    @Transactional
    public Card mergeAnchors(String owner, String targetCardUid, long expectedVersion,
            String appendBody, List<CitationView> anchors) {
        CardRow target = find(owner, targetCardUid);
        activeWorkspace(owner, target.workspaceUid(), true);
        String nextBody = target.body();
        boolean bodyChanged = appendBody != null && !appendBody.isBlank();
        if (bodyChanged) {
            nextBody = (target.body().stripTrailing() + "\n\n" + appendBody.strip());
            if (nextBody.length() > 6000) throw invalid("合并后正文超过 6000 字");
        }
        int updated = db.update("""
                UPDATE wiki_card SET body = ?, version = version + 1
                WHERE id = ? AND version = ?
                """, nextBody, target.id(), expectedVersion);
        if (updated != 1) throw conflict(owner, targetCardUid);
        Integer nextOrder = db.queryForObject(
                "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM wiki_card_anchor WHERE card_id = ?",
                Integer.class, target.id());
        int order = nextOrder == null ? 0 : nextOrder;
        for (CitationView citation : anchors) {
            String key = anchorKey(citation);
            db.update("""
                    INSERT IGNORE INTO wiki_card_anchor (card_id, evidence_id, media_id, sort_order, citation_json)
                    SELECT ?, ?, m.id, ?, ? FROM media m
                    WHERE m.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                    """, target.id(), key, order++, encode(citation), owner, citation.mediaId());
        }
        return get(owner, targetCardUid);
    }

    @Transactional(readOnly = true)
    public List<CardRelation> listRelations(String owner, String cardUid) {
        CardRow card = find(owner, cardUid);
        return db.query("""
                SELECT 'OUT' AS direction, r.relation_type, c.card_uid, c.kind, c.title
                FROM wiki_card_relation r JOIN wiki_card c ON c.id = r.target_card_id
                WHERE r.workspace_id = ? AND r.owner_id = ? AND r.source_card_id = ?
                UNION ALL
                SELECT 'IN' AS direction, r.relation_type, c.card_uid, c.kind, c.title
                FROM wiki_card_relation r JOIN wiki_card c ON c.id = r.source_card_id
                WHERE r.workspace_id = ? AND r.owner_id = ? AND r.target_card_id = ?
                ORDER BY direction DESC, title ASC
                """, (rs, i) -> new CardRelation(rs.getString("direction"), rs.getString("relation_type"),
                rs.getString("card_uid"), rs.getString("kind"), rs.getString("title")),
                card.workspaceId(), owner, card.id(), card.workspaceId(), owner, card.id());
    }

    @Transactional
    public List<CardRelation> addRelation(String owner, String sourceCardUid, String targetCardUid, String relationType) {
        if (!RELATION_TYPES.contains(relationType)) throw invalid("关联类型无效");
        if (sourceCardUid.equals(targetCardUid)) throw invalid("不能关联卡片自身");
        CardRow source = find(owner, sourceCardUid);
        CardRow target = find(owner, targetCardUid);
        if (source.workspaceId() != target.workspaceId()) throw missing();
        activeWorkspace(owner, source.workspaceUid(), true);
        db.update("""
                INSERT IGNORE INTO wiki_card_relation (workspace_id, owner_id, source_card_id, target_card_id, relation_type)
                VALUES (?, ?, ?, ?, ?)
                """, source.workspaceId(), owner, source.id(), target.id(), relationType);
        return listRelations(owner, sourceCardUid);
    }

    @Transactional
    public List<CardRelation> deleteRelation(String owner, String sourceCardUid, String targetCardUid, String relationType) {
        CardRow source = find(owner, sourceCardUid);
        CardRow target = find(owner, targetCardUid);
        if (source.workspaceId() != target.workspaceId()) throw missing();
        activeWorkspace(owner, source.workspaceUid(), true);
        db.update("""
                DELETE FROM wiki_card_relation
                WHERE workspace_id = ? AND owner_id = ? AND source_card_id = ? AND target_card_id = ? AND relation_type = ?
                """, source.workspaceId(), owner, source.id(), target.id(), relationType);
        return listRelations(owner, sourceCardUid);
    }

    public List<CitationView> refreshAnchors(String owner, long workspaceId, List<CitationView> anchors) {
        return verifier.refreshClickability(owner, workspaceId, anchors);
    }

    long cardDbId(String owner, String cardUid) {
        return find(owner, cardUid).id();
    }

    private static String anchorKey(CitationView citation) {
        String raw = citation.chunkUid() != null && !citation.chunkUid().isBlank()
                ? citation.chunkUid() + ":" + citation.startMs()
                : citation.citationId();
        return raw.length() <= 64 ? raw : raw.substring(0, 64);
    }

    long activeWorkspace(String owner, String workspace, boolean lock) {
        return db.queryForList("""
                SELECT id FROM study_workspace WHERE owner_id = ? AND workspace_uid = ? AND archived_at IS NULL
                """ + (lock ? " FOR UPDATE" : ""), Long.class, owner, workspace)
                .stream().findFirst().orElseThrow(StudyWikiService::missing);
    }

    private CardRow find(String owner, String uid) {
        return db.query(CARD_QUERY + " AND c.card_uid = ?", this::row, owner, uid)
                .stream().findFirst().orElseThrow(StudyWikiService::missing);
    }

    private CardRow row(java.sql.ResultSet rs, int number) throws java.sql.SQLException {
        return new CardRow(rs.getLong("id"), rs.getString("card_uid"), rs.getLong("workspace_id"),
                rs.getString("workspace_uid"), rs.getString("turn_uid"), rs.getString("kind"), rs.getString("title"),
                rs.getString("body"), rs.getLong("version"), rs.getBoolean("manually_edited"),
                rs.getTimestamp("updated_at").toInstant().toString());
    }

    private Card card(String owner, CardRow row) {
        List<CitationView> anchors = db.query("SELECT citation_json FROM wiki_card_anchor WHERE card_id = ? ORDER BY sort_order",
                (rs, index) -> decode(rs.getString(1), CitationView.class), row.id());
        return new Card(row.uid(), row.workspaceUid(), row.turnUid(), row.kind(), row.title(), row.body(), row.version(),
                row.edited(), row.updatedAt(), verifier.refreshClickability(owner, row.workspaceId(), anchors));
    }

    private StudyApiException conflict(String owner, String uid) {
        // The conflicting writer may have committed after this transaction's snapshot.
        List<Long> latest = db.queryForList("SELECT version FROM wiki_card WHERE owner_id = ? AND card_uid = ? FOR UPDATE",
                Long.class, owner, uid);
        if (latest.isEmpty()) return missing();
        return new StudyApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "卡片已更新，草稿仍可继续编辑",
                Map.of("latestVersion", latest.getFirst()));
    }

    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Cannot encode study data", error); }
    }

    <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Cannot decode study data", error); }
    }

    private static void validate(String kind, String title, String body) {
        if (!KINDS.contains(kind) || title.isBlank() || title.length() > 255 || body.isBlank() || body.length() > 6000) {
            throw invalid("卡片类型、标题或正文无效");
        }
    }

    static StudyApiException invalid(String message) {
        return new StudyApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", message);
    }

    static StudyApiException missing() {
        return new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "课程或卡片不存在");
    }

    private record CardRow(long id, String uid, long workspaceId, String workspaceUid, String turnUid,
            String kind, String title, String body, long version, boolean edited, String updatedAt) { }

    public record Card(String cardId, String workspaceId, String turnId, String kind, String title, String body,
            long version, boolean manuallyEdited, String updatedAt, List<CitationView> anchors) { }

    public record CardRelation(String direction, String relationType, String cardId, String kind, String title) { }
}
