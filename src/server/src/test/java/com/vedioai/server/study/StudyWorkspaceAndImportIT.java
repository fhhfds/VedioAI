package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.study.worker-enabled=false",
                "vedioai.redis.enabled=false",
                "vedioai.mq.enabled=false"
        })
class StudyWorkspaceAndImportIT extends IdentityIntegrationTestBase {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void crudOptimisticLockCrossAccountIsolationAndArchivePreserveMedia() throws Exception {
        RegisteredUser userA = registerUser("课程主人A");
        RegisteredUser userB = registerUser("课程他人B");
        TestAccountClient clientA = loggedIn(userA.email(), userA.password());
        TestAccountClient clientB = loggedIn(userB.email(), userB.password());

        String mediaA1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, userA.userId(), "第1讲-导论.mp4");
        String mediaA2 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, userA.userId(), "第2讲-进阶.mp4");
        String mediaB1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, userB.userId(), "他人视频.mp4");

        // User A cannot bind User B's media (SEC-01 -> 404).
        TestAccountClient.Response crossBind = clientA.post(
                "/api/study/workspaces",
                "{\"name\":\"非法绑定\",\"mediaIds\":[\"" + mediaB1 + "\"]}");
        assertEquals(404, crossBind.status(), crossBind.body());

        // Create workspace with 2 READY media; auto-enqueues QUEUED study_media_index jobs.
        TestAccountClient.Response created = clientA.post(
                "/api/study/workspaces",
                "{\"name\":\"机器学习基础\",\"category\":\"AI\",\"mediaIds\":[\"" + mediaA1 + "\",\"" + mediaA2 + "\"]}");
        assertEquals(201, created.status(), created.body());
        JsonNode createdData = objectMapper.readTree(created.body()).path("data");
        String workspaceId = createdData.path("workspaceId").asText();
        assertNotNull(workspaceId);
        assertEquals(1L, createdData.path("version").asLong());
        assertEquals(2, createdData.path("members").size());
        assertEquals("QUEUED", createdData.path("members").get(0).path("indexStatus").asText());
        assertEquals("NONE", createdData.path("members").get(0).path("transcriptGranularity").asText());

        // List workspaces reflects indexingCount = 2.
        TestAccountClient.Response listed = clientA.get("/api/study/workspaces");
        assertEquals(200, listed.status(), listed.body());
        JsonNode listItems = objectMapper.readTree(listed.body()).path("data").path("items");
        assertEquals(1, listItems.size());
        assertEquals(2, listItems.get(0).path("mediaCount").asInt());
        assertEquals(2, listItems.get(0).path("indexingCount").asInt());

        // User B cannot read, update, delete, or create threads in User A's workspace.
        assertEquals(404, clientB.get("/api/study/workspaces/" + workspaceId).status());
        assertEquals(404, clientB.put(
                "/api/study/workspaces/" + workspaceId,
                "{\"name\":\"篡改\",\"mediaIds\":[],\"expectedVersion\":1}").status());
        assertEquals(404, clientB.delete("/api/study/workspaces/" + workspaceId).status());
        assertEquals(404, clientB.post("/api/study/workspaces/" + workspaceId + "/threads", "{}").status());

        // Update with correct version succeeds (version 1 -> 2) and reorders members.
        TestAccountClient.Response updated = clientA.put(
                "/api/study/workspaces/" + workspaceId,
                "{\"name\":\"机器学习基础-修订\",\"category\":\"ML\",\"mediaIds\":[\""
                        + mediaA2 + "\",\"" + mediaA1 + "\"],\"expectedVersion\":1}");
        assertEquals(200, updated.status(), updated.body());
        JsonNode updatedData = objectMapper.readTree(updated.body()).path("data");
        assertEquals(2L, updatedData.path("version").asLong());
        assertEquals(mediaA2, updatedData.path("members").get(0).path("mediaId").asText());
        assertEquals(0, updatedData.path("members").get(0).path("sortOrder").asInt());
        assertEquals(mediaA1, updatedData.path("members").get(1).path("mediaId").asText());
        assertEquals(1, updatedData.path("members").get(1).path("sortOrder").asInt());

        // Stale expectedVersion returns 409 VERSION_CONFLICT.
        TestAccountClient.Response stale = clientA.put(
                "/api/study/workspaces/" + workspaceId,
                "{\"name\":\"冲突写入\",\"mediaIds\":[],\"expectedVersion\":1}");
        assertEquals(409, stale.status(), stale.body());
        assertTrue(stale.body().contains("VERSION_CONFLICT"), stale.body());

        // Create thread before archive.
        TestAccountClient.Response threadResp = clientA.post(
                "/api/study/workspaces/" + workspaceId + "/threads",
                "{\"title\":\"第一章提问\"}");
        assertEquals(201, threadResp.status(), threadResp.body());
        String threadId = objectMapper.readTree(threadResp.body()).path("data").path("threadId").asText();

        // Archive workspace -> 204; closes workspace, thread, and ask access, while media remains READY.
        assertEquals(204, clientA.delete("/api/study/workspaces/" + workspaceId).status());
        assertEquals(404, clientA.get("/api/study/workspaces/" + workspaceId).status());
        assertEquals(404, clientA.get("/api/study/threads/" + threadId).status());
        assertEquals(404, clientA.postWithHeaders(
                "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"归档后提问\"}",
                java.util.Map.of("Idempotency-Key", "arch-" + UUID.randomUUID())).status());

        // Source media is untouched in media library.
        TestAccountClient.Response mediaDetail = clientA.get("/api/media/" + mediaA1);
        assertEquals(200, mediaDetail.status(), mediaDetail.body());
        assertTrue(mediaDetail.body().contains("\"status\":\"READY\""));
    }

    @Test
    void localWorkspaceImportIsIdempotentAndFiltersMissingOrUnauthorizedMediaAndLegacyRuns() throws Exception {
        RegisteredUser userA = registerUser("导入用户A");
        RegisteredUser userB = registerUser("导入用户B");
        TestAccountClient clientA = loggedIn(userA.email(), userA.password());

        String mediaA1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, userA.userId(), "我的课程1.mp4");
        String mediaB1 = Phase2TestFixtures.createReadyMedia(jdbcTemplate, userB.userId(), "别人的视频.mp4");
        long mediaA1Row = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaA1);
        long mediaB1Row = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaB1);

        String legacyA = "ana_leg_a_" + UUID.randomUUID().toString().replace("-", "");
        String legacyB = "ana_leg_b_" + UUID.randomUUID().toString().replace("-", "");
        Phase2TestFixtures.createAnalysisRun(jdbcTemplate, userA.userId(), mediaA1Row, legacyA, "SUCCEEDED");
        Phase2TestFixtures.createAnalysisRun(jdbcTemplate, userB.userId(), mediaB1Row, legacyB, "SUCCEEDED");

        String localKey = "local-ws-" + UUID.randomUUID();
        String payload = """
                {
                  "items": [
                    {
                      "localWorkspaceId": "%s",
                      "name": "高数冲刺",
                      "category": "数学",
                      "mediaIds": ["%s", "%s", "med_nonexistent_123"],
                      "legacyAnalysisIds": ["%s", "%s", "ana_missing_999"]
                    }
                  ]
                }
                """.formatted(localKey, mediaA1, mediaB1, legacyA, legacyB);

        TestAccountClient.Response first = clientA.post("/api/study/workspaces/imports", payload);
        assertEquals(200, first.status(), first.body());
        JsonNode firstData = objectMapper.readTree(first.body()).path("data");
        assertEquals(1, firstData.path("imported").size());
        assertEquals(0, firstData.path("skippedCount").asInt());
        assertEquals(2, firstData.path("filteredMediaCount").asInt());

        String importedWsId = firstData.path("imported").get(0).path("workspaceId").asText();
        TestAccountClient.Response detail = clientA.get("/api/study/workspaces/" + importedWsId);
        assertEquals(200, detail.status(), detail.body());
        JsonNode detailData = objectMapper.readTree(detail.body()).path("data");
        assertEquals(1, detailData.path("members").size());
        assertEquals(mediaA1, detailData.path("members").get(0).path("mediaId").asText());
        assertEquals(1, detailData.path("legacyLinks").size());
        assertEquals(legacyA, detailData.path("legacyLinks").get(0).path("analysisId").asText());
        assertFalse(detail.body().contains(legacyB));
        assertFalse(detail.body().contains(mediaB1));

        // Repeat import with same localWorkspaceId is idempotent.
        TestAccountClient.Response second = clientA.post("/api/study/workspaces/imports", payload);
        assertEquals(200, second.status(), second.body());
        JsonNode secondData = objectMapper.readTree(second.body()).path("data");
        assertEquals(0, secondData.path("imported").size());
        assertEquals(1, secondData.path("skippedCount").asInt());
        assertEquals(0, secondData.path("filteredMediaCount").asInt());
    }
}
