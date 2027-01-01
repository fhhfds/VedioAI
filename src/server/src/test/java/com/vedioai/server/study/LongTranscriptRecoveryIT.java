package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.service.LongTranscriptService;
import com.vedioai.server.media.worker.LongTranscriptWorker;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.worker.StudyIndexWorker;

import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "vedioai.media.asr-worker-enabled=false", "vedioai.study.worker-enabled=false", "vedioai.mq.enabled=false"
})
@Import(LongTranscriptRecoveryIT.Fakes.class)
class LongTranscriptRecoveryIT extends IdentityIntegrationTestBase {
    @Autowired private ObjectMapper json;
    @Autowired private StudyIndexWorker indexWorker;
    @Autowired private StudyIndexRepository indexes;
    @Autowired private LongTranscriptService jobs;
    @Autowired private LongTranscriptWorker asrWorker;
    @Autowired private ModelGovernanceService governance;
    @Autowired private Speech speech;

    @Test
    void keepsCompletedPartsAcrossRateLimitAndWorkerRestartAndWakesIndex() throws Exception {
        var owner = registerUser("长课恢复验收");
        var client = loggedIn(owner.email(), owner.password());
        var course = course(client, owner.userId(), 1_205_000);
        indexWorker.runJob(course.indexJob(), null);
        assertEquals("WAITING_TRANSCRIPT", member(client, course).path("indexStage").asText());
        assertEquals(3, member(client, course).path("transcriptPartsTotal").asInt());
        indexWorker.runJob(course.indexJob(), "old-event");
        assertEquals(0, indexAttempt(course));
        assertTrue(asrWorker.runOnce());
        assertEquals(1, member(client, course).path("transcriptPartsDone").asInt());

        var interrupted = jobs.claim();
        assertNotNull(interrupted);
        assertEquals(1, interrupted.number());
        expire(interrupted);
        speech.rateLimitNext.set(true);
        assertTrue(asrWorker.runOnce());
        assertFalse(jobs.markSending(interrupted, "stale-request"));
        assertEquals("QUEUED", partStatus(interrupted));
        assertEquals(0, indexAttempt(course));
        assertEquals(1, member(client, course).path("transcriptPartsDone").asInt());
        jdbcTemplate.update("UPDATE media_transcription_part SET next_attempt_at = UTC_TIMESTAMP(3) WHERE id = ?", interrupted.id());

        assertTrue(asrWorker.runOnce());
        speech.rejectNext.set(true);
        assertTrue(asrWorker.runOnce());
        assertEquals("ASR_REQUEST_REJECTED", member(client, course).path("failureCode").asText());
        assertEquals(2, member(client, course).path("transcriptPartsDone").asInt());
        var retry = client.post("/api/study/workspaces/" + course.workspace() + "/media/" + course.mediaUid() + "/index-jobs", "{}");
        assertEquals(202, retry.status(), retry.body());
        course = new Course(course.mediaUid(), course.mediaId(), course.workspace(),
                json.readTree(retry.body()).path("data").path("indexJobId").asText());
        indexWorker.runJob(course.indexJob(), null);
        assertTrue(asrWorker.runOnce());
        assertEquals(1, speech.calls.get(course.mediaUid() + ":0"));
        assertEquals(2, speech.calls.get(course.mediaUid() + ":598000"));
        assertEquals(2, speech.calls.get(course.mediaUid() + ":1198000"));
        assertEquals(3, member(client, course).path("transcriptPartsDone").asInt());
        assertEquals("QUEUED", member(client, course).path("indexStage").asText());
        assertEquals(0, indexAttempt(course));
        assertEquals(List.of(1_000L, 599_000L, 1_199_000L), jdbcTemplate.queryForList("""
                SELECT start_ms FROM media_transcript_segment WHERE media_id = ? ORDER BY seq_no
                """, Long.class, course.mediaId()));
        indexWorker.runJob(course.indexJob(), null);
        assertEquals("READY", member(client, course).path("indexStatus").asText());
        assertEquals("SEGMENT", member(client, course).path("transcriptGranularity").asText());
        assertEquals(1, indexAttempt(course));
    }

    @Test
    void expiredProviderCallIsReconciledWithoutResendingAudio() throws Exception {
        var owner = registerUser("长课待核对验收");
        var client = loggedIn(owner.email(), owner.password());
        var course = course(client, owner.userId(), 720_000);
        indexWorker.runJob(course.indexJob(), null);
        assertTrue(asrWorker.runOnce());
        var interrupted = jobs.claim();
        assertNotNull(interrupted);
        assertEquals(1, interrupted.number());
        assertTrue(jobs.markSending(interrupted, "request-interrupted"));
        var reservation = governance.reserve(owner.userId(), "MEDIA_ASR", interrupted.ref(), "STUDY_ASR", "test-asr", 100, null);
        expire(interrupted);
        assertTrue(asrWorker.runOnce());
        assertEquals("UNKNOWN", partStatus(interrupted));
        assertEquals("UNKNOWN", jdbcTemplate.queryForObject("SELECT status FROM ai_token_usage WHERE call_uid = ?", String.class, reservation.callUid()));
        assertEquals("ASR_OUTCOME_UNKNOWN", member(client, course).path("failureCode").asText());
        assertEquals(1, member(client, course).path("transcriptPartsDone").asInt());
        assertFalse(speech.calls.containsKey(course.mediaUid() + ":598000"));
    }

    @Test
    void usesNewProviderOnlyForUnfinishedPartsAndKeepsOldResults() throws Exception {
        var owner = registerUser("转写供应商切换验收");
        var client = loggedIn(owner.email(), owner.password());
        var course = course(client, owner.userId(), 1_205_000);
        indexWorker.runJob(course.indexJob(), null);
        assertTrue(asrWorker.runOnce());
        var completed = firstPart(course);
        speech.rejectNext.set(true);
        assertTrue(asrWorker.runOnce());
        assertEquals("FAILED", member(client, course).path("indexStatus").asText());

        speech.useTencent.set(true);
        try {
            var retry = client.post("/api/study/workspaces/" + course.workspace() + "/media/" + course.mediaUid() + "/index-jobs", "{}");
            assertEquals(202, retry.status(), retry.body());
            var indexUid = json.readTree(retry.body()).path("data").path("indexJobId").asText();
            indexWorker.runJob(indexUid, null);
            assertEquals(1, member(client, course).path("transcriptPartsDone").asInt());
            assertTrue(asrWorker.runOnce());
            assertTrue(asrWorker.runOnce());
            assertEquals(1, speech.calls.get(course.mediaUid() + ":0"));
            assertEquals(completed, firstPart(course));
            assertEquals(List.of("siliconflow:test-asr", "tencent:16k_zh", "tencent:16k_zh"), jdbcTemplate.queryForList("""
                    SELECT CONCAT(asr_provider, ':', asr_model) FROM media_transcription_part
                    WHERE media_id = ? AND status = 'SUCCEEDED' ORDER BY part_no
                    """, String.class, course.mediaId()));
            assertEquals(2, jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM ai_token_usage WHERE owner_id = ? AND ref_type = 'MEDIA_ASR'
                      AND provider = 'tencent' AND status = 'SUCCEEDED'
                    """, Integer.class, owner.userId()));
            assertEquals("mixed", jdbcTemplate.queryForObject("SELECT asr_model FROM media_transcript WHERE media_id = ?", String.class, course.mediaId()));
            indexWorker.runJob(indexUid, null);
            assertEquals("READY", member(client, course).path("indexStatus").asText());
            assertEquals("SEGMENT", member(client, course).path("transcriptGranularity").asText());
        } finally {
            speech.useTencent.set(false);
        }
    }

    private Map<String, Object> firstPart(Course course) {
        return jdbcTemplate.queryForMap("""
                SELECT result_json, request_id, provider_trace_id, attempt_no, asr_provider, asr_model
                FROM media_transcription_part WHERE media_id = ? AND part_no = 0
                """, course.mediaId());
    }

    private Course course(TestAccountClient client, String owner, long duration) throws Exception {
        String uid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner, "长课.mp4");
        long media = StudyTestFixtures.mediaInternalId(jdbcTemplate, uid);
        jdbcTemplate.update("""
                INSERT INTO file_asset (owner_id,upload_session_id,asset_kind,storage_profile,object_key,expected_size_bytes,
                  actual_size_bytes,sha256,status,write_token)
                SELECT owner_id,source_upload_session_id,'ORIGINAL','local',media_uid,100,100,UNHEX(REPEAT('00',32)),
                  'REFERENCED',media_uid FROM media WHERE id = ?
                """, media);
        jdbcTemplate.update("""
                UPDATE media m JOIN file_asset a ON a.upload_session_id = m.source_upload_session_id
                SET m.file_asset_id = a.id, m.duration_ms = ? WHERE m.id = ?
                """, duration, media);
        var created = client.post("/api/study/workspaces", json.writeValueAsString(Map.of("name", "长课复习", "mediaIds", List.of(uid))));
        assertEquals(201, created.status(), created.body());
        return new Course(uid, media, json.readTree(created.body()).path("data").path("workspaceId").asText(),
                indexes.findInFlightJob(media).orElseThrow().indexJobUid());
    }

    private JsonNode member(TestAccountClient client, Course course) throws Exception {
        var response = client.get("/api/study/workspaces/" + course.workspace());
        assertEquals(200, response.status(), response.body());
        return json.readTree(response.body()).path("data").path("members").get(0);
    }

    private int indexAttempt(Course course) {
        return jdbcTemplate.queryForObject("SELECT attempt_no FROM study_media_index WHERE index_job_uid = ?", Integer.class, course.indexJob());
    }

    private void expire(LongTranscriptService.Part part) {
        jdbcTemplate.update("UPDATE media_transcription_part SET lease_until = DATE_SUB(UTC_TIMESTAMP(3),INTERVAL 1 SECOND) WHERE id = ?", part.id());
    }

    private String partStatus(LongTranscriptService.Part part) {
        return jdbcTemplate.queryForObject("SELECT status FROM media_transcription_part WHERE id = ?", String.class, part.id());
    }

    private record Course(String mediaUid, long mediaId, String workspace, String indexJob) { }

    @TestConfiguration
    static class Fakes {
        @Bean @Primary Speech speech() { return new Speech(); }
        @Bean @Primary EmbeddingModel testEmbeddings() { return new StudyTestFixtures.DeterministicEmbeddingModel(1024); }
    }

    static class Speech implements AsrTranscriptionPort {
        final Map<String, Integer> calls = new ConcurrentHashMap<>();
        final AtomicBoolean rateLimitNext = new AtomicBoolean();
        final AtomicBoolean rejectNext = new AtomicBoolean();
        final AtomicBoolean useTencent = new AtomicBoolean();
        @Override public boolean isEnabled() { return true; }
        @Override public String providerName() { return useTencent.get() ? "tencent" : "siliconflow"; }
        @Override public String modelName() { return useTencent.get() ? "16k_zh" : "test-asr"; }
        @Override public TranscriptPayload transcribeDetailed(String key, Long duration) { throw new AssertionError("Long audio used the short path"); }
        @Override public WindowResult transcribeWindow(String key, long start, long duration, String request, Runnable beforeSend) {
            beforeSend.run();
            calls.merge(key + ":" + start, 1, Integer::sum);
            if (rateLimitNext.getAndSet(false)) throw new WindowFailure("ASR_TEMPORARILY_UNAVAILABLE", 20, "rate-limit");
            if (rejectNext.getAndSet(false)) throw new WindowFailure("ASR_REQUEST_REJECTED", null, "rejected");
            String text = "本段课程讲解中心理解。";
            return new WindowResult(new TranscriptPayload(text, "zh", List.of(new TranscriptSegment(0, 1_000, 4_000, text))), request, duration);
        }
    }
}
