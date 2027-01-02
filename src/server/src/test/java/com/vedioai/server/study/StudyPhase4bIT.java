package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.worker.StudyExtractWorker;
import com.vedioai.server.study.worker.StudyQuizWorker;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "vedioai.auth.mail.dispatcher-enabled=false",
        "vedioai.study.worker-enabled=false",
        "vedioai.study.phase4b-worker-enabled=false",
        "vedioai.redis.enabled=false",
        "vedioai.mq.enabled=false"
})
@Import(StudyPhase4bIT.FakeModelConfig.class)
class StudyPhase4bIT extends IdentityIntegrationTestBase {

    @Autowired private ObjectMapper json;
    @Autowired private StudyQuizWorker quizWorker;
    @Autowired private StudyExtractWorker extractWorker;

    @Test
    void notesQuizExtractRelationsAndTaskSummaryEndToEnd() throws Exception {
        var owner = registerUser("4B课程主人");
        var other = registerUser("4B其他账号");
        var client = loggedIn(owner.email(), owner.password());
        var outsider = loggedIn(other.email(), other.password());

        String ep1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner.userId(), "第一集.mp4");
        String ep2 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner.userId(), "第二集.mp4");
        seedReadyIndex(owner.userId(), ep1, "第一集关于价格主题词的核心讲解");
        seedReadyIndex(owner.userId(), ep2, "第二集关于耕种主题词与对比择优");

        String ws = data(client.post("/api/study/workspaces",
                payload(Map.of("name", "言语冲刺", "mediaIds", List.of(ep1, ep2)))), 201)
                .path("workspaceId").asText();
        String otherWs = data(client.post("/api/study/workspaces",
                payload(Map.of("name", "另一课程", "mediaIds", List.of()))), 201)
                .path("workspaceId").asText();
        String wsPath = "/api/study/workspaces/" + ws;

        // Seed a verified completed turn with citations across both episodes.
        String thread = data(client.post(wsPath + "/threads", "{\"title\":\"跨集\"}"), 201).path("threadId").asText();
        String turn = "turn_4b_" + UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO study_turn (turn_uid, thread_id, workspace_id, owner_id, request_key, request_hash,
                  question, model, scope_media_ids_json, status, active_slot, evidence_status, answer_text, citations_json, deadline_at)
                SELECT ?, id, workspace_id, owner_id, ?, REPEAT('b',64), '对比两集', 'test', '[]', 'COMPLETED', NULL,
                  'VERIFIED', '两集都强调抓主题词', ?, UTC_TIMESTAMP(3) FROM study_thread WHERE thread_uid = ?
                """, turn, turn, payload(List.of(citation("ev_1", ep1, 17000), citation("ev_2", ep2, 41000))), thread);

        // 3.3 Extract idempotent reuse, accept, merge with version protection, ignore, and relations.
        var extKey = key();
        JsonNode extJob1 = data(client.postWithHeaders(wsPath + "/wiki-extract-jobs",
                payload(Map.of("mediaId", ep1)), extKey), 202);
        JsonNode extJob2 = data(client.postWithHeaders(wsPath + "/wiki-extract-jobs",
                payload(Map.of("mediaId", ep1)), key()), 202);
        assertEquals(extJob1.path("jobId").asText(), extJob2.path("jobId").asText());
        assertEquals(404, outsider.get("/api/study/wiki-extract-jobs/" + extJob1.path("jobId").asText()).status());

        assertTrue(extractWorker.runJob(extJob1.path("jobId").asText()));
        JsonNode extDetail = data(client.get("/api/study/wiki-extract-jobs/" + extJob1.path("jobId").asText()), 200);
        assertEquals("COMPLETED", extDetail.path("job").path("status").asText());
        assertEquals(2, extDetail.path("candidates").size());

        // Task summary shows pending extract review to owner only.
        JsonNode ownerTasks = data(client.get("/api/study/tasks/summary"), 200).path("items");
        assertTrue(ownerTasks.toString().contains(extJob1.path("jobId").asText()));
        assertEquals(0, data(outsider.get("/api/study/tasks/summary"), 200).path("items").size());

        String cand1 = extDetail.path("candidates").get(0).path("candidateId").asText();
        String cand2 = extDetail.path("candidates").get(1).path("candidateId").asText();
        JsonNode extractedCard = data(client.postWithHeaders("/api/study/extract-candidates/" + cand1 + "/accept",
                "{}", key()), 201);
        String cardId1 = extractedCard.path("cardId").asText();
        assertTrue(extractedCard.path("turnId").isNull());
        assertEquals(204, client.post("/api/study/extract-candidates/" + cand2 + "/ignore", "{}").status());

        // Second episode extraction -> merge anchor onto existing manually edited card with conflict protection.
        JsonNode ep2Ext = data(client.postWithHeaders(wsPath + "/wiki-extract-jobs",
                payload(Map.of("mediaId", ep2)), key()), 202);
        assertTrue(extractWorker.runJob(ep2Ext.path("jobId").asText()));
        String ep2Cand = data(client.get("/api/study/wiki-extract-jobs/" + ep2Ext.path("jobId").asText()), 200)
                .path("candidates").get(0).path("candidateId").asText();
        assertEquals(200, client.patch("/api/study/cards/" + cardId1,
                payload(Map.of("version", 1, "kind", "CONCEPT", "title", "人工标题", "body", "人工正文"))).status());
        assertEquals(409, client.postWithHeaders("/api/study/extract-candidates/" + ep2Cand + "/merge",
                payload(Map.of("targetCardId", cardId1, "expectedVersion", 1, "appendBody", "补充")), key()).status());
        JsonNode merged = data(client.postWithHeaders("/api/study/extract-candidates/" + ep2Cand + "/merge",
                payload(Map.of("targetCardId", cardId1, "expectedVersion", 2)), key()), 200);
        assertEquals("人工标题", merged.path("title").asText());
        assertEquals(2, merged.path("anchors").size());

        // Card from turn + bidirectional relations.
        JsonNode cardFromTurn = data(client.postWithHeaders(wsPath + "/cards",
                payload(Map.of("turnId", turn, "citationIds", List.of("ev_1", "ev_2"),
                        "kind", "PITFALL", "title", "漏主题词", "body", "排除缺主题词选项")), key()), 201);
        String cardId2 = cardFromTurn.path("cardId").asText();
        assertEquals(201, client.post("/api/study/cards/" + cardId1 + "/relations",
                payload(Map.of("targetCardId", cardId2, "relationType", "CONTRASTS"))).status());
        assertEquals("OUT", data(client.get("/api/study/cards/" + cardId1 + "/relations"), 200)
                .path("items").get(0).path("direction").asText());
        assertEquals("IN", data(client.get("/api/study/cards/" + cardId2 + "/relations"), 200)
                .path("items").get(0).path("direction").asText());
        assertEquals(200, client.delete("/api/study/cards/" + cardId1 + "/relations?targetCardId="
                + cardId2 + "&relationType=CONTRASTS").status());

        // 3.1 Notes: create, append, conflict, export MD, artifact library download/delete, cross-account 404.
        JsonNode note = data(client.postWithHeaders(wsPath + "/notes",
                payload(Map.of("title", "跨集复习笔记", "body", "第一部分", "turnId", turn,
                        "citationIds", List.of("ev_1", "ev_2"))), key()), 201);
        String noteId = note.path("noteId").asText();
        assertEquals(2, note.path("anchors").size());
        assertEquals(404, outsider.get("/api/study/notes/" + noteId).status());
        JsonNode appended = data(client.post("/api/study/notes/" + noteId + "/append",
                payload(Map.of("version", 1, "cardId", cardId2))), 200);
        assertEquals(2, appended.path("version").asLong());
        assertEquals(409, client.patch("/api/study/notes/" + noteId,
                payload(Map.of("version", 1, "title", "旧", "body", "旧"))).status());
        var exportKey = key();
        JsonNode exported = data(client.postWithHeaders("/api/study/notes/" + noteId + "/export", "{}", exportKey), 201);
        String artId = exported.path("artifactId").asText();
        assertEquals(artId, data(client.postWithHeaders("/api/study/notes/" + noteId + "/export", "{}", exportKey), 201)
                .path("artifactId").asText());
        var artList = data(client.get("/api/artifacts?kind=STUDY_NOTE_MD&workspaceId=" + ws), 200).path("items");
        assertEquals(1, artList.size());
        assertEquals(404, outsider.get("/api/artifacts/" + artId + "/download").status());
        var downloaded = client.getBytes("/api/artifacts/" + artId + "/download");
        assertEquals(200, downloaded.status());
        String md = new String(downloaded.body(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(md.contains("/study?workspaceId=" + ws + "&mediaId=" + ep1 + "&t=17"));
        assertTrue(md.contains("漏主题词"));
        assertEquals(204, client.delete("/api/artifacts/" + artId + "?expectedVersion=0").status());

        // 3.2 Quiz: generate, hide answer before attempt, idempotent submit, wrongOnly, cross-workspace isolation.
        JsonNode quizJob = data(client.postWithHeaders(wsPath + "/quiz-jobs",
                payload(Map.of("cards", List.of(Map.of("cardId", cardId2, "version", 1)), "count", 2)), key()), 202);
        assertTrue(quizWorker.runJob(quizJob.path("jobId").asText()));
        JsonNode items = data(client.get(wsPath + "/quiz-items"), 200).path("items");
        assertEquals(2, items.size());
        assertTrue(items.get(0).path("correctOption").isMissingNode());
        assertTrue(items.get(0).path("explanation").isMissingNode());
        assertEquals(0, data(client.get("/api/study/workspaces/" + otherWs + "/quiz-items"), 200).path("items").size());

        String choiceId = items.get(0).path("kind").asText().equals("SINGLE_CHOICE")
                ? items.get(0).path("itemId").asText() : items.get(1).path("itemId").asText();
        var attemptKey = key();
        JsonNode wrong1 = data(client.postWithHeaders("/api/study/quiz-items/" + choiceId + "/attempts",
                "{\"selectedOption\":\"A\"}", attemptKey), 201);
        JsonNode wrong2 = data(client.postWithHeaders("/api/study/quiz-items/" + choiceId + "/attempts",
                "{\"selectedOption\":\"A\"}", attemptKey), 201);
        assertEquals(wrong1.path("attemptId").asText(), wrong2.path("attemptId").asText());
        assertFalse(wrong1.path("correct").asBoolean());
        assertEquals("B", wrong1.path("correctOption").asText());
        assertEquals(1, data(client.get(wsPath + "/quiz-items?wrongOnly=true"), 200).path("items").size());
        assertEquals(1, data(client.get(wsPath + "/quiz-attempts?wrongOnly=true"), 200).path("items").size());
        assertEquals(404, outsider.postWithHeaders("/api/study/quiz-items/" + choiceId + "/attempts",
                "{\"selectedOption\":\"B\"}", key()).status());

        // Remove ep2 from workspace -> note anchor remains readable but non-clickable.
        assertEquals(200, client.put(wsPath, payload(Map.of("name", "言语冲刺",
                "mediaIds", List.of(ep1), "expectedVersion", 1))).status());
        JsonNode afterRemove = data(client.get("/api/study/notes/" + noteId), 200).path("anchors");
        assertTrue(afterRemove.toString().contains("REMOVED_FROM_WORKSPACE"));
    }

    private void seedReadyIndex(String owner, String mediaUid, String text) {
        long mediaId = jdbcTemplate.queryForObject("SELECT id FROM media WHERE media_uid = ?", Long.class, mediaUid);
        String jobUid = "sidx_4b_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update("""
                INSERT INTO study_media_index (index_job_uid, owner_id, media_id, index_version, is_active,
                    status, stage, transcript_version, transcript_granularity, embedding_model, embedding_dimension, chunk_count)
                VALUES (?, ?, ?, 1, 1, 'READY', 'DONE', 'tv_4b_1', 'SEGMENT', 'BAAI/bge-m3', 1024, 1)
                """, jobUid, owner, mediaId);
        long idxId = jdbcTemplate.queryForObject("SELECT id FROM study_media_index WHERE index_job_uid = ?", Long.class, jobUid);
        jdbcTemplate.update("""
                INSERT INTO study_index_chunk (chunk_uid, media_index_id, owner_id, media_id, index_version,
                    chunk_no, start_ms, end_ms, segment_start_seq, segment_end_seq, granularity, chunk_text)
                VALUES (?, ?, ?, ?, 1, 0, 5000, 45000, 0, 1, 'SEGMENT', ?)
                """, "chk_" + mediaId + "_1_0", idxId, owner, mediaId, text);
    }

    private static CitationView citation(String id, String media, long startMs) {
        return new CitationView(id, "chk_" + id, media, "课程", 1, "tv_1", startMs, startMs + 5000,
                "原文", "TRANSCRIPT", "SEGMENT", 0, true, null);
    }

    private String payload(Object value) throws Exception { return json.writeValueAsString(value); }
    private static Map<String, String> key() { return Map.of("Idempotency-Key", UUID.randomUUID().toString()); }

    private JsonNode data(TestAccountClient.Response response, int status) throws Exception {
        assertEquals(status, response.status(), response.body());
        return json.readTree(response.body()).path("data");
    }

    @TestConfiguration
    static class FakeModelConfig {
        @Bean
        @Primary
        StreamingChatModel phase4bFakeModel() {
            return new StreamingChatModel() {
                @Override
                public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                    String sys = request.messages().getFirst().toString();
                    String reply = sys.contains("测验出题")
                            ? """
                              [
                                {"kind":"SINGLE_CHOICE","stem":"题干一","options":[{"key":"A","text":"错"},{"key":"B","text":"对"},{"key":"C","text":"干扰"},{"key":"D","text":"干扰2"}],"correctOption":"B","explanation":"主题词不可忽略","sourceIds":["src_1"]},
                                {"kind":"TRUE_FALSE","stem":"判断题干","correctOption":"TRUE","explanation":"确实如此","sourceIds":["src_1"]}
                              ]
                              """
                            : """
                              [
                                {"kind":"CONCEPT","title":"候选一","body":"来自字幕的知识点一","sourceIds":["seg_1"]},
                                {"kind":"PITFALL","title":"候选二","body":"来自字幕的易错点二","sourceIds":["seg_1"]}
                              ]
                              """;
                    handler.onCompleteResponse(ChatResponse.builder()
                            .aiMessage(AiMessage.from(reply))
                            .tokenUsage(new TokenUsage(30, 50, 80))
                            .build());
                }
            };
        }
    }
}
