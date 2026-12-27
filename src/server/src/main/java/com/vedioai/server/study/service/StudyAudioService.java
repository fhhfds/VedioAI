package com.vedioai.server.study.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.study.config.StudyAiConfig.StudyStreamingModelResolver;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.service.StudyWikiService.Card;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyAudioService {
    private static final int MAX_ATTEMPTS = 3;
    private static final String JOB_VIEW = """
            SELECT j.*, w.workspace_uid FROM study_audio_job j JOIN study_workspace w ON w.id = j.workspace_id
            WHERE j.owner_id = ? AND w.owner_id = j.owner_id
            """;
    private final JdbcTemplate db;
    private final StudyWikiService wiki;
    private final ArtifactService artifacts;
    private final NarrationProperties narration;
    private final StudyProperties properties;
    private final StudyStreamingModelResolver models;

    public StudyAudioService(JdbcTemplate db, StudyWikiService wiki, ArtifactService artifacts,
            NarrationProperties narration, StudyProperties properties, StudyStreamingModelResolver models) {
        this.db = db;
        this.wiki = wiki;
        this.artifacts = artifacts;
        this.narration = narration;
        this.properties = properties;
        this.models = models;
    }

    @Transactional
    public AudioView create(String owner, String workspace, List<CardVersion> selected, String voice, double speed) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, true);
        if (!models.isConfigured()) {
            throw new StudyApiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_NOT_CONFIGURED", "未配置听背脚本模型");
        }
        if (!Set.of("default", "tech", "film").contains(voice) || !Double.isFinite(speed) || speed < 0.75 || speed > 1.5) {
            throw StudyWikiService.invalid("请选择有效的音色和语速");
        }
        List<Card> cards = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (CardVersion entry : selected) {
            if (!seen.add(entry.cardId())) throw StudyWikiService.invalid("卡片选择重复");
            Card card = wiki.get(owner, entry.cardId());
            if (!workspace.equals(card.workspaceId())) throw StudyWikiService.missing();
            if (card.version() != entry.version()) throw conflict(card.version());
            cards.add(card);
        }
        if (cards.isEmpty() || cards.size() > 12 || cards.stream().mapToInt(card -> card.body().length()).sum() > 18000) {
            throw StudyWikiService.invalid("请选择 1 至 12 张卡片，正文合计不超过 18000 字");
        }
        String jobUid = "saud_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO study_audio_job (job_uid, workspace_id, owner_id, sources_json, voice_id, speed, tts_model, chat_model)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, jobUid, workspaceId, owner, wiki.encode(cards), voice, speed, narration.getTtsModel(), properties.getModel());
        return get(owner, jobUid);
    }

    public List<AudioView> list(String owner, String workspace) {
        long workspaceId = wiki.activeWorkspace(owner, workspace, false);
        return db.query(JOB_VIEW + " AND j.workspace_id = ? ORDER BY j.id DESC LIMIT 30", this::view, owner, workspaceId);
    }

    public AudioView get(String owner, String jobUid) {
        return db.query(JOB_VIEW + " AND j.job_uid = ?", this::view, owner, jobUid).stream().findFirst()
                .orElseThrow(() -> new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "听背作业不存在"));
    }

    @Transactional
    public AudioView edit(String owner, String uid, long version, String script) {
        String text = script.strip();
        if (text.isEmpty() || text.length() > 3500) throw StudyWikiService.invalid("脚本需为 1 至 3500 字");
        AudioView current = get(owner, uid);
        wiki.activeWorkspace(owner, current.workspaceId(), true);
        int updated = db.update("""
                UPDATE study_audio_job SET script_text = ?, version = version + 1
                WHERE owner_id = ? AND job_uid = ? AND version = ? AND status = 'DRAFT'
                """, text, owner, uid, version);
        if (updated != 1) throw conflict(latestVersion(owner, uid));
        return get(owner, uid);
    }

    @Transactional
    public AudioView render(String owner, String uid, long version) {
        AudioView current = get(owner, uid);
        wiki.activeWorkspace(owner, current.workspaceId(), true);
        if (!narration.isTtsEnabled()) throw new StudyApiException(HttpStatus.SERVICE_UNAVAILABLE,
                "TTS_NOT_CONFIGURED", "听背语音合成尚未启用");
        if (db.update("""
                UPDATE study_audio_job
                SET confirmed_json = JSON_OBJECT('script',script_text,'sources',sources_json,'voice',voice_id,
                    'speed',speed,'ttsModel',tts_model,'format','mp3','sampleRate',24000,'loudness',-18),
                    status = 'RENDER_QUEUED', version = version + 1, attempt_no = 0, next_attempt_at = NULL
                WHERE owner_id = ? AND job_uid = ? AND version = ? AND status = 'DRAFT'
                """, owner, uid, version) != 1) throw conflict(latestVersion(owner, uid));
        return get(owner, uid);
    }

    private long latestVersion(String owner, String uid) {
        return db.queryForObject("SELECT version FROM study_audio_job WHERE owner_id = ? AND job_uid = ? FOR UPDATE",
                Long.class, owner, uid);
    }

    @Transactional
    public Optional<Claim> claim(String jobUid) {
        List<Claim> jobs = db.query("""
                SELECT j.*, w.archived_at FROM study_audio_job j JOIN study_workspace w ON w.id = j.workspace_id
                WHERE ((j.status IN ('SCRIPT_QUEUED','RENDER_QUEUED') AND
                       COALESCE(j.next_attempt_at <= UTC_TIMESTAMP(3), TRUE))
                   OR (j.status IN ('SCRIPT_RUNNING','RENDER_RUNNING') AND j.lease_until < UTC_TIMESTAMP(3)))
                  AND (? IS NULL OR j.job_uid = ?)
                ORDER BY j.id LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                """, (rs, n) -> new Claim(rs.getLong("id"), rs.getString("job_uid"), rs.getString("owner_id"),
                rs.getLong("workspace_id"), rs.getString("status"), rs.getInt("attempt_no") + 1,
                rs.getLong("fence_token") + 1, rs.getString("sources_json"), rs.getString("confirmed_json"),
                rs.getString("chat_model"), rs.getString("pending_object_key"), rs.getTimestamp("archived_at") != null),
                jobUid, jobUid);
        if (jobs.isEmpty()) return Optional.empty();
        Claim claim = jobs.getFirst();
        String next = claim.script() ? "SCRIPT_RUNNING" : "RENDER_RUNNING";
        db.update("""
                UPDATE study_audio_job SET status = ?, fence_token = ?, attempt_no = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE), failure_code = NULL WHERE id = ?
                """, next, claim.fence(), claim.attempt(), claim.id());
        return Optional.of(claim);
    }

    public boolean renew(Claim job) {
        return updateClaim(job, "lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)") == 1;
    }

    public void draft(Claim job, String script) {
        updateClaim(job, "status = 'DRAFT', script_text = ?, lease_until = NULL, next_attempt_at = NULL", script);
    }

    public boolean markPendingObject(Claim job, String objectKey) {
        return updateClaim(job, "pending_object_key = ?", objectKey) == 1;
    }

    public List<AbandonedObject> abandonedObjects() {
        return db.query("""
                SELECT id, pending_object_key FROM study_audio_job
                WHERE status = 'FAILED' AND pending_object_key IS NOT NULL ORDER BY updated_at LIMIT 16
                """, (rs, number) -> new AbandonedObject(rs.getLong(1), rs.getString(2)));
    }

    public void recordCleanup(AbandonedObject object, boolean deleted) {
        if (deleted) {
            db.update("""
                    UPDATE study_audio_job SET pending_object_key = NULL
                    WHERE id = ? AND status = 'FAILED' AND pending_object_key = ?
                    """, object.id(), object.key());
        } else {
            db.update("UPDATE study_audio_job SET updated_at = UTC_TIMESTAMP(3) WHERE id = ? AND status = 'FAILED'",
                    object.id());
        }
    }

    public void fail(Claim job, String code, boolean retry, boolean unknown) {
        if (retry && job.attempt() < MAX_ATTEMPTS) {
            updateClaim(job, "status = ?, failure_code = ?, lease_until = NULL, "
                    + "next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND)",
                    job.script() ? "SCRIPT_QUEUED" : "RENDER_QUEUED", code, 5 * job.attempt());
        } else {
            updateClaim(job, "status = ?, failure_code = ?, lease_until = NULL", unknown ? "UNKNOWN" : "FAILED", code);
        }
    }

    @Transactional
    public boolean publish(Claim job, String objectKey, long size) {
        if (updateClaim(job, "status = 'COMPLETED', pending_object_key = NULL, lease_until = NULL") != 1) return false;
        String uid = artifacts.registerCourseAudio(job.owner(), job.workspace(), job.uid(), objectKey,
                "review-" + job.uid() + ".mp3", size);
        db.update("UPDATE study_audio_job SET artifact_uid = ? WHERE id = ?", uid, job.id());
        return true;
    }

    private int updateClaim(Claim job, String fields, Object... values) {
        List<Object> parameters = new ArrayList<>(java.util.Arrays.asList(values));
        parameters.add(job.id());
        parameters.add(job.fence());
        parameters.add(job.script() ? "SCRIPT_RUNNING" : "RENDER_RUNNING");
        return db.update("UPDATE study_audio_job SET " + fields + " WHERE id = ? AND fence_token = ? AND status = ?",
                parameters.toArray());
    }

    private AudioView view(ResultSet rs, int index) throws SQLException {
        return new AudioView(rs.getString("job_uid"), rs.getString("workspace_uid"), rs.getString("status"),
                rs.getLong("version"), rs.getString("script_text"), rs.getString("voice_id"), rs.getDouble("speed"),
                rs.getString("artifact_uid"), rs.getString("failure_code"),
                rs.getTimestamp("created_at").toInstant().toString());
    }

    private static StudyApiException conflict(long version) {
        return new StudyApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "卡片或脚本版本已变化",
                Map.of("latestVersion", version));
    }

    public record CardVersion(@jakarta.validation.constraints.NotBlank String cardId,
            @jakarta.validation.constraints.Min(1) long version) { }
    public record AudioView(String jobId, String workspaceId, String status, long version, String script,
            String voice, double speed, String artifactId, String failureCode, String createdAt) { }
    public record AbandonedObject(long id, String key) { }
    public record Claim(long id, String uid, String owner, long workspace, String previousStatus, int attempt,
            long fence, String sources, String confirmed, String chatModel, String pendingObject, boolean archived) {
        public boolean script() { return previousStatus.startsWith("SCRIPT_"); }
    }
    public record Confirmed(String script, List<Card> sources, String voice, double speed, String ttsModel,
            String format, int sampleRate, int loudness) { }
}
