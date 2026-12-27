package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.tts.CachedNarrationTts;
import com.vedioai.server.narration.tts.NarrationTts;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.service.StudyAudioService.CardVersion;
import com.vedioai.server.study.worker.StudyAudioWorker;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "vedioai.auth.mail.dispatcher-enabled=false", "vedioai.study.worker-enabled=false",
        "vedioai.narration.tts-enabled=true", "vedioai.redis.enabled=false", "vedioai.mq.enabled=false"
})
@Import(StudyWikiAndAudioIT.Fakes.class)
class StudyWikiAndAudioIT extends IdentityIntegrationTestBase {
    @Autowired private ObjectMapper json;
    @Autowired private StudyAudioWorker worker;
    @Autowired private FileStore files;
    @Autowired private TestSpeech speech;
    @Autowired private ModelGovernanceService governance;
    @MockitoSpyBean private ArtifactService artifacts;

    @Test
    void savesVerifiedCardsAndRecoversOneMp3FromFrozenScript() throws Exception {
        var owner = registerUser("听背课程主人");
        var other = registerUser("其他学习者");
        var client = loggedIn(owner.email(), owner.password());
        var outsider = loggedIn(other.email(), other.password());
        String ep1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner.userId(), "第一节.mp4");
        String ep2 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner.userId(), "第二节.mp4");
        verifyLegacyZip(client, owner.userId(), ep1);
        String ws = data(client.post("/api/study/workspaces", payload(Map.of("name", "复习课", "mediaIds", List.of(ep1, ep2)))), 201)
                .path("workspaceId").asText();
        String workspace = "/api/study/workspaces/" + ws;
        String thread = data(client.post(workspace + "/threads", "{\"title\":\"跨集对照\"}"), 201).path("threadId").asText();
        String turn = "test_turn_" + UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO study_turn (turn_uid, thread_id, workspace_id, owner_id, request_key, request_hash,
                  question, model, scope_media_ids_json, status, active_slot, evidence_status, answer_text, citations_json, deadline_at)
                SELECT ?, id, workspace_id, owner_id, ?, REPEAT('a',64), '跨集问题', 'test', '[]', 'COMPLETED', NULL,
                  'VERIFIED', '来自两节课的答案', ?, UTC_TIMESTAMP(3) FROM study_thread WHERE thread_uid = ?
                """, turn, turn, payload(List.of(citation("ev_1", ep1, 17000), citation("ev_2", ep2, 41000))), thread);

        List<CardVersion> selection = new ArrayList<>();
        for (int number = 1; number <= 5; number++) {
            String input = payload(Map.of("turnId", turn, "citationIds", List.of("ev_1", "ev_2"),
                    "kind", "CONCEPT", "title", "知识点 " + number, "body", "冻结前正文 " + number));
            Map<String, String> headers = key();
            JsonNode card = data(client.postWithHeaders(workspace + "/cards", input, headers), 201);
            assertEquals(card.path("cardId"), data(client.postWithHeaders(workspace + "/cards", input, headers), 201).path("cardId"));
            assertEquals(41000, card.path("anchors").get(1).path("startMs").asInt());
            selection.add(new CardVersion(card.path("cardId").asText(), card.path("version").asLong()));
        }
        assertEquals(5, data(client.get(workspace + "/cards"), 200).path("items").size());
        assertEquals(404, outsider.get("/api/study/cards/" + selection.getFirst().cardId()).status());
        assertEquals(404, outsider.get("/api/media/" + ep2 + "/playback").status());
        assertEquals(400, client.postWithHeaders(workspace + "/cards", payload(Map.of("turnId", turn,
                "citationIds", List.of("ev_999"), "kind", "CONCEPT", "title", "假引用", "body", "无效")), key()).status());

        JsonNode requested = data(client.postWithHeaders(workspace + "/audio-jobs", payload(Map.of("cards", selection,
                "voice", "default", "speed", 1.0)), key()), 202);
        String job = requested.path("jobId").asText();
        String jobPath = "/api/study/audio-jobs/" + job;
        assertTrue(worker.runJob(job));
        JsonNode draft = data(client.get(jobPath), 200);
        assertEquals("DRAFT", draft.path("status").asText(), draft.toString());
        String script = "先复习定义和时间码 " + job + "。\n最后复习常见易错点 " + job + "。";
        JsonNode edited = data(client.put(jobPath + "/script", payload(Map.of("version", draft.path("version").asLong(),
                "script", script))), 200);
        assertEquals(409, client.put(jobPath + "/script", "{\"version\":1,\"script\":\"过期稿\"}").status());
        var renderKey = key();
        String confirm = payload(Map.of("version", edited.path("version").asLong()));
        assertEquals(202, client.postWithHeaders(jobPath + "/render", confirm, renderKey).status());
        assertEquals(202, client.postWithHeaders(jobPath + "/render", confirm, renderKey).status());
        String cardPath = "/api/study/cards/" + selection.getFirst().cardId();
        String changed = "{\"version\":1,\"kind\":\"PITFALL\",\"title\":\"编辑后的卡\",\"body\":\"编辑后的正文\"}";
        assertEquals(200, client.patch(cardPath, changed).status());
        assertEquals(409, client.patch(cardPath, changed).status());
        assertEquals(204, client.delete(cardPath + "?expectedVersion=2").status());
        String frozen = jdbcTemplate.queryForObject("SELECT confirmed_json FROM study_audio_job WHERE job_uid = ?", String.class, job);
        assertTrue(frozen.contains("冻结前正文 1"));
        assertFalse(frozen.contains("编辑后的正文"));

        speech.failNext.set(true);
        doThrow(new IllegalStateException("test registration failure")).doCallRealMethod().when(artifacts)
                .registerCourseAudio(eq(owner.userId()), anyLong(), eq(job), anyString(), anyString(), anyLong());
        assertTrue(worker.runJob(job));
        assertEquals("RENDER_QUEUED", data(client.get(jobPath), 200).path("status").asText());
        retryNow(job);
        assertTrue(worker.runJob(job));
        String orphan = jdbcTemplate.queryForObject("SELECT pending_object_key FROM study_audio_job WHERE job_uid = ?", String.class, job);
        assertNotNull(orphan);
        int callsBeforeRegistrationRetry = speech.calls.get();
        var expiredCall = governance.reserve(owner.userId(), "STUDY_AUDIO", job, "STUDY_AUDIO_TTS", "test", 20, null);
        jdbcTemplate.update("""
                UPDATE study_audio_job SET status = 'RENDER_RUNNING',
                    lease_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE job_uid = ?
                """, job);
        assertTrue(worker.runJob(job));
        assertEquals("UNKNOWN", jdbcTemplate.queryForObject("SELECT status FROM ai_token_usage WHERE call_uid = ?",
                String.class, expiredCall.callUid()));
        assertEquals(callsBeforeRegistrationRetry, speech.calls.get(), "Registration retry must reuse cached speech");
        assertFalse(worker.runJob(job));
        JsonNode completed = data(client.get(jobPath), 200);
        assertEquals("COMPLETED", completed.path("status").asText(), completed.toString());
        assertThrows(Exception.class, () -> files.openRange(orphan, 0, 1));
        String artifact = completed.path("artifactId").asText();
        var result = data(client.get("/api/artifacts?kind=AUDIO_MP3&workspaceId=" + ws), 200).path("items");
        assertEquals(1, result.size());
        assertEquals(artifact, result.get(0).path("artifactId").asText());
        assertEquals(404, outsider.get("/api/artifacts/" + artifact + "/audio").status());
        var range = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create(client.base() + "/api/artifacts/" + artifact + "/audio"))
                .header("Cookie", client.cookie()).header("Range", "bytes=0-15").build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, range.statusCode());
        assertEquals(16, range.body().length);
        assertEquals("audio/mpeg", range.headers().firstValue("content-type").orElseThrow());
        assertEquals(200, client.getBytes("/api/artifacts/" + artifact + "/download").status());

        assertEquals(200, client.put(workspace, payload(Map.of("name", "复习课", "mediaIds", List.of(ep1), "expectedVersion", 1))).status());
        String remainingPath = "/api/study/cards/" + selection.get(1).cardId();
        JsonNode remaining = data(client.get(remainingPath), 200);
        assertFalse(remaining.path("anchors").get(1).path("clickable").asBoolean());
        assertEquals("REMOVED_FROM_WORKSPACE", remaining.path("anchors").get(1).path("unavailableReason").asText());
        assertEquals(204, client.delete("/api/media/" + ep2 + "?expectedVersion=1").status());
        JsonNode deletedAnchor = data(client.get(remainingPath), 200).path("anchors").get(1);
        assertFalse(deletedAnchor.path("clickable").asBoolean());
        assertEquals("MEDIA_DELETED", deletedAnchor.path("unavailableReason").asText());
        assertEquals("原文", deletedAnchor.path("quote").asText());
        assertEquals(204, client.delete(workspace + "?expectedVersion=2").status());
        assertEquals(404, client.postWithHeaders(workspace + "/audio-jobs", payload(Map.of("cards", selection,
                "voice", "default", "speed", 1.0)), key()).status());
        assertEquals(200, client.getBytes("/api/artifacts/" + artifact + "/download").status());
        assertEquals(204, client.delete("/api/artifacts/" + artifact + "?expectedVersion=0").status());
    }

    private void verifyLegacyZip(TestAccountClient client, String owner, String mediaUid) throws Exception {
        long media = jdbcTemplate.queryForObject("SELECT id FROM media WHERE media_uid = ?", Long.class, mediaUid);
        String source = UUID.randomUUID().toString();
        String key = "exports/test/" + source + ".zip";
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) { zip.finish(); }
        byte[] zip = bytes.toByteArray();
        files.storeExport(key, new ByteArrayInputStream(zip), zip.length, "application/zip");
        artifacts.register(owner, media, "HIGHLIGHT_ZIP", "HIGHLIGHT_EXPORT", source, key,
                "application/zip", "history.zip", zip.length);
        var items = data(client.get("/api/artifacts?kind=HIGHLIGHT_ZIP&mediaId=" + mediaUid), 200).path("items");
        assertEquals(1, items.size());
        var item = items.get(0);
        assertEquals(mediaUid, item.path("mediaId").asText());
        assertTrue(item.path("workspaceId").isNull());
        String path = "/api/artifacts/" + item.path("artifactId").asText();
        var downloaded = client.getBytes(path + "/download");
        assertEquals(200, downloaded.status());
        assertArrayEquals(zip, downloaded.body());
        assertEquals(204, client.delete(path + "?expectedVersion=0").status());
    }

    private CitationView citation(String id, String media, long start) {
        return new CitationView(id, "test_chunk_" + id, media, "来源课", 1, "test_tv", start, start + 2000,
                "原文", "TRANSCRIPT", "SEGMENT", 2, true, null);
    }

    private void retryNow(String job) {
        jdbcTemplate.update("UPDATE study_audio_job SET next_attempt_at = UTC_TIMESTAMP(3) WHERE job_uid = ?", job);
    }

    private String payload(Object value) throws Exception { return json.writeValueAsString(value); }
    private Map<String, String> key() { return Map.of("Idempotency-Key", UUID.randomUUID().toString()); }
    private JsonNode data(TestAccountClient.Response result, int status) throws Exception {
        assertEquals(status, result.status(), result.body());
        return json.readTree(result.body()).path("data");
    }

    @TestConfiguration
    static class Fakes {
        @Bean TestSpeech testSpeech() { return new TestSpeech(); }
        @Bean @Primary NarrationTts testCachedSpeech(TestSpeech provider, TtsCacheRepository cache,
                FileStore store, NarrationProperties properties, MeterRegistry meters) {
            return new CachedNarrationTts(provider, cache, store, properties, meters);
        }
        @Bean @Primary StreamingChatModel testScriptModel() {
            return new StreamingChatModel() {
                @Override public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                    handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("先复习概念。\n再回看原课。"))
                            .tokenUsage(new TokenUsage(20, 10, 30)).build());
                }
            };
        }
    }

    static class TestSpeech implements NarrationTts {
        private final AtomicBoolean failNext = new AtomicBoolean();
        private final AtomicInteger calls = new AtomicInteger();
        @Override public void synthesize(String text, String voice, double speed, java.nio.file.Path output) {
            calls.incrementAndGet();
            if (failNext.getAndSet(false)) throw new IllegalStateException("test segment failure");
            try {
                var process = new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=24000",
                        "-t", "0.6", "-c:a", "libmp3lame", output.toString()).redirectErrorStream(true).start();
                if (!process.waitFor(Duration.ofSeconds(12).toMillis(), TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                    process.destroyForcibly();
                    throw new IllegalStateException("test audio fixture failed");
                }
                assertTrue(Files.size(output) > 0);
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
    }
}
