package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.Phase2TestFixtures;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.MediaDeleteService;
import com.vedioai.server.study.StudyTestFixtures.DeterministicEmbeddingModel;
import com.vedioai.server.study.service.StudyIndexService;
import com.vedioai.server.study.service.StudyVectorStore;
import com.vedioai.server.study.worker.StudyIndexWorker;

import dev.langchain4j.model.embedding.EmbeddingModel;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.analysis.asr-enabled=false",
                "vedioai.study.worker-enabled=false",
                "vedioai.redis.enabled=false",
                "vedioai.mq.enabled=false"
        })
@Import(StudyIndexingAndRecoveryIT.EmbeddingTestConfig.class)
class StudyIndexingAndRecoveryIT extends IdentityIntegrationTestBase {

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StudyIndexWorker indexWorker;

    @Autowired
    private StudyIndexService indexService;

    @Autowired
    private StudyVectorStore vectorStore;

    @Autowired
    private MediaDeleteService mediaDeleteService;

    @TestConfiguration
    static class EmbeddingTestConfig {
        @Bean
        @Primary
        EmbeddingModel testEmbeddingModel() {
            return new DeterministicEmbeddingModel(1024);
        }
    }

    @Test
    void indexesExistingTranscriptHandlesMissingAsrRebuildsAtomicallyRecoversFromRedisWipeAndCleansOnDelete()
            throws Exception {

        RegisteredUser user = registerUser("索引与恢复用户");
        TestAccountClient client = loggedIn(user.email(), user.password());

        String mediaWithTranscript = Phase2TestFixtures.createReadyMedia(
                jdbcTemplate, user.userId(), "数据结构-链表.mp4");
        String mediaWithoutTranscript = Phase2TestFixtures.createReadyMedia(
                jdbcTemplate, user.userId(), "无字幕视频.mp4");
        String mediaCoarse = Phase2TestFixtures.createReadyMedia(
                jdbcTemplate, user.userId(), "粗粒度字幕视频.mp4");

        long m1 = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaWithTranscript);
        long m3 = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaCoarse);
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaWithTranscript, 120_000L);
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaCoarse, 180_000L);

        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), m1, 120_000L, List.of(
                new TranscriptSegment(0, 0L, 30_000L, "单向链表的节点包含数据域与后继指针。"),
                new TranscriptSegment(1, 30_000L, 60_000L, "头插法插入节点的时间复杂度是O(1)。"),
                new TranscriptSegment(2, 60_000L, 95_000L, "双向链表支持前后双向遍历与删除。"),
                new TranscriptSegment(3, 95_000L, 120_000L, "循环链表将尾节点指向头节点。")));
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), m3, 180_000L, List.of(
                new TranscriptSegment(0, 0L, 180_000L,
                        "这是一段只有整段文本没有细分句级时间戳的课程转写内容。".repeat(30))));

        TestAccountClient.Response created = client.post(
                "/api/study/workspaces",
                "{\"name\":\"数据结构课\",\"mediaIds\":[\"" + mediaWithTranscript + "\",\""
                        + mediaWithoutTranscript + "\",\"" + mediaCoarse + "\"]}");
        assertEquals(201, created.status(), created.body());
        String workspaceId = objectMapper.readTree(created.body()).path("data").path("workspaceId").asText();

        // Drain all 3 queued index jobs.
        int processed = 0;
        while (indexWorker.runOnce() && processed < 10) {
            processed++;
        }
        assertTrue(processed >= 3);

        // Verify statuses: m1 READY (SEGMENT), m2 FAILED (ASR_NOT_CONFIGURED), m3 READY (COARSE).
        TestAccountClient.Response detail = client.get("/api/study/workspaces/" + workspaceId);
        assertEquals(200, detail.status(), detail.body());
        JsonNode members = objectMapper.readTree(detail.body()).path("data").path("members");
        assertEquals("READY", members.get(0).path("indexStatus").asText());
        assertEquals("SEGMENT", members.get(0).path("transcriptGranularity").asText());
        int v1ChunkCount = members.get(0).path("chunkCount").asInt();
        assertTrue(v1ChunkCount >= 2);
        assertEquals(v1ChunkCount, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v1"));

        assertEquals("FAILED", members.get(1).path("indexStatus").asText());
        assertEquals("ASR_NOT_CONFIGURED", members.get(1).path("failureCode").asText());

        assertEquals("READY", members.get(2).path("indexStatus").asText());
        assertEquals("COARSE", members.get(2).path("transcriptGranularity").asText());

        // Duplicate delivery / re-run of already READY job does not duplicate vectors.
        String v1JobUid = members.get(0).path("indexJobId").asText();
        indexWorker.runJob(v1JobUid, null);
        assertEquals(v1ChunkCount, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v1"));

        // Force rebuild -> creates v2, atomically flips is_active=1 to v2, deletes v1 vectors.
        TestAccountClient.Response rebuild = client.post(
                "/api/study/workspaces/" + workspaceId + "/media/" + mediaWithTranscript + "/index-jobs",
                "{\"forceRebuild\":true}");
        assertEquals(202, rebuild.status(), rebuild.body());
        assertEquals(2, objectMapper.readTree(rebuild.body()).path("data").path("indexVersion").asInt());
        assertTrue(indexWorker.runOnce());
        assertEquals(0L, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v1"));
        assertEquals(v1ChunkCount, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v2"));
        Integer activeVersion = jdbcTemplate.queryForObject(
                "SELECT index_version FROM study_media_index WHERE media_id = ? AND is_active = 1",
                Integer.class,
                m1);
        assertEquals(2, activeVersion);

        // Simulate Redis Stack index wipe on isolated test port 16379 DB 0, then recover from MySQL transcript.
        try (JedisPooled testJedis = new JedisPooled(
                new HostAndPort("127.0.0.1", 16379),
                DefaultJedisClientConfig.builder().database(0).build())) {
            testJedis.flushDB();
        }
        assertEquals(0L, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v2"));

        // Trigger index job with forceRebuild=false: auto-detects missing Redis vectors and queues v3!
        TestAccountClient.Response recoverResp = client.post(
                "/api/study/workspaces/" + workspaceId + "/media/" + mediaWithTranscript + "/index-jobs",
                "{\"forceRebuild\":false}");
        assertEquals(202, recoverResp.status(), recoverResp.body());
        assertEquals(3, objectMapper.readTree(recoverResp.body()).path("data").path("indexVersion").asInt());
        assertTrue(indexWorker.runOnce());
        assertEquals(v1ChunkCount, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v3"));
        assertEquals(0L, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v2"));

        // MediaIngest completion hook queues index for newly READY member media.
        String lateMedia = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "延迟入库.mp4");
        long lateId = StudyTestFixtures.mediaInternalId(jdbcTemplate, lateMedia);
        jdbcTemplate.update("UPDATE media SET status = 'PROBE_PENDING' WHERE id = ?", lateId);
        TestAccountClient.Response ws2 = client.post(
                "/api/study/workspaces",
                "{\"name\":\"入库触发课\",\"mediaIds\":[\"" + lateMedia + "\"]}");
        assertEquals(201, ws2.status(), ws2.body());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM study_media_index WHERE media_id = ?", Integer.class, lateId));
        jdbcTemplate.update("UPDATE media SET status = 'READY' WHERE id = ?", lateId);
        indexService.onMediaReady(user.userId(), lateId, lateMedia);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM study_media_index WHERE media_id = ? AND status = 'QUEUED'",
                Integer.class, lateId));

        // Media deletion marks study_media_index DELETED/is_active=NULL atomically and deletes Redis vectors.
        mediaDeleteService.delete(user.userId(), mediaWithTranscript, 1L);
        Integer nonDeletedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM study_media_index WHERE media_id = ? AND (status <> 'DELETED' OR is_active IS NOT NULL)",
                Integer.class,
                m1);
        assertEquals(0, nonDeletedCount);

        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline
                && vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v3") > 0) {
            Thread.sleep(50);
        }
        assertEquals(0L, vectorStore.countByMediaVer(user.userId(), mediaWithTranscript + "_v3"));
    }
}
