package com.vedioai.server.media.worker;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.repository.MediaCleanupRepository;
import com.vedioai.server.media.repository.MediaCleanupRepository.CleanupJob;
import com.vedioai.server.media.storage.FileStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MediaCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(MediaCleanupWorker.class);

    private final MediaCleanupRepository cleanupRepository;
    private final FileStore fileStore;
    private final MediaProperties properties;
    private final WorkerRunner workerRunner;

    public MediaCleanupWorker(
            MediaCleanupRepository cleanupRepository,
            FileStore fileStore,
            MediaProperties properties,
            WorkerRunner workerRunner) {

        this.cleanupRepository = cleanupRepository;
        this.fileStore = fileStore;
        this.properties = properties;
        this.workerRunner = workerRunner;
    }

    @Scheduled(
            scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.media.cleanup-interval-ms:5000}",
            initialDelayString = "5000")
    public void scheduledRun() {
        workerRunner.run("media-cleanup", properties.isCleanupEnabled(), this::runOnce);
    }

    public boolean runOnce() {
        CleanupJob job = cleanupRepository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }

        if ("DELETED".equals(job.assetStatus())) {
            cleanupRepository.complete(job);
            return true;
        }
        if (cleanupRepository.isReferenced(job.fileAssetId())) {
            cleanupRepository.release(job, "REFERENCED");
            return true;
        }
        if (!fileStore.delete(job.objectKey())) {
            cleanupRepository.release(job, "STORAGE_UNAVAILABLE");
            log.warn("media_cleanup_failed cleanupId={} assetId={}", job.id(), job.fileAssetId());
            return false;
        }

        cleanupRepository.complete(job);
        log.info("media_cleanup_succeeded cleanupId={} assetId={}",
                job.id(), job.fileAssetId());
        return true;
    }
}