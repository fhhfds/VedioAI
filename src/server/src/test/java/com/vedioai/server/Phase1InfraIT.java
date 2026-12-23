package com.vedioai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import com.vedioai.server.artifact.repository.ArtifactRepository;
import com.vedioai.server.artifact.repository.ArtifactRepository.CleanupJob;
import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.media.service.MediaDeleteService;
import com.vedioai.server.media.service.MediaTranscriptService;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.repository.TtsCacheRepository.TtsCacheEntry;

import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.delivery-mode=local-catcher",
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.analysis.asr-model=test-asr",
                "vedioai.media.storage-type=local",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.highlight.worker-enabled=false",
                "vedioai.highlight.candidate-worker-enabled=false",
                "vedioai.narration.worker-enabled=false",
                "vedioai.artifact.cleanup-enabled=false",
                "vedioai.publish.worker-enabled=false"
        })
class Phase1InfraIT extends IdentityIntegrationTestBase {

    @Autowired
    private MediaTranscriptRepository transcriptRepository;

    @Autowired
    private MediaTranscriptService transcriptService;

    @Autowired
    private MediaDeleteService mediaDeleteService;

    @Autowired
    private TtsCacheRepository ttsCacheRepository;

    @Autowired
    private ArtifactRepository artifactRepository;

    @Autowired
    private ArtifactService artifactService;

    @Autowired
    @Qualifier(ExecutorConfig.FAST_TASK_SCHEDULER)
    private ThreadPoolTaskScheduler fastTaskScheduler;

    @Autowired
    @Qualifier(ExecutorConfig.FFMPEG_EXECUTOR)
    private Executor ffmpegExecutor;

    @Autowired
    private MeterRegistry meterRegistry;

    @Value("${vedioai.media.storage-root}")
    private String storageRoot;

    @Test
    void transcriptPersistenceReuseAndMetricsWorkAgainstMysql() {
        RegisteredUser owner = registerUser("字幕复用用户");
        long mediaId = insertReadyMedia(owner.userId());

        Optional<Long> token = transcriptRepository.tryClaimRunning(
                mediaId, owner.userId(), "test-asr", 12_000L);
        assertTrue(token.isPresent());
        List<TranscriptSegment> segments = List.of(
                new TranscriptSegment(0, 0L, 4500L, "高等数学极限定义"),
                new TranscriptSegment(1, 4500L, 12000L, "洛必达法则适用条件"));
        assertTrue(transcriptRepository.saveReady(
                mediaId,
                owner.userId(),
                "test-asr",
                "zh",
                "高等数学极限定义\n洛必达法则适用条件",
                12_000L,
                segments,
                token.get()));

        double hitsBefore = meterRegistry.counter("vedioai.asr.cache", "result", "hit").count();
        Optional<MediaTranscript> reused = transcriptService.getOrTranscribe(
                owner.userId(), mediaId, "uploads/ignored", 12_000L);
        assertTrue(reused.isPresent());
        assertEquals(2, reused.get().segments().size());
        assertEquals("zh", reused.get().language());
        assertEquals(4500L, reused.get().segments().get(0).endMs());
        assertEquals(
                hitsBefore + 1.0,
                meterRegistry.counter("vedioai.asr.cache", "result", "hit").count());

        Optional<String> readyText = transcriptService.findReadyText(owner.userId(), mediaId);
        assertTrue(readyText.isPresent());
        assertTrue(readyText.get().contains("洛必达法则"));
    }

    @Test
    void transcriptFenceRejectsStaleExecutionAndMediaDeleteRemovesTranscript() {
        RegisteredUser owner = registerUser("字幕栅栏用户");
        long mediaId = insertReadyMedia(owner.userId());

        Optional<Long> firstClaim = transcriptRepository.tryClaimRunning(
                mediaId, owner.userId(), "test-asr", 12_000L);
        assertTrue(firstClaim.isPresent());
        long firstToken = firstClaim.get();

        // Simulate an expired RUNNING claim reclaimed by a second worker.
        jdbcTemplate.update(
                "UPDATE media_transcript SET updated_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 20 MINUTE) WHERE media_id = ?",
                mediaId);
        Optional<Long> secondClaim = transcriptRepository.tryClaimRunning(
                mediaId, owner.userId(), "test-asr", 12_000L);
        assertTrue(secondClaim.isPresent());
        assertTrue(secondClaim.get() > firstToken);

        List<TranscriptSegment> segments = List.of(
                new TranscriptSegment(0, 0L, 12000L, "新执行字幕"));
        assertFalse(transcriptRepository.saveReady(
                mediaId, owner.userId(), "test-asr", "zh", "新执行字幕",
                12_000L, segments, firstToken));
        assertFalse(transcriptRepository.markFailed(
                mediaId, owner.userId(), firstToken, "stale"));
        assertFalse(transcriptRepository.releaseEmptyClaim(
                mediaId, owner.userId(), firstToken));
        assertTrue(transcriptRepository.saveReady(
                mediaId, owner.userId(), "test-asr", "zh", "新执行字幕",
                12_000L, segments, secondClaim.get()));

        String mediaUid = jdbcTemplate.queryForObject(
                "SELECT media_uid FROM media WHERE id = ?", String.class, mediaId);
        mediaDeleteService.delete(owner.userId(), mediaUid, 2L);

        assertTrue(transcriptRepository.findReady(owner.userId(), mediaId).isEmpty());
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_transcript WHERE media_id = ?", Long.class, mediaId));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_transcript_segment WHERE media_id = ?",
                Long.class, mediaId));
    }

    @Test
    void ttsCacheRepositoryHandlesInsertIgnoreAndHitCounting() {
        String hash = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        ttsCacheRepository.insertIgnore(
                hash, "CosyVoice2", "alex", 1.05, "cache/tts/" + hash + ".mp3", 4096L, 1500L);
        // Duplicate insert must be ignored safely.
        ttsCacheRepository.insertIgnore(
                hash, "CosyVoice2", "alex", 1.05, "cache/tts/" + hash + ".mp3", 4096L, 1500L);

        ttsCacheRepository.recordHit(hash);
        ttsCacheRepository.recordHit(hash);

        Optional<TtsCacheEntry> loaded = ttsCacheRepository.findByHash(hash);
        assertTrue(loaded.isPresent());
        assertEquals(4096L, loaded.get().sizeBytes());
        assertEquals(2L, loaded.get().hitCount());
    }

    @Test
    void artifactCleanupFenceTokenRejectsStaleWorkerUpdates() throws Exception {
        RegisteredUser owner = registerUser("栅栏令牌用户");
        long mediaId = insertReadyMedia(owner.userId());

        String objectKey = "tests/fence-" + UUID.randomUUID() + ".zip";
        Path file = Path.of(storageRoot).resolve(objectKey).toAbsolutePath().normalize();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "artifact-data");

        String sourceUid = "fence_" + UUID.randomUUID();
        artifactService.register(
                owner.userId(),
                mediaId,
                "SUBTITLE",
                "TEST",
                sourceUid,
                objectKey,
                "application/zip",
                "fence.zip",
                Files.size(file));

        Long artifactId = jdbcTemplate.queryForObject(
                "SELECT id FROM artifact WHERE source_uid = ?", Long.class, sourceUid);
        assertNotNull(artifactId);

        jdbcTemplate.update(
                """
                UPDATE artifact
                SET retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    cleanup_state = 'NONE', cleanup_next_run_at = NULL
                WHERE id <> ?
                """,
                artifactId);
        jdbcTemplate.update(
                """
                UPDATE artifact
                SET status = 'DELETED', cleanup_state = 'QUEUED',
                    cleanup_next_run_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE)
                WHERE id = ?
                """,
                artifactId);

        CleanupJob firstClaim = artifactRepository.claimNext().orElseThrow();
        assertEquals(artifactId, firstClaim.id());
        assertEquals(1L, firstClaim.fenceToken());

        // Simulate expired lease reclaimed by a second worker.
        jdbcTemplate.update(
                "UPDATE artifact SET cleanup_lease_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE) WHERE id = ?",
                artifactId);
        CleanupJob secondClaim = artifactRepository.claimNext().orElseThrow();
        assertEquals(artifactId, secondClaim.id());
        assertEquals(2L, secondClaim.fenceToken());

        // Stale first worker with fenceToken=1 must be rejected.
        assertFalse(artifactRepository.markCleanupDone(firstClaim.id(), firstClaim.fenceToken()));
        assertFalse(artifactRepository.markCleanupFailed(
                firstClaim.id(), firstClaim.fenceToken(), "stale", firstClaim.attemptNo()));

        // Active second worker with fenceToken=2 succeeds.
        assertTrue(artifactRepository.markCleanupDone(secondClaim.id(), secondClaim.fenceToken()));
        Files.deleteIfExists(file);
    }

    @Test
    void fastSchedulerIsIsolatedFromSaturatedFfmpegExecutorInSpringContext() throws Exception {
        CountDownLatch busy = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            ffmpegExecutor.execute(() -> {
                busy.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertTrue(busy.await(3, TimeUnit.SECONDS));

        CountDownLatch fastDone = new CountDownLatch(1);
        fastTaskScheduler.schedule(fastDone::countDown, Instant.now());
        assertTrue(fastDone.await(2, TimeUnit.SECONDS));
        release.countDown();
    }

    private long insertReadyMedia(String ownerId) {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) "
                        + "ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);

        String uploadUid = "upl_p1_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES (?, ?, 'p1.mp4', 'video/mp4', 100, 100, 1,
                            'media-policy-v1', JSON_OBJECT('fixture', true), 'COMPLETED',
                            DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            return statement;
        }, uploadKey);
        long uploadId = uploadKey.getKey().longValue();

        KeyHolder assetKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO file_asset
                        (owner_id, upload_session_id, asset_kind, storage_profile,
                         object_key, expected_size_bytes, actual_size_bytes, sha256,
                         status, write_token, version, stored_at)
                    VALUES (?, ?, 'ORIGINAL', 'local', ?, 100, 100,
                            UNHEX(REPEAT('00', 32)), 'REFERENCED', 'fixture', 1,
                            UTC_TIMESTAMP(3))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, ownerId);
            statement.setLong(2, uploadId);
            statement.setString(3, "uploads/" + uploadUid + "/original");
            return statement;
        }, assetKey);
        long assetId = assetKey.getKey().longValue();

        String mediaUid = "med_p1_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder mediaKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO media
                        (media_uid, owner_id, source_upload_session_id, file_asset_id,
                         display_name, original_name, size_bytes, duration_ms,
                         container_format, video_codec, audio_codec, width, height,
                         status, version)
                    VALUES (?, ?, ?, ?, 'p1.mp4', 'p1.mp4', 100, 12000,
                            'mp4', 'h264', 'aac', 640, 360, 'READY', 2)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, mediaUid);
            statement.setString(2, ownerId);
            statement.setLong(3, uploadId);
            statement.setLong(4, assetId);
            return statement;
        }, mediaKey);
        return mediaKey.getKey().longValue();
    }
}
