package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.MediaDeleteService;
import com.vedioai.server.study.StudyTestFixtures.DeterministicEmbeddingModel;
import com.vedioai.server.study.StudyTestFixtures.SseEvent;
import com.vedioai.server.study.StudyTestFixtures.SseHttpResult;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.service.ModelGovernanceService.UsageReservation;
import com.vedioai.server.study.worker.StudyIndexWorker;
import com.vedioai.server.study.worker.StudyTurnSweepWorker;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.TokenUsage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.analysis.asr-enabled=false",
                "vedioai.study.worker-enabled=false",
                "vedioai.study.tool-timeout=500ms",
                "vedioai.study.daily-token-limit=200000",
                "vedioai.redis.enabled=false",
                "vedioai.mq.enabled=false"
        })
@Import(StudyAgentSseIT.AgentTestConfig.class)
class StudyAgentSseIT extends IdentityIntegrationTestBase {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StudyIndexWorker indexWorker;

    @Autowired
    private StudyTurnSweepWorker turnSweepWorker;

    @Autowired
    private MediaDeleteService mediaDeleteService;

    @Autowired
    private StudyProperties studyProperties;

    @Autowired
    private ModelGovernanceService governanceService;

    @Autowired
    private DeterministicEmbeddingModel testEmbeddingModel;

    @Autowired
    private ScriptedStreamingChatModel testChatModel;

    @BeforeEach
    void resetTestModels() {
        testEmbeddingModel.setArtificialDelayMs(0L);
        testChatModel.reset();
        studyProperties.setDailyTokenLimit(200_000L);
        studyProperties.setMaxConcurrentCalls(4);
    }

    @TestConfiguration
    static class AgentTestConfig {

        @Bean
        @Primary
        DeterministicEmbeddingModel testEmbeddingModel() {
            return new DeterministicEmbeddingModel(1024);
        }

        @Bean
        @Primary
        ScriptedStreamingChatModel testStreamingChatModel() {
            return new ScriptedStreamingChatModel();
        }
    }

    @Test
    void sharedProviderCapAdmitsOnlyOneOfTwoConcurrentOwnersAndReleasesOnSettlement() throws Exception {
        RegisteredUser ownerA = registerUser("共享配额用户A");
        RegisteredUser ownerB = registerUser("共享配额用户B");
        String ref = UUID.randomUUID().toString();
        String originalGroup = studyProperties.getQuotaGroup();
        studyProperties.setQuotaGroup("test-" + ref);
        studyProperties.setMaxConcurrentCalls(1);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<UsageReservation> first = pool.submit(() -> reserveAtBarrier(ownerA.userId(), ref, ready, start));
            Future<UsageReservation> second = pool.submit(() -> reserveAtBarrier(ownerB.userId(), ref, ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            UsageReservation firstResult = first.get(5, TimeUnit.SECONDS);
            UsageReservation secondResult = second.get(5, TimeUnit.SECONDS);
            assertTrue((firstResult == null) != (secondResult == null), "Exactly one reservation must succeed");

            String rejectedOwner = firstResult == null ? ownerA.userId() : ownerB.userId();
            studyProperties.setQuotaGroup("other-" + ref);
            UsageReservation separate = governanceService.reserve(
                    rejectedOwner, "STUDY_INDEX", ref, "STUDY_EMBEDDING", "embedding", 100, null);
            governanceService.settleFailed(separate, "TEST_FINISHED");

            studyProperties.setQuotaGroup("test-" + ref);
            governanceService.settleSucceeded(firstResult == null ? secondResult : firstResult, 10, 5, 15, "ACTUAL");
            UsageReservation afterSettlement = governanceService.reserve(
                    rejectedOwner, "STUDY_INDEX", ref, "STUDY_EMBEDDING", "embedding", 100, null);
            assertNotNull(afterSettlement);
        } finally {
            governanceService.settleReservedByRef("STUDY_INDEX", ref, "FAILED", "TEST_FINISHED");
            studyProperties.setQuotaGroup(originalGroup);
            studyProperties.setMaxConcurrentCalls(4);
        }
    }

    private UsageReservation reserveAtBarrier(String owner, String ref, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try {
            return governanceService.reserve(owner, "STUDY_INDEX", ref, "STUDY_EMBEDDING", "embedding", 100, null);
        } catch (StudyApiException limited) {
            assertEquals("CONCURRENCY_LIMIT_EXCEEDED", limited.getCode());
            assertEquals(429, limited.getStatus().value());
            return null;
        }
    }

    @Test
    void crossEpisodeRetrievalNoiseIsolationPermissionsOldVersionNoEvidenceAndHistoryClickability()
            throws Exception {

        RegisteredUser userA = registerUser("跨集学习用户A");
        RegisteredUser userB = registerUser("跨账号用户B");
        TestAccountClient clientA = loggedIn(userA.email(), userA.password());
        TestAccountClient clientB = loggedIn(userB.email(), userB.password());

        // Course A (User A): Episode 1 (Gradient Descent) + Episode 2 (Regularization)
        String ep1 = createIndexedMedia(userA.userId(), "第1讲-梯度下降.mp4", 120_000L, List.of(
                new TranscriptSegment(0, 0L, 45_000L, "第1讲核心：梯度下降沿着负梯度方向更新参数，学习率控制步长。"),
                new TranscriptSegment(1, 45_000L, 85_000L, "学习率过大会导致损失函数在最优点附近震荡发散。")));
        String ep2 = createIndexedMedia(userA.userId(), "第2讲-正则化.mp4", 120_000L, List.of(
                new TranscriptSegment(0, 0L, 50_000L, "第2讲核心：L2正则化通过权重衰减抑制模型过拟合。"),
                new TranscriptSegment(1, 50_000L, 100_000L, "验证集误差上升而训练误差下降说明出现过拟合。")));

        // Course B (Same User A - noise course!) & User B (Cross-account noise!)
        String noiseSameUser = createIndexedMedia(userA.userId(), "噪声课-无关内容.mp4", 120_000L, List.of(
                new TranscriptSegment(0, 0L, 60_000L, "噪声视频：梯度下降与L2正则化的秘密干扰片段，绝不应出现在课程A结果中。")));
        String noiseOtherUser = createIndexedMedia(userB.userId(), "他人视频-机密.mp4", 120_000L, List.of(
                new TranscriptSegment(0, 0L, 60_000L, "他人账号机密：梯度下降与L2正则化内部讲义，绝不应跨账号泄露。")));

        String wsA = createWorkspace(clientA, "机器学习双集课", List.of(ep1, ep2));
        createWorkspace(clientA, "干扰课程B", List.of(noiseSameUser));
        createWorkspace(clientB, "他人课程", List.of(noiseOtherUser));
        drainIndexJobs();

        String threadA = createThread(clientA, wsA, "跨集问答会话");

        // One supplier slot still allows chat, embedding and the follow-up chat to run in sequence.
        studyProperties.setMaxConcurrentCalls(1);
        SseHttpResult crossResp = StudyTestFixtures.postSse(
                port,
                clientA,
                "/api/study/threads/" + threadA + "/ask",
                "{\"question\":\"[CROSS_EPISODE] 请结合两节课比较梯度下降学习率与L2正则化\"}",
                Map.of("Idempotency-Key", "cross-ep-" + UUID.randomUUID()));
        assertEquals(200, crossResp.status(), crossResp.rawBody());
        assertTrue(crossResp.contentType().contains("text/event-stream"), crossResp.contentType());
        assertEquals("no", crossResp.accelBuffering());

        List<String> eventNames = crossResp.events().stream().map(SseEvent::event).toList();
        assertTrue(eventNames.contains("turn"));
        assertTrue(eventNames.contains("tool_start"));
        assertTrue(eventNames.contains("tool_done"));
        assertTrue(eventNames.contains("token"));
        assertTrue(eventNames.contains("citations"));
        assertTrue(eventNames.contains("done"));

        JsonNode doneNode = lastEventJson(crossResp.events(), "done");
        assertEquals("COMPLETED", doneNode.path("status").asText());
        assertEquals("VERIFIED", doneNode.path("evidenceStatus").asText());
        String turnUid = doneNode.path("turnId").asText();
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_token_usage WHERE ref_uid = ? AND scenario = 'STUDY_CHAT' AND status = 'SUCCEEDED'",
                Integer.class, turnUid) >= 2);
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_token_usage WHERE ref_uid = ? AND status = 'RESERVED'",
                Integer.class, turnUid));
        JsonNode citations = doneNode.path("citations");
        Set<String> citedMediaIds = new LinkedHashSet<>();
        Map<Integer, JsonNode> ep1Citations = new LinkedHashMap<>();
        for (JsonNode c : citations) {
            citedMediaIds.add(c.path("mediaId").asText());
            assertTrue(c.path("clickable").asBoolean());
            assertTrue(c.path("unavailableReason").isNull());
            if (ep1.equals(c.path("mediaId").asText())) {
                ep1Citations.put(c.path("segmentSeq").asInt(-1), c);
            }
        }
        assertEquals(Set.of(0, 1), ep1Citations.keySet());
        assertEquals(ep1Citations.get(0).path("chunkUid"), ep1Citations.get(1).path("chunkUid"));
        assertEquals(45_000L, ep1Citations.get(1).path("startMs").asLong());
        assertEquals(85_000L, ep1Citations.get(1).path("endMs").asLong());
        assertEquals("学习率过大会导致损失函数在最优点附近震荡发散。", ep1Citations.get(1).path("quote").asText());
        assertTrue(citedMediaIds.contains(ep1), "Expected ep1 citation, got: " + citations);
        assertTrue(citedMediaIds.contains(ep2), "Expected ep2 citation, got: " + citations);
        assertFalse(citedMediaIds.contains(noiseSameUser), "Leaked same-user other course!");
        assertFalse(citedMediaIds.contains(noiseOtherUser), "Leaked other-account media!");
        assertEquals("ACTUAL", doneNode.path("usage").path("usageSource").asText());

        // 2. Unauthorized tool argument (model tries to pass Course B & User B mediaId) + hallucinated [ev_99].
        testChatModel.setUnauthorizedTargetMediaIds(noiseSameUser, noiseOtherUser);
        SseHttpResult unauthResp = StudyTestFixtures.postSse(
                port,
                clientA,
                "/api/study/threads/" + threadA + "/ask",
                "{\"question\":\"[UNAUTH_TOOL] 尝试跨课检索并引用编造证据\"}",
                Map.of("Idempotency-Key", "unauth-" + UUID.randomUUID()));
        assertEquals(200, unauthResp.status(), unauthResp.rawBody());
        JsonNode unauthDone = lastEventJson(unauthResp.events(), "done");
        assertEquals("VERIFIED", unauthDone.path("evidenceStatus").asText());
        for (JsonNode c : unauthDone.path("citations")) {
            assertFalse(noiseSameUser.equals(c.path("mediaId").asText()));
            assertFalse(noiseOtherUser.equals(c.path("mediaId").asText()));
            assertFalse("ev_99".equals(c.path("citationId").asText()));
        }
        // User B cannot inspect User A's thread or turn (404).
        assertEquals(404, clientB.get("/api/study/threads/" + threadA).status());
        assertEquals(404, clientB.get("/api/study/turns/" + doneNode.path("turnId").asText()).status());

        // 3. Old index version isolation: update ep1 transcript and force rebuild to v2.
        long ep1Id = StudyTestFixtures.mediaInternalId(jdbcTemplate, ep1);
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, userA.userId(), ep1Id, 120_000L, List.of(
                new TranscriptSegment(0, 0L, 60_000L, "新版V2字幕：梯度下降使用余弦退火调度学习率。")));
        assertEquals(202, clientA.post(
                "/api/study/workspaces/" + wsA + "/media/" + ep1 + "/index-jobs",
                "{\"forceRebuild\":true}").status());
        drainIndexJobs();

        SseHttpResult v2Resp = StudyTestFixtures.postSse(
                port,
                clientA,
                "/api/study/threads/" + threadA + "/ask",
                "{\"question\":\"[SINGLE_EP1] 余弦退火调度学习率\",\"scopeMediaIds\":[\"" + ep1 + "\"]}",
                Map.of("Idempotency-Key", "v2-check-" + UUID.randomUUID()));
        assertEquals(200, v2Resp.status(), v2Resp.rawBody());
        JsonNode v2Done = lastEventJson(v2Resp.events(), "done");
        assertEquals("VERIFIED", v2Done.path("evidenceStatus").asText());
        assertEquals(2, v2Done.path("citations").get(0).path("indexVersion").asInt());

        // 4. No-evidence question -> evidenceStatus = INSUFFICIENT, empty citations.
        SseHttpResult noEvResp = StudyTestFixtures.postSse(
                port,
                clientA,
                "/api/study/threads/" + threadA + "/ask",
                "{\"question\":\"[NO_EVIDENCE] 课程里推荐哪种 Kubernetes CNI 插件？\"}",
                Map.of("Idempotency-Key", "no-ev-" + UUID.randomUUID()));
        assertEquals(200, noEvResp.status(), noEvResp.rawBody());
        JsonNode noEvDone = lastEventJson(noEvResp.events(), "done");
        assertEquals("INSUFFICIENT", noEvDone.path("evidenceStatus").asText());
        assertEquals("当前课程字幕没有足够证据回答这个问题。", noEvDone.path("answer").asText());
        assertEquals(0, noEvDone.path("citations").size());
        assertTrue(noEvDone.path("toolSteps").get(0).path("hitCount").asInt() > 0);

        // 5. Remove ep2 from workspace & delete ep1 -> historical citations preserve metadata but become unclickable!
        TestAccountClient.Response wsUpdate = clientA.put(
                "/api/study/workspaces/" + wsA,
                "{\"name\":\"机器学习双集课\",\"category\":\"\",\"mediaIds\":[\"" + ep1 + "\"],\"expectedVersion\":1}");
        assertEquals(200, wsUpdate.status(), wsUpdate.body());

        TestAccountClient.Response afterRemove = clientA.get("/api/study/turns/" + doneNode.path("turnId").asText());
        assertEquals(200, afterRemove.status(), afterRemove.body());
        JsonNode refreshedCitations = objectMapper.readTree(afterRemove.body()).path("data").path("citations");
        boolean sawRemovedEp2 = false;
        boolean sawClickableEp1 = false;
        for (JsonNode c : refreshedCitations) {
            if (ep2.equals(c.path("mediaId").asText())) {
                assertFalse(c.path("clickable").asBoolean());
                assertEquals("REMOVED_FROM_WORKSPACE", c.path("unavailableReason").asText());
                assertEquals("第2讲-正则化.mp4", c.path("mediaTitle").asText());
                sawRemovedEp2 = true;
            }
            if (ep1.equals(c.path("mediaId").asText())) {
                assertTrue(c.path("clickable").asBoolean());
                sawClickableEp1 = true;
            }
        }
        assertTrue(sawRemovedEp2 && sawClickableEp1);

        mediaDeleteService.delete(userA.userId(), ep1, 1L);
        TestAccountClient.Response afterDelete = clientA.get("/api/study/turns/" + doneNode.path("turnId").asText());
        assertEquals(200, afterDelete.status(), afterDelete.body());
        JsonNode deletedCitations = objectMapper.readTree(afterDelete.body()).path("data").path("citations");
        boolean sawDeletedEp1 = false;
        for (JsonNode c : deletedCitations) {
            if (ep1.equals(c.path("mediaId").asText())) {
                assertFalse(c.path("clickable").asBoolean());
                assertEquals("MEDIA_DELETED", c.path("unavailableReason").asText());
                sawDeletedEp1 = true;
            }
        }
        assertTrue(sawDeletedEp1);
    }

    @Test
    void disconnectRecoveryIdempotencyConflictCancelSessionTimeoutBudgetAndSweeper() throws Exception {
        RegisteredUser user = registerUser("可靠性验证用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String mediaId = createIndexedMedia(user.userId(), "第1讲-可靠性.mp4", 90_000L, List.of(
                new TranscriptSegment(0, 0L, 45_000L, "可靠性设计强调幂等提交、断线可查回与预算上限控制。")));
        String wsId = createWorkspace(client, "可靠性课程", List.of(mediaId));
        drainIndexJobs();
        String threadId = createThread(client, wsId, "可靠性会话");

        // 1. SSE disconnect mid-stream: abort client right after reading `turn` event;
        //    backend continues and persists COMPLETED turn; client recovers via GET /turns/{turnId}.
        CountDownLatch slowGate = new CountDownLatch(1);
        CountDownLatch startedStreaming = new CountDownLatch(1);
        testChatModel.setSlowStreamControls(startedStreaming, slowGate);

        String disconnectKey = "disc-" + UUID.randomUUID();
        String turnIdAfterDisconnect = openSseReadTurnIdThenAbort(
                client,
                "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"[SLOW_DISCONNECT] 断线恢复验证\"}",
                disconnectKey);
        assertNotNull(turnIdAfterDisconnect);
        assertTrue(startedStreaming.await(5, TimeUnit.SECONDS));

        // While RUNNING: duplicate request with same or different key returns 409 REQUEST_IN_PROGRESS + turnId!
        SseHttpResult inProgressSameKey = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"[SLOW_DISCONNECT] 断线恢复验证\"}",
                Map.of("Idempotency-Key", disconnectKey));
        assertEquals(409, inProgressSameKey.status(), inProgressSameKey.rawBody());
        JsonNode errBody = objectMapper.readTree(inProgressSameKey.rawBody()).path("error");
        assertEquals("REQUEST_IN_PROGRESS", errBody.path("code").asText());
        assertEquals(turnIdAfterDisconnect, errBody.path("details").path("turnId").asText());
        assertEquals("RUNNING", errBody.path("details").path("status").asText());

        // Release backend model stream so turn completes even though SSE client already disconnected.
        slowGate.countDown();
        JsonNode recoveredTurn = awaitTurnTerminal(client, turnIdAfterDisconnect);
        assertEquals("COMPLETED", recoveredTurn.path("status").asText());
        assertEquals("VERIFIED", recoveredTurn.path("evidenceStatus").asText());

        // 2. Idempotency replay after completion -> SSE replays with reused=true and single DB row.
        testChatModel.reset();
        SseHttpResult replay = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"[SLOW_DISCONNECT] 断线恢复验证\"}",
                Map.of("Idempotency-Key", disconnectKey));
        assertEquals(200, replay.status(), replay.rawBody());
        JsonNode replayTurnEvent = lastEventJson(replay.events(), "turn");
        assertTrue(replayTurnEvent.path("reused").asBoolean());
        assertEquals(turnIdAfterDisconnect, replayTurnEvent.path("turnId").asText());
        Integer dbTurnCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM study_turn WHERE owner_id = ? AND request_key = ?",
                Integer.class, user.userId(), disconnectKey);
        assertEquals(1, dbTurnCount);

        // Same key + different body -> 409 IDEMPOTENCY_KEY_CONFLICT (clean JSON even with Accept: text/event-stream).
        SseHttpResult conflict = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"完全不同的问题\"}",
                Map.of("Idempotency-Key", disconnectKey));
        assertEquals(409, conflict.status(), conflict.rawBody());
        assertTrue(conflict.rawBody().contains("IDEMPOTENCY_KEY_CONFLICT"), conflict.rawBody());

        // 3. Turn cancellation -> CANCELLED, active_slot released, usage settled CANCELLED.
        CountDownLatch cancelStarted = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        testChatModel.setSlowStreamControls(cancelStarted, neverReleased);
        String cancelKey = "cancel-" + UUID.randomUUID();
        ExecutorService bg = Executors.newSingleThreadExecutor();
        try {
            Future<SseHttpResult> slowFuture = bg.submit(() -> StudyTestFixtures.postSse(
                    port, client, "/api/study/threads/" + threadId + "/ask",
                    "{\"question\":\"[SLOW_CANCEL] 可取消的长问答\"}",
                    Map.of("Idempotency-Key", cancelKey)));
            assertTrue(cancelStarted.await(5, TimeUnit.SECONDS));
            String runningTurnId = jdbcTemplate.queryForObject(
                    "SELECT turn_uid FROM study_turn WHERE request_key = ?", String.class, cancelKey);
            assertNotNull(runningTurnId);

            TestAccountClient.Response cancelResp = client.post(
                    "/api/study/turns/" + runningTurnId + "/cancel", "{}");
            assertEquals(200, cancelResp.status(), cancelResp.body());
            JsonNode cancelledTurn = objectMapper.readTree(cancelResp.body()).path("data");
            assertEquals("CANCELLED", cancelledTurn.path("status").asText());
            assertTrue(cancelledTurn.path("cancelRequested").asBoolean());
            slowFuture.get(5, TimeUnit.SECONDS);
        } finally {
            bg.shutdownNow();
            testChatModel.reset();
        }

        // 4. Tool timeout (embedding delay 1200ms > toolTimeout 500ms) -> tool step TIMEOUT, turn completes!
        testEmbeddingModel.setArtificialDelayMs(1200L);
        SseHttpResult timeoutResp = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"[TOOL_TIMEOUT] 检索工具超时场景\"}",
                Map.of("Idempotency-Key", "timeout-" + UUID.randomUUID()));
        testEmbeddingModel.setArtificialDelayMs(0L);
        assertEquals(200, timeoutResp.status(), timeoutResp.rawBody());
        JsonNode timeoutDone = lastEventJson(timeoutResp.events(), "done");
        assertEquals("COMPLETED", timeoutDone.path("status").asText());
        assertEquals("TIMEOUT", timeoutDone.path("toolSteps").get(0).path("status").asText());

        // 5. Usage summary & budget exhaustion -> 429 BUDGET_EXCEEDED.
        TestAccountClient.Response summaryResp = client.get("/api/study/usage/summary");
        assertEquals(200, summaryResp.status(), summaryResp.body());
        JsonNode summary = objectMapper.readTree(summaryResp.body()).path("data");
        assertTrue(summary.path("todayUsedTokens").asLong() > 0);
        assertTrue(summary.path("scenarios").size() >= 1);

        studyProperties.setDailyTokenLimit(100L);
        SseHttpResult budgetResp = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"预算耗尽测试\"}",
                Map.of("Idempotency-Key", "budget-" + UUID.randomUUID()));
        assertEquals(429, budgetResp.status(), budgetResp.rawBody());
        assertTrue(budgetResp.rawBody().contains("BUDGET_EXCEEDED"), budgetResp.rawBody());
        studyProperties.setDailyTokenLimit(200_000L);

        // 6. Sweeper reclaims stalled RUNNING turns past deadline_at -> UNKNOWN + frees active_slot.
        long threadRowId = jdbcTemplate.queryForObject(
                "SELECT id FROM study_thread WHERE thread_uid = ?", Long.class, threadId);
        long wsRowId = jdbcTemplate.queryForObject(
                "SELECT id FROM study_workspace WHERE workspace_uid = ?", Long.class, wsId);
        String stalledUid = "sturn_stalled_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO study_turn
                    (turn_uid, thread_id, workspace_id, owner_id, request_key, request_hash,
                     question, model, scope_media_ids_json, status, active_slot, evidence_status, deadline_at)
                VALUES (?, ?, ?, ?, ?, REPEAT('a', 64), 'stalled', 'deepseek-ai/DeepSeek-V3.2',
                        '[]', 'RUNNING', 1, 'PENDING', DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 SECOND))
                """,
                stalledUid, threadRowId, wsRowId, user.userId(), "stalled-" + UUID.randomUUID());
        jdbcTemplate.update(
                """
                INSERT INTO ai_token_usage
                    (call_uid, owner_id, ref_type, ref_uid, scenario, provider, quota_group,
                     model, config_version, status, reserved_tokens, usage_source)
                VALUES (?, ?, 'STUDY_TURN', ?, 'STUDY_CHAT', 'siliconflow', 'siliconflow-default',
                        'deepseek-ai/DeepSeek-V3.2', 'study-v1', 'RESERVED', 4000, 'UNKNOWN')
                """,
                "call_stalled_" + UUID.randomUUID().toString().replace("-", ""), user.userId(), stalledUid);

        assertTrue(turnSweepWorker.sweepOnce());
        assertEquals("UNKNOWN", jdbcTemplate.queryForObject(
                "SELECT status FROM study_turn WHERE turn_uid = ?", String.class, stalledUid));
        assertEquals("UNKNOWN", jdbcTemplate.queryForObject(
                "SELECT status FROM ai_token_usage WHERE ref_uid = ?", String.class, stalledUid));

        // 7. Session revocation -> 401 SESSION_EXPIRED on /api/study/threads/{id}/ask.
        TestAccountClient secondDevice = loggedIn(user.email(), user.password());
        String changePwd = "{\"currentPassword\":\"" + user.password()
                + "\",\"newPassword\":\"Revoked-New-Pass-99!\"}";
        assertEquals(204, secondDevice.post("/api/auth/password/change", changePwd).status());

        SseHttpResult afterRevoke = StudyTestFixtures.postSse(
                port, client, "/api/study/threads/" + threadId + "/ask",
                "{\"question\":\"会话失效后提问\"}",
                Map.of("Idempotency-Key", "revoked-" + UUID.randomUUID()));
        assertEquals(401, afterRevoke.status(), afterRevoke.rawBody());
        assertTrue(afterRevoke.rawBody().contains("SESSION_EXPIRED"), afterRevoke.rawBody());
    }

    private String createIndexedMedia(
            String ownerId,
            String title,
            long durationMs,
            List<TranscriptSegment> segments) {

        String mediaUid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, ownerId, title);
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaUid, durationMs);
        long mediaId = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaUid);
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, ownerId, mediaId, durationMs, segments);
        return mediaUid;
    }

    private String createWorkspace(TestAccountClient client, String name, List<String> mediaIds)
            throws Exception {

        String body = objectMapper.writeValueAsString(Map.of(
                "name", name,
                "category", "测试",
                "mediaIds", mediaIds));
        TestAccountClient.Response resp = client.post("/api/study/workspaces", body);
        assertEquals(201, resp.status(), resp.body());
        return objectMapper.readTree(resp.body()).path("data").path("workspaceId").asText();
    }

    private String createThread(TestAccountClient client, String workspaceId, String title) throws Exception {
        TestAccountClient.Response resp = client.post(
                "/api/study/workspaces/" + workspaceId + "/threads",
                "{\"title\":\"" + title + "\"}");
        assertEquals(201, resp.status(), resp.body());
        return objectMapper.readTree(resp.body()).path("data").path("threadId").asText();
    }

    private void drainIndexJobs() {
        int guard = 0;
        while (indexWorker.runOnce() && guard < 20) {
            guard++;
        }
    }

    private JsonNode lastEventJson(List<SseEvent> events, String name) throws Exception {
        for (int i = events.size() - 1; i >= 0; i--) {
            if (name.equals(events.get(i).event())) {
                return objectMapper.readTree(events.get(i).data());
            }
        }
        throw new AssertionError("Missing SSE event: " + name + " in " + events);
    }

    private String openSseReadTurnIdThenAbort(
            TestAccountClient client,
            String path,
            String body,
            String idempotencyKey) throws Exception {

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("Cookie", client.cookie())
                .header("X-CSRF-TOKEN", client.csrfToken())
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        try (InputStream in = resp.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            boolean nextIsTurnData = false;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:") && line.contains("turn")) {
                    nextIsTurnData = true;
                } else if (nextIsTurnData && line.startsWith("data:")) {
                    String json = line.substring("data:".length()).trim();
                    return objectMapper.readTree(json).path("turnId").asText();
                }
            }
        }
        return null;
    }

    private JsonNode awaitTurnTerminal(TestAccountClient client, String turnId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            TestAccountClient.Response resp = client.get("/api/study/turns/" + turnId);
            assertEquals(200, resp.status(), resp.body());
            JsonNode data = objectMapper.readTree(resp.body()).path("data");
            if (!"RUNNING".equals(data.path("status").asText())) {
                return data;
            }
            Thread.sleep(60);
        }
        throw new AssertionError("Timed out waiting for turn " + turnId);
    }

    /**
     * Deterministic StreamingChatModel that executes genuine multi-step LangChain4j tool loops
     * against real StudyAgentTools and real Redis Stack vector search.
     */
    static final class ScriptedStreamingChatModel implements StreamingChatModel {

        private static final Pattern EV_PATTERN = Pattern.compile("\\[(ev_\\d+)]");

        private final AtomicReference<List<String>> unauthorizedTargets = new AtomicReference<>(List.of());
        private final AtomicReference<CountDownLatch> slowStarted = new AtomicReference<>();
        private final AtomicReference<CountDownLatch> slowRelease = new AtomicReference<>();

        void reset() {
            unauthorizedTargets.set(List.of());
            slowStarted.set(null);
            slowRelease.set(null);
        }

        void setUnauthorizedTargetMediaIds(String... mediaIds) {
            unauthorizedTargets.set(List.of(mediaIds));
        }

        void setSlowStreamControls(CountDownLatch started, CountDownLatch release) {
            slowStarted.set(started);
            slowRelease.set(release);
        }

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            List<ChatMessage> messages = chatRequest.messages();
            String latestQuestion = "";
            int lastUserIdx = -1;
            for (int i = 0; i < messages.size(); i++) {
                if (messages.get(i) instanceof UserMessage um) {
                    latestQuestion = um.singleText();
                    lastUserIdx = i;
                }
            }
            List<ToolExecutionResultMessage> turnToolResults = new ArrayList<>();
            for (int i = lastUserIdx + 1; i < messages.size(); i++) {
                if (messages.get(i) instanceof ToolExecutionResultMessage tr) {
                    turnToolResults.add(tr);
                }
            }

            if (turnToolResults.isEmpty()) {
                handleFirstRound(latestQuestion, handler);
            } else {
                handleFinalRound(latestQuestion, turnToolResults, handler);
            }
        }

        private void handleFirstRound(String question, StreamingChatResponseHandler handler) {
            List<ToolExecutionRequest> requests = new ArrayList<>();
            if (question.contains("[CROSS_EPISODE]")) {
                requests.add(ToolExecutionRequest.builder()
                        .id("call_1")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"梯度下降 学习率 负梯度\",\"topK\":3}")
                        .build());
                requests.add(ToolExecutionRequest.builder()
                        .id("call_2")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"L2正则化 权重衰减 过拟合\",\"topK\":3}")
                        .build());
            } else if (question.contains("[UNAUTH_TOOL]")) {
                int idx = 1;
                for (String badMedia : unauthorizedTargets.get()) {
                    requests.add(ToolExecutionRequest.builder()
                            .id("call_bad_" + idx++)
                            .name("searchCourseSegments")
                            .arguments("{\"query\":\"梯度下降\",\"mediaId\":\"" + badMedia + "\",\"topK\":3}")
                            .build());
                }
                requests.add(ToolExecutionRequest.builder()
                        .id("call_ok")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"梯度下降 学习率\",\"topK\":2}")
                        .build());
            } else if (question.contains("[NO_EVIDENCE]")) {
                requests.add(ToolExecutionRequest.builder()
                        .id("call_noev")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"Kubernetes CNI 插件\",\"topK\":2}")
                        .build());
            } else if (question.contains("[SINGLE_EP1]")) {
                requests.add(ToolExecutionRequest.builder()
                        .id("call_v2")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"余弦退火调度学习率\",\"topK\":3}")
                        .build());
            } else if (question.contains("[TOOL_TIMEOUT]")) {
                requests.add(ToolExecutionRequest.builder()
                        .id("call_to")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"可靠性设计\",\"topK\":2}")
                        .build());
            } else {
                requests.add(ToolExecutionRequest.builder()
                        .id("call_default")
                        .name("searchCourseSegments")
                        .arguments("{\"query\":\"可靠性设计 幂等 断线\",\"topK\":2}")
                        .build());
            }

            AiMessage toolCallMsg = AiMessage.from(requests);
            handler.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(toolCallMsg)
                    .tokenUsage(new TokenUsage(60, 20, 80))
                    .build());
        }

        private void handleFinalRound(
                String question,
                List<ToolExecutionResultMessage> toolResults,
                StreamingChatResponseHandler handler) {

            Set<String> seenEvIds = new LinkedHashSet<>();
            for (ToolExecutionResultMessage tr : toolResults) {
                Matcher m = EV_PATTERN.matcher(tr.text() == null ? "" : tr.text());
                while (m.find()) {
                    seenEvIds.add(m.group(1));
                }
            }

            String answer;
            if (question.contains("[NO_EVIDENCE]")) {
                answer = "当前课程字幕没有足够证据回答这个问题。\n课程中只包含机器学习背景[ev_1]。";
            } else if (question.contains("[UNAUTH_TOOL]")) {
                String validRef = seenEvIds.isEmpty() ? "" : "[" + seenEvIds.iterator().next() + "]";
                answer = "仅依据合法课程片段" + validRef + "作答，附加测试编造标记[ev_99]。";
            } else if (question.contains("[TOOL_TIMEOUT]")) {
                answer = "检索工具已超时，当前无法提供足够证据。";
            } else {
                StringBuilder sb = new StringBuilder("综合课程字幕证据：");
                for (String evId : seenEvIds) {
                    sb.append("参考[").append(evId).append("]；");
                }
                sb.append("结论已核对。");
                answer = sb.toString();
            }

            AtomicBoolean cancelled = new AtomicBoolean(false);
            StreamingHandle streamingHandle = new StreamingHandle() {
                @Override
                public void cancel() {
                    cancelled.set(true);
                }

                @Override
                public boolean isCancelled() {
                    return cancelled.get();
                }
            };
            PartialResponseContext ctx = new PartialResponseContext(streamingHandle);

            if (question.contains("[SLOW_DISCONNECT]") || question.contains("[SLOW_CANCEL]")) {
                handler.onPartialResponse(new PartialResponse("正在流式生成："), ctx);
                CountDownLatch started = slowStarted.get();
                if (started != null) {
                    started.countDown();
                }
                CountDownLatch gate = slowRelease.get();
                long waitUntil = System.currentTimeMillis() + 8000L;
                while (System.currentTimeMillis() < waitUntil && !cancelled.get()) {
                    if (gate != null && gate.getCount() == 0) {
                        break;
                    }
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        cancelled.set(true);
                        break;
                    }
                }
                if (cancelled.get()) {
                    return;
                }
                handler.onPartialResponse(new PartialResponse(answer), ctx);
                handler.onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("正在流式生成：" + answer))
                        .tokenUsage(new TokenUsage(90, 35, 125))
                        .build());
                return;
            }

            int mid = Math.max(1, answer.length() / 2);
            handler.onPartialResponse(new PartialResponse(answer.substring(0, mid)), ctx);
            handler.onPartialResponse(new PartialResponse(answer.substring(mid)), ctx);
            handler.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.from(answer))
                    .tokenUsage(new TokenUsage(100, 40, 140))
                    .build());
        }
    }
}
