package com.vedioai.server.study.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.study.config.StudyAiConfig.StudyStreamingModelResolver;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.service.StudyWikiService.Card;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyExtractService {
    public static final String PROMPT_VERSION = "extract-v1";
    private static final int MAX_ATTEMPTS = 3;
    private static final Set<String> KINDS = Set.of("CONCEPT", "FORMULA", "PITFALL", "EXAMPLE");
    private static final String JOB_QUERY = """
            SELECT j.*, w.workspace_uid, m.media_uid, m.display_name,
                   (SELECT COUNT(*) FROM wiki_extract_candidate c WHERE c.job_id = j.id) AS candidate_count,
                   (SELECT COUNT(*) FROM wiki_extract_candidate c WHERE c.job_id = j.id AND c.status = 'PENDING') AS pending_count
            FROM wiki_extract_job j
            JOIN study_workspace w ON w.id = j.workspace_id
            JOIN media m ON m.id = j.media_id
            WHERE j.owner_id = ? AND w.owner_id = j.owner_id
            """;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StudyWikiService wiki;
    private final StudyIndexRepository indexes;
    private final StudyProperties properties;
    private final StudyStreamingModelResolver models;

    public StudyExtractService(JdbcTemplate db, ObjectMapper json, StudyWikiService wiki,
            StudyIndexRepository indexes, StudyProperties properties, StudyStreamingModelResolver models) {
        this.db = db;
        this.json = json;
        this.wiki = wiki;
        this.indexes = indexes;
        this.properties = properties;
        this.models = models;
    }

    @Transactional
    public ExtractJobView createOrReuse(String owner, String workspace, String mediaUid) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, true);
        if (!models.isConfigured()) {
            throw new StudyApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_NOT_CONFIGURED", "未配置卡片抽取模型");
        }
        var active = indexes.findActiveIndexedMembers(owner, workspaceId).stream()
                .filter(member -> member.mediaUid().equals(mediaUid)).findFirst()
                .orElseThrow(() -> new StudyApiException(
                        HttpStatus.CONFLICT, "MEDIA_INDEX_NOT_READY", "视频尚未完成索引"));

        Optional<ExtractJobView> existing = findBySource(owner, workspaceId, active.mediaId(), active.indexVersion());
        if (existing.isPresent()) {
            ExtractJobView job = existing.get();
            if ("FAILED".equals(job.status())) {
                db.update("""
                        UPDATE wiki_extract_job
                        SET status = 'QUEUED', attempt_no = 0, next_attempt_at = NULL, failure_code = NULL,
                            lease_until = NULL, chat_model = ?
                        WHERE job_uid = ? AND owner_id = ? AND status = 'FAILED'
                        """, properties.getModel(), job.jobId(), owner);
                return getJob(owner, job.jobId());
            }
            return job;
        }

        String jobUid = "wext_" + UUID.randomUUID().toString().replace("-", "");
        try {
            db.update("""
                    INSERT INTO wiki_extract_job
                        (job_uid, workspace_id, owner_id, media_id, index_version, prompt_version, chat_model)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, jobUid, workspaceId, owner, active.mediaId(), active.indexVersion(),
                    PROMPT_VERSION, properties.getModel());
        } catch (DuplicateKeyException race) {
            return findBySource(owner, workspaceId, active.mediaId(), active.indexVersion()).orElseThrow();
        }
        return getJob(owner, jobUid);
    }

    @Transactional(readOnly = true)
    public List<ExtractJobView> listJobs(String owner, String workspace) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        return db.query(JOB_QUERY + " AND j.workspace_id = ? ORDER BY j.id DESC LIMIT 20",
                this::jobView, owner, workspaceId);
    }

    @Transactional(readOnly = true)
    public ExtractJobView getJob(String owner, String jobUid) {
        return db.query(JOB_QUERY + " AND j.job_uid = ?", this::jobView, owner, jobUid)
                .stream().findFirst().orElseThrow(() -> missing("抽取任务不存在"));
    }

    @Transactional(readOnly = true)
    public List<CandidateView> listCandidates(String owner, String jobUid) {
        var jobRow = db.query("""
                SELECT j.id, j.workspace_id FROM wiki_extract_job j
                JOIN study_workspace w ON w.id = j.workspace_id
                WHERE j.job_uid = ? AND j.owner_id = ? AND w.owner_id = j.owner_id AND w.archived_at IS NULL
                """, (rs, i) -> new long[] { rs.getLong(1), rs.getLong(2) }, jobUid, owner);
        if (jobRow.isEmpty()) throw missing("抽取任务不存在");
        long jobId = jobRow.getFirst()[0];
        long workspaceId = jobRow.getFirst()[1];
        return db.query("""
                SELECT c.candidate_uid, j.job_uid, w.workspace_uid, m.media_uid, m.display_name,
                       c.kind, c.title, c.body, c.anchors_json, c.status, tc.card_uid AS target_card_uid
                FROM wiki_extract_candidate c
                JOIN wiki_extract_job j ON j.id = c.job_id
                JOIN study_workspace w ON w.id = c.workspace_id
                JOIN media m ON m.id = c.media_id
                LEFT JOIN wiki_card tc ON tc.id = c.target_card_id
                WHERE c.job_id = ? AND c.owner_id = ?
                ORDER BY c.id ASC
                """, (rs, i) -> new CandidateView(
                rs.getString("candidate_uid"), rs.getString("job_uid"), rs.getString("workspace_uid"),
                rs.getString("media_uid"), rs.getString("display_name"),
                rs.getString("kind"), rs.getString("title"), rs.getString("body"),
                wiki.refreshAnchors(owner, workspaceId, decodeCitations(rs.getString("anchors_json"))),
                rs.getString("status"), rs.getString("target_card_uid")), jobId, owner);
    }

    @Transactional
    public Card acceptCandidate(String owner, String candidateUid, String kind, String title, String body) {
        CandidateRow cand = lockCandidate(owner, candidateUid);
        wiki.activeWorkspace(owner, cand.workspaceUid(), true);
        if ("SAVED".equals(cand.status()) && cand.targetCardUid() != null) {
            return wiki.get(owner, cand.targetCardUid());
        }
        if (!"PENDING".equals(cand.status())) {
            throw new StudyApiException(HttpStatus.CONFLICT, "INVALID_STATE", "该候选卡片已处理");
        }
        String finalKind = kind == null || kind.isBlank() ? cand.kind() : kind.strip().toUpperCase();
        String finalTitle = title == null || title.isBlank() ? cand.title() : title.strip();
        String finalBody = body == null || body.isBlank() ? cand.body() : body.strip();
        Card created = wiki.createFromExtract(owner, cand.workspaceId(), cand.mediaId(),
                finalKind, finalTitle, finalBody, cand.anchors());
        long cardDbId = wiki.cardDbId(owner, created.cardId());
        db.update("""
                UPDATE wiki_extract_candidate SET status = 'SAVED', target_card_id = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """, cardDbId, cand.id());
        return created;
    }

    @Transactional
    public Card mergeCandidate(String owner, String candidateUid, String targetCardUid,
            long expectedVersion, String appendBody) {
        CandidateRow cand = lockCandidate(owner, candidateUid);
        wiki.activeWorkspace(owner, cand.workspaceUid(), true);
        if (!"PENDING".equals(cand.status())) {
            throw new StudyApiException(HttpStatus.CONFLICT, "INVALID_STATE", "该候选卡片已处理");
        }
        Card target = wiki.get(owner, targetCardUid);
        if (!cand.workspaceUid().equals(target.workspaceId())) throw missing("目标卡片不存在");
        Card merged = wiki.mergeAnchors(owner, targetCardUid, expectedVersion, appendBody, cand.anchors());
        long cardDbId = wiki.cardDbId(owner, merged.cardId());
        db.update("""
                UPDATE wiki_extract_candidate SET status = 'MERGED', target_card_id = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """, cardDbId, cand.id());
        return merged;
    }

    @Transactional
    public void ignoreCandidate(String owner, String candidateUid) {
        CandidateRow cand = lockCandidate(owner, candidateUid);
        wiki.activeWorkspace(owner, cand.workspaceUid(), true);
        if ("SAVED".equals(cand.status()) || "MERGED".equals(cand.status())) {
            throw new StudyApiException(HttpStatus.CONFLICT, "INVALID_STATE", "该候选卡片已入库");
        }
        db.update("UPDATE wiki_extract_candidate SET status = 'IGNORED', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                cand.id());
    }

    @Transactional
    public Optional<Claim> claim(String jobUid) {
        List<Claim> jobs = db.query("""
                SELECT j.*, w.archived_at FROM wiki_extract_job j JOIN study_workspace w ON w.id = j.workspace_id
                WHERE ((j.status = 'QUEUED' AND COALESCE(j.next_attempt_at <= UTC_TIMESTAMP(3), TRUE))
                   OR (j.status = 'RUNNING' AND j.lease_until < UTC_TIMESTAMP(3)))
                  AND (? IS NULL OR j.job_uid = ?)
                ORDER BY j.id LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                """, (rs, i) -> new Claim(rs.getLong("id"), rs.getString("job_uid"), rs.getString("owner_id"),
                rs.getLong("workspace_id"), rs.getLong("media_id"), rs.getInt("index_version"),
                rs.getString("status"), rs.getString("chat_model"),
                rs.getInt("attempt_no") + 1, rs.getLong("fence_token") + 1,
                rs.getTimestamp("archived_at") != null), jobUid, jobUid);
        if (jobs.isEmpty()) return Optional.empty();
        Claim claim = jobs.getFirst();
        db.update("""
                UPDATE wiki_extract_job SET status = 'RUNNING', fence_token = ?, attempt_no = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE), failure_code = NULL WHERE id = ?
                """, claim.fence(), claim.attempt(), claim.id());
        return Optional.of(claim);
    }

    public boolean renew(Claim job) {
        return db.update("""
                UPDATE wiki_extract_job SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """, job.id(), job.fence()) == 1;
    }

    @Transactional
    public boolean complete(Claim job, List<GeneratedCandidate> candidates) {
        int updated = db.update("""
                UPDATE wiki_extract_job SET status = 'COMPLETED', lease_until = NULL, next_attempt_at = NULL
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """, job.id(), job.fence());
        if (updated != 1) return false;
        for (GeneratedCandidate item : candidates) {
            db.update("""
                    INSERT INTO wiki_extract_candidate
                        (candidate_uid, job_id, workspace_id, owner_id, media_id, kind, title, body, anchors_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, "wcnd_" + UUID.randomUUID().toString().replace("-", ""),
                    job.id(), job.workspaceId(), job.ownerId(), job.mediaId(),
                    item.kind(), item.title(), item.body(), wiki.encode(item.anchors()));
        }
        return true;
    }

    public void fail(Claim job, String code, boolean retry, boolean unknown) {
        if (retry && job.attempt() < MAX_ATTEMPTS) {
            db.update("""
                    UPDATE wiki_extract_job SET status = 'QUEUED', failure_code = ?, lease_until = NULL,
                        next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND)
                    WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                    """, code, 5 * job.attempt(), job.id(), job.fence());
        } else {
            db.update("""
                    UPDATE wiki_extract_job SET status = ?, failure_code = ?, lease_until = NULL
                    WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                    """, unknown ? "UNKNOWN" : "FAILED", code, job.id(), job.fence());
        }
    }

    public static List<GeneratedCandidate> validateCandidates(
            JsonNode root,
            Map<String, CitationView> chunkAnchors,
            int maxCards) {
        var array = root.isArray() ? root : root.path("cards");
        if (!array.isArray()) return List.of();
        List<GeneratedCandidate> result = new ArrayList<>();
        for (var node : array) {
            if (result.size() >= maxCards) break;
            String kind = node.path("kind").asText("CONCEPT").trim().toUpperCase();
            if (!KINDS.contains(kind)) kind = "CONCEPT";
            String title = node.path("title").asText("").trim();
            String body = node.path("body").asText("").trim();
            if (title.isEmpty() || title.length() > 255 || body.isEmpty() || body.length() > 6000) continue;

            Map<String, CitationView> resolved = new LinkedHashMap<>();
            var refs = node.path("sourceIds");
            if (refs.isArray()) {
                for (var ref : refs) {
                    CitationView anchor = chunkAnchors.get(ref.asText(""));
                    if (anchor != null) resolved.putIfAbsent(anchor.chunkUid(), anchor);
                }
            }
            if (resolved.isEmpty()) continue;
            result.add(new GeneratedCandidate(kind, title, body, List.copyOf(resolved.values())));
        }
        return result;
    }

    private Optional<ExtractJobView> findBySource(String owner, long workspaceId, long mediaId, int indexVersion) {
        return db.query(JOB_QUERY + """
                  AND j.workspace_id = ? AND j.media_id = ? AND j.index_version = ? AND j.prompt_version = ?
                """, this::jobView, owner, workspaceId, mediaId, indexVersion, PROMPT_VERSION)
                .stream().findFirst();
    }

    private CandidateRow lockCandidate(String owner, String candidateUid) {
        return db.query("""
                SELECT c.id, c.workspace_id, w.workspace_uid, c.media_id, c.kind, c.title, c.body,
                       c.anchors_json, c.status, tc.card_uid AS target_card_uid
                FROM wiki_extract_candidate c
                JOIN study_workspace w ON w.id = c.workspace_id
                LEFT JOIN wiki_card tc ON tc.id = c.target_card_id
                WHERE c.candidate_uid = ? AND c.owner_id = ? AND w.owner_id = c.owner_id AND w.archived_at IS NULL
                FOR UPDATE OF c
                """, (rs, i) -> new CandidateRow(
                rs.getLong("id"), rs.getLong("workspace_id"), rs.getString("workspace_uid"),
                rs.getLong("media_id"), rs.getString("kind"), rs.getString("title"), rs.getString("body"),
                decodeCitations(rs.getString("anchors_json")), rs.getString("status"),
                rs.getString("target_card_uid")), candidateUid, owner)
                .stream().findFirst().orElseThrow(() -> missing("候选卡片不存在"));
    }

    private ExtractJobView jobView(ResultSet rs, int i) throws SQLException {
        return new ExtractJobView(rs.getString("job_uid"), rs.getString("workspace_uid"),
                rs.getString("media_uid"), rs.getString("display_name"),
                rs.getInt("index_version"), rs.getString("status"), rs.getString("failure_code"),
                rs.getInt("candidate_count"), rs.getInt("pending_count"),
                rs.getTimestamp("created_at").toInstant().toString(),
                rs.getTimestamp("updated_at").toInstant().toString());
    }

    private List<CitationView> decodeCitations(String raw) {
        try { return json.readValue(raw, new TypeReference<List<CitationView>>() { }); }
        catch (Exception e) { throw new IllegalStateException("Cannot decode candidate anchors", e); }
    }

    private static StudyApiException missing(String message) {
        return new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", message);
    }

    private record CandidateRow(long id, long workspaceId, String workspaceUid, long mediaId, String kind,
            String title, String body, List<CitationView> anchors, String status, String targetCardUid) { }

    public record Claim(long id, String uid, String ownerId, long workspaceId, long mediaId, int indexVersion,
            String previousStatus, String chatModel, int attempt, long fence, boolean archived) { }

    public record GeneratedCandidate(String kind, String title, String body, List<CitationView> anchors) { }

    public record ExtractJobView(String jobId, String workspaceId, String mediaId, String mediaTitle,
            int indexVersion, String status, String failureCode, int candidateCount, int pendingCount,
            String createdAt, String updatedAt) { }

    public record CandidateView(String candidateId, String jobId, String workspaceId, String mediaId,
            String mediaTitle, String kind, String title, String body, List<CitationView> anchors,
            String status, String targetCardId) { }
}
