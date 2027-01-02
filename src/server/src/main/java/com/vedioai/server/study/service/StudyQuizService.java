package com.vedioai.server.study.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.study.config.StudyAiConfig.StudyStreamingModelResolver;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.service.StudyAudioService.CardVersion;
import com.vedioai.server.study.service.StudyWikiService.Card;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyQuizService {
    private static final int MAX_ATTEMPTS = 3;
    private static final String JOB_VIEW = """
            SELECT j.*, w.workspace_uid FROM study_quiz_job j JOIN study_workspace w ON w.id = j.workspace_id
            WHERE j.owner_id = ? AND w.owner_id = j.owner_id
            """;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StudyWikiService wiki;
    private final StudyIndexRepository indexes;
    private final StudyProperties properties;
    private final StudyStreamingModelResolver models;

    public StudyQuizService(JdbcTemplate db, ObjectMapper json, StudyWikiService wiki,
            StudyIndexRepository indexes, StudyProperties properties, StudyStreamingModelResolver models) {
        this.db = db;
        this.json = json;
        this.wiki = wiki;
        this.indexes = indexes;
        this.properties = properties;
        this.models = models;
    }

    @Transactional
    public QuizJobView create(String owner, String workspace, List<CardVersion> cardSelections,
            List<String> mediaIds, Integer requestedCount) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, true);
        if (!models.isConfigured()) {
            throw new StudyApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_NOT_CONFIGURED", "未配置自测生成模型");
        }
        int count = requestedCount == null ? 4 : requestedCount;
        if (count < 1 || count > 10) throw StudyWikiService.invalid("题目数量需为 1 至 10");

        String sourceType;
        String sourcesJson;
        if (cardSelections != null && !cardSelections.isEmpty()) {
            List<Card> cards = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (CardVersion entry : cardSelections) {
                if (!seen.add(entry.cardId())) continue;
                Card card = wiki.get(owner, entry.cardId());
                if (!workspace.equals(card.workspaceId())) throw StudyWikiService.missing();
                if (card.version() != entry.version()) {
                    throw new StudyApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "卡片版本已变化，请刷新后重试",
                            Map.of("latestVersion", card.version()));
                }
                cards.add(card);
            }
            if (cards.size() > 12) throw StudyWikiService.invalid("最多选择 12 张卡片");
            sourceType = "CARDS";
            sourcesJson = wiki.encode(cards);
        } else if (mediaIds != null && !mediaIds.isEmpty()) {
            Set<String> allowed = new LinkedHashSet<>();
            for (var member : indexes.findActiveIndexedMembers(owner, workspaceId)) {
                allowed.add(member.mediaUid());
            }
            List<String> uniqueMedia = mediaIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
            if (uniqueMedia.isEmpty() || uniqueMedia.size() > 4) {
                throw StudyWikiService.invalid("请选择 1 至 4 个已索引视频");
            }
            for (String mediaId : uniqueMedia) {
                if (!allowed.contains(mediaId)) {
                    throw new StudyApiException(HttpStatus.CONFLICT, "MEDIA_INDEX_NOT_READY", "所选视频尚未完成索引");
                }
            }
            sourceType = "MEDIA";
            sourcesJson = wiki.encode(uniqueMedia);
        } else {
            throw StudyWikiService.invalid("请选择知识卡片或已索引视频");
        }

        String jobUid = "sqzj_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO study_quiz_job (job_uid, workspace_id, owner_id, source_type, sources_json, item_count, chat_model)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, jobUid, workspaceId, owner, sourceType, sourcesJson, count, properties.getModel());
        return getJob(owner, jobUid);
    }

    @Transactional(readOnly = true)
    public List<QuizJobView> listJobs(String owner, String workspace) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        return db.query(JOB_VIEW + " AND j.workspace_id = ? ORDER BY j.id DESC LIMIT 20",
                this::jobView, owner, workspaceId);
    }

    @Transactional(readOnly = true)
    public QuizJobView getJob(String owner, String jobUid) {
        return db.query(JOB_VIEW + " AND j.job_uid = ?", this::jobView, owner, jobUid)
                .stream().findFirst().orElseThrow(() -> missing("自测任务不存在"));
    }

    @Transactional(readOnly = true)
    public List<QuizItemView> listItems(String owner, String workspace, boolean wrongOnly) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        List<QuizItemView> all = db.query("""
                SELECT i.item_uid, j.job_uid, i.kind, i.stem, i.options_json, i.created_at,
                       (SELECT COUNT(*) FROM study_quiz_attempt a WHERE a.item_id = i.id AND a.owner_id = i.owner_id) AS attempt_count,
                       (SELECT COUNT(*) FROM study_quiz_attempt a WHERE a.item_id = i.id AND a.owner_id = i.owner_id AND a.is_correct = 0) AS wrong_count,
                       (SELECT a.is_correct FROM study_quiz_attempt a WHERE a.item_id = i.id AND a.owner_id = i.owner_id ORDER BY a.id DESC LIMIT 1) AS last_correct
                FROM study_quiz_item i
                JOIN study_quiz_job j ON j.id = i.job_id
                JOIN study_workspace w ON w.id = i.workspace_id
                WHERE i.owner_id = ? AND i.workspace_id = ? AND w.archived_at IS NULL
                ORDER BY i.id DESC
                """, (rs, idx) -> {
            int attempts = rs.getInt("attempt_count");
            Object lastObj = rs.getObject("last_correct");
            Boolean lastCorrect = lastObj == null ? null : rs.getBoolean("last_correct");
            return new QuizItemView(rs.getString("item_uid"), rs.getString("job_uid"), rs.getString("kind"),
                    rs.getString("stem"), decodeOptions(rs.getString("options_json")),
                    attempts > 0, lastCorrect, rs.getInt("wrong_count"),
                    rs.getTimestamp("created_at").toInstant().toString());
        }, owner, workspaceId);
        return wrongOnly ? all.stream().filter(item -> item.wrongCount() > 0).toList() : all;
    }

    @Transactional
    public QuizAttemptView submitAttempt(String owner, String itemUid, String selectedOption) {
        var rows = db.query("""
                SELECT i.id, i.item_uid, i.workspace_id, i.options_json, i.correct_option, i.explanation, i.anchors_json
                FROM study_quiz_item i JOIN study_workspace w ON w.id = i.workspace_id
                WHERE i.item_uid = ? AND i.owner_id = ? AND w.owner_id = i.owner_id AND w.archived_at IS NULL
                """, (rs, idx) -> new ItemSecret(rs.getLong("id"), rs.getString("item_uid"),
                rs.getLong("workspace_id"), decodeOptions(rs.getString("options_json")),
                rs.getString("correct_option"), rs.getString("explanation"),
                decodeCitations(rs.getString("anchors_json"))), itemUid, owner);
        if (rows.isEmpty()) throw missing("试题不存在");
        ItemSecret item = rows.getFirst();
        String chosen = selectedOption == null ? "" : selectedOption.strip().toUpperCase();
        boolean validOption = item.options().stream().anyMatch(opt -> opt.key().equalsIgnoreCase(chosen));
        if (!validOption) throw StudyWikiService.invalid("请选择有效的选项");
        boolean isCorrect = item.correctOption().equalsIgnoreCase(chosen);
        String attemptUid = "sqza_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO study_quiz_attempt (attempt_uid, item_id, workspace_id, owner_id, selected_option, is_correct)
                VALUES (?, ?, ?, ?, ?, ?)
                """, attemptUid, item.id(), item.workspaceId(), owner, chosen, isCorrect);
        String createdAt = db.queryForObject("SELECT created_at FROM study_quiz_attempt WHERE attempt_uid = ?",
                (rs, n) -> rs.getTimestamp(1).toInstant().toString(), attemptUid);
        return new QuizAttemptView(attemptUid, item.itemUid(), chosen, isCorrect, item.correctOption(),
                item.explanation(), wiki.refreshAnchors(owner, item.workspaceId(), item.anchors()), createdAt);
    }

    @Transactional(readOnly = true)
    public List<QuizAttemptView> listAttempts(String owner, String workspace, boolean wrongOnly) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        String sql = """
                SELECT a.attempt_uid, i.item_uid, a.selected_option, a.is_correct,
                       i.correct_option, i.explanation, i.anchors_json, a.created_at
                FROM study_quiz_attempt a
                JOIN study_quiz_item i ON i.id = a.item_id
                JOIN study_workspace w ON w.id = a.workspace_id
                WHERE a.owner_id = ? AND a.workspace_id = ? AND w.archived_at IS NULL
                """ + (wrongOnly ? " AND a.is_correct = 0" : "") + " ORDER BY a.id DESC LIMIT 100";
        return db.query(sql, (rs, idx) -> new QuizAttemptView(
                rs.getString("attempt_uid"), rs.getString("item_uid"), rs.getString("selected_option"),
                rs.getBoolean("is_correct"), rs.getString("correct_option"), rs.getString("explanation"),
                wiki.refreshAnchors(owner, workspaceId, decodeCitations(rs.getString("anchors_json"))),
                rs.getTimestamp("created_at").toInstant().toString()), owner, workspaceId);
    }

    @Transactional
    public Optional<Claim> claim(String jobUid) {
        List<Claim> jobs = db.query("""
                SELECT j.*, w.archived_at FROM study_quiz_job j JOIN study_workspace w ON w.id = j.workspace_id
                WHERE ((j.status = 'QUEUED' AND COALESCE(j.next_attempt_at <= UTC_TIMESTAMP(3), TRUE))
                   OR (j.status = 'RUNNING' AND j.lease_until < UTC_TIMESTAMP(3)))
                  AND (? IS NULL OR j.job_uid = ?)
                ORDER BY j.id LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                """, (rs, idx) -> new Claim(rs.getLong("id"), rs.getString("job_uid"), rs.getString("owner_id"),
                rs.getLong("workspace_id"), rs.getString("status"), rs.getString("source_type"),
                rs.getString("sources_json"), rs.getInt("item_count"), rs.getString("chat_model"),
                rs.getInt("attempt_no") + 1, rs.getLong("fence_token") + 1,
                rs.getTimestamp("archived_at") != null), jobUid, jobUid);
        if (jobs.isEmpty()) return Optional.empty();
        Claim claim = jobs.getFirst();
        db.update("""
                UPDATE study_quiz_job SET status = 'RUNNING', fence_token = ?, attempt_no = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE), failure_code = NULL WHERE id = ?
                """, claim.fence(), claim.attempt(), claim.id());
        return Optional.of(claim);
    }

    public boolean renew(Claim job) {
        return db.update("""
                UPDATE study_quiz_job SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """, job.id(), job.fence()) == 1;
    }

    @Transactional
    public boolean complete(Claim job, List<GeneratedItem> items) {
        int updated = db.update("""
                UPDATE study_quiz_job SET status = 'COMPLETED', lease_until = NULL, next_attempt_at = NULL
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """, job.id(), job.fence());
        if (updated != 1) return false;
        for (GeneratedItem item : items) {
            db.update("""
                    INSERT INTO study_quiz_item (item_uid, job_id, workspace_id, owner_id, kind, stem,
                        options_json, correct_option, explanation, anchors_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, "sqzi_" + UUID.randomUUID().toString().replace("-", ""),
                    job.id(), job.workspaceId(), job.ownerId(), item.kind(), item.stem(),
                    wiki.encode(item.options()), item.correctOption(), item.explanation(),
                    wiki.encode(item.anchors()));
        }
        return true;
    }

    public void fail(Claim job, String code, boolean retry, boolean unknown) {
        if (retry && job.attempt() < MAX_ATTEMPTS) {
            db.update("""
                    UPDATE study_quiz_job SET status = 'QUEUED', failure_code = ?, lease_until = NULL,
                        next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND)
                    WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                    """, code, 5 * job.attempt(), job.id(), job.fence());
        } else {
            db.update("""
                    UPDATE study_quiz_job SET status = ?, failure_code = ?, lease_until = NULL
                    WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                    """, unknown ? "UNKNOWN" : "FAILED", code, job.id(), job.fence());
        }
    }

    public static List<GeneratedItem> validateGeneratedItems(
            com.fasterxml.jackson.databind.JsonNode root,
            Map<String, List<CitationView>> sourceAnchors,
            int maxItems) {
        var array = root.isArray() ? root : root.path("items");
        if (!array.isArray()) return List.of();
        List<GeneratedItem> result = new ArrayList<>();
        for (var node : array) {
            if (result.size() >= maxItems) break;
            String kind = node.path("kind").asText("").trim().toUpperCase();
            String stem = node.path("stem").asText("").trim();
            String answer = node.path("correctOption").asText("").trim().toUpperCase();
            String explanation = node.path("explanation").asText("").trim();
            if (stem.isEmpty() || stem.length() > 1000 || explanation.isEmpty()) continue;

            List<QuizOption> options;
            if ("TRUE_FALSE".equals(kind)) {
                options = List.of(new QuizOption("TRUE", "正确"), new QuizOption("FALSE", "错误"));
                if (!Set.of("TRUE", "FALSE").contains(answer)) continue;
            } else if ("SINGLE_CHOICE".equals(kind)) {
                options = new ArrayList<>();
                Set<String> seenKeys = new LinkedHashSet<>();
                for (var opt : node.path("options")) {
                    String k = opt.path("key").asText("").trim().toUpperCase();
                    String text = opt.path("text").asText("").trim();
                    if (k.isEmpty() || k.length() > 16 || text.isEmpty() || !seenKeys.add(k)) continue;
                    options.add(new QuizOption(k, text));
                }
                if (options.size() < 2 || options.size() > 6 || !seenKeys.contains(answer)) continue;
            } else {
                continue;
            }

            Map<String, CitationView> resolved = new LinkedHashMap<>();
            var refs = node.path("sourceIds");
            if (refs.isArray()) {
                for (var ref : refs) {
                    var list = sourceAnchors.get(ref.asText(""));
                    if (list != null) {
                        for (CitationView c : list) resolved.putIfAbsent(c.citationId() + ":" + c.startMs(), c);
                    }
                }
            }
            if (resolved.isEmpty()) continue;
            result.add(new GeneratedItem(kind, stem, options, answer,
                    explanation.length() > 2000 ? explanation.substring(0, 2000) : explanation,
                    List.copyOf(resolved.values())));
        }
        return result;
    }

    private QuizJobView jobView(ResultSet rs, int idx) throws SQLException {
        return new QuizJobView(rs.getString("job_uid"), rs.getString("workspace_uid"), rs.getString("source_type"),
                rs.getInt("item_count"), rs.getString("status"), rs.getString("failure_code"),
                rs.getTimestamp("created_at").toInstant().toString(),
                rs.getTimestamp("updated_at").toInstant().toString());
    }

    private List<QuizOption> decodeOptions(String raw) {
        try { return json.readValue(raw, new TypeReference<List<QuizOption>>() { }); }
        catch (Exception e) { throw new IllegalStateException("Cannot decode quiz options", e); }
    }

    private List<CitationView> decodeCitations(String raw) {
        try { return json.readValue(raw, new TypeReference<List<CitationView>>() { }); }
        catch (Exception e) { throw new IllegalStateException("Cannot decode quiz anchors", e); }
    }

    private static StudyApiException missing(String message) {
        return new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", message);
    }

    private record ItemSecret(long id, String itemUid, long workspaceId, List<QuizOption> options,
            String correctOption, String explanation, List<CitationView> anchors) { }

    public record Claim(long id, String uid, String ownerId, long workspaceId, String previousStatus,
            String sourceType, String sourcesJson, int itemCount, String chatModel, int attempt,
            long fence, boolean archived) { }

    public record QuizOption(String key, String text) { }

    public record GeneratedItem(String kind, String stem, List<QuizOption> options,
            String correctOption, String explanation, List<CitationView> anchors) { }

    public record QuizJobView(String jobId, String workspaceId, String sourceType, int itemCount,
            String status, String failureCode, String createdAt, String updatedAt) { }

    public record QuizItemView(String itemId, String jobId, String kind, String stem,
            List<QuizOption> options, boolean attempted, Boolean lastCorrect, int wrongCount, String createdAt) { }

    public record QuizAttemptView(String attemptId, String itemId, String selectedOption, boolean correct,
            String correctOption, String explanation, List<CitationView> anchors, String createdAt) { }
}
