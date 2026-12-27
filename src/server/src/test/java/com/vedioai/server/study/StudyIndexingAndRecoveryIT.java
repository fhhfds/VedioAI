package com.vedioai.server.study;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.vedioai.server.study.repository.StudyIndexRepository;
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
    private StudyIndexRepository indexRepository;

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
    void lateOlderRebuildCannotReplaceNewerPublishedVersion() throws Exception {
        RegisteredUser user = registerUser("乱序重建用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String mediaUid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "乱序重建.mp4");
        long mediaId = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaUid);
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaUid, 90_000L);
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), mediaId, 90_000L, List.of(
                new TranscriptSegment(0, 0L, 45_000L, "课程第一段。"),
                new TranscriptSegment(1, 45_000L, 90_000L, "课程第二段。")));

        TestAccountClient.Response created = client.post("/api/study/workspaces",
                "{\"name\":\"乱序重建课\",\"mediaIds\":[\"" + mediaUid + "\"]}");
        assertEquals(201, created.status(), created.body());
        String workspaceUid = objectMapper.readTree(created.body()).path("data").path("workspaceId").asText();
        String olderUid = indexRepository.findInFlightJob(mediaId).orElseThrow().indexJobUid();
        TestAccountClient.Response rebuilt = client.post(
                "/api/study/workspaces/" + workspaceUid + "/media/" + mediaUid + "/index-jobs",
                "{\"forceRebuild\":true}");
        assertEquals(202, rebuilt.status(), rebuilt.body());
        String newerUid = objectMapper.readTree(rebuilt.body()).path("data").path("indexJobId").asText();

        indexWorker.runJob(newerUid, null);
        var published = indexRepository.findActiveIndex(mediaId).orElseThrow();
        assertEquals(2, published.indexVersion());
        indexWorker.runJob(olderUid, null);
        indexWorker.runJob(olderUid, null);

        assertEquals(newerUid, indexRepository.findActiveIndex(mediaId).orElseThrow().indexJobUid());
        assertEquals("INDEX_SUPERSEDED", indexRepository.findByJobUid(user.userId(), olderUid)
                .orElseThrow().failureCode());
        assertTrue(published.chunkCount() > 0);
        assertEquals(published.chunkCount(), vectorStore.countByMediaVer(user.userId(), mediaUid + "_v2"));
        assertEquals(0L, vectorStore.countByMediaVer(user.userId(), mediaUid + "_v1"));
    }

    @Test
    void claimLostToRetryCannotReplaceItsPublishedChunks() {
        RegisteredUser user = registerUser("索引租约接管用户");
        String mediaUid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "租约接管.mp4");
        long mediaId = StudyTestFixtures.mediaInternalId(jdbcTemplate, mediaUid);
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaUid, 90_000L);
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), mediaId, 90_000L, List.of(
                new TranscriptSegment(0, 0L, 45_000L, "租约接管保留新分块。")));

        var queued = indexRepository.insertQueuedJob(user.userId(), mediaId, mediaUid, "test", 1024);
        var stale = indexRepository.claimByUid(queued.indexJobUid(), null).orElseThrow();
        jdbcTemplate.update(
                "UPDATE study_media_index SET lease_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE id = ?",
                stale.id());
        indexWorker.runJob(queued.indexJobUid(), null);

        var active = indexRepository.findActiveIndex(mediaId).orElseThrow();
        assertTrue(active.chunkCount() > 0);
        assertFalse(indexRepository.replaceChunks(stale, List.of()));
        assertEquals(active.chunkCount(), jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM study_index_chunk WHERE media_index_id = ?", Integer.class, active.id()));
        assertEquals(active.chunkCount(), vectorStore.countByMediaVer(user.userId(), mediaUid + "_v1"));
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
        StudyTestFixtures.updateMediaDuration(jdbcTemplate, mediaCoarse, 60_000L);

        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), m1, 120_000L, List.of(
                new TranscriptSegment(0, 0L, 30_000L, "单向链表的节点包含数据域与后继指针。"),
                new TranscriptSegment(1, 30_000L, 60_000L, "头插法插入节点的时间复杂度是O(1)。"),
                new TranscriptSegment(2, 60_000L, 95_000L, "双向链表支持前后双向遍历与删除。"),
                new TranscriptSegment(3, 95_000L, 120_000L, "循环链表将尾节点指向头节点。")));
        StudyTestFixtures.seedReadyTranscript(jdbcTemplate, user.userId(), m3, 60_000L, List.of(
                new TranscriptSegment(0, 0L, 60_000L, "这是没有句级时间戳的整段课程转写。")));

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
        String legacyChunk = jdbcTemplate.queryForObject(
                "SELECT chunk_uid FROM study_index_chunk WHERE media_id = ?", String.class, m3);
        long workspaceRowId = jdbcTemplate.queryForObject(
                "SELECT id FROM study_workspace WHERE workspace_uid = ?", Long.class, workspaceId);
        jdbcTemplate.update("UPDATE study_index_chunk SET granularity = 'SEGMENT' WHERE chunk_uid = ?", legacyChunk);
        assertEquals("COARSE", indexRepository.findVerifiedChunkByUid(user.userId(), workspaceRowId, legacyChunk)
                .orElseThrow().granularity());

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
