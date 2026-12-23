package com.vedioai.server.artifact.worker;

import com.vedioai.server.artifact.config.ArtifactProperties;
import com.vedioai.server.artifact.repository.ArtifactRepository;
import com.vedioai.server.artifact.repository.ArtifactRepository.CleanupJob;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.media.storage.FileStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ArtifactCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(ArtifactCleanupWorker.class);

    private final ArtifactRepository repository;
    private final FileStore fileStore;
    private final ArtifactProperties properties;
    private final WorkerRunner workerRunner;

    public ArtifactCleanupWorker(
            ArtifactRepository repository,
            FileStore fileStore,
            ArtifactProperties properties,
            WorkerRunner workerRunner) {

        this.repository = repository;
        this.fileStore = fileStore;
        this.properties = properties;
        this.workerRunner = workerRunner;
    }

    @Scheduled(
            scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.artifact.cleanup-interval-ms:60000}",
            initialDelayString = "10000")
    public void scheduledRun() {
        workerRunner.run("artifact-cleanup", properties.isCleanupEnabled(), this::runOnce);
    }

    public boolean runOnce() {
        CleanupJob job = repository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }

        if (fileStore.delete(job.objectKey())) {
            boolean updated = repository.markCleanupDone(job.id(), job.fenceToken());
            if (!updated) {
                log.warn("artifact_cleanup_fence_lost artifactId={} fenceToken={}",
                        job.artifactUid(), job.fenceToken());
                return true;
            }
            log.info("artifact_cleanup_succeeded artifactId={}", job.artifactUid());
            return true;
        }

        boolean updated = repository.markCleanupFailed(
                job.id(), job.fenceToken(), "对象删除失败", job.attemptNo());
        log.warn("artifact_cleanup_failed artifactId={} attempts={} updated={}",
                job.artifactUid(), job.attemptNo(), updated);
        return true;
    }
}