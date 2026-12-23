package com.vedioai.server.narration.worker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.repository.TtsCacheRepository.TtsCacheEntry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class TtsCacheCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(TtsCacheCleanupWorker.class);
    private static final int BATCH_LIMIT = 100;

    private final TtsCacheRepository repository;
    private final FileStore fileStore;
    private final NarrationProperties properties;
    private final WorkerRunner workerRunner;

    public TtsCacheCleanupWorker(
            TtsCacheRepository repository,
            FileStore fileStore,
            NarrationProperties properties,
            WorkerRunner workerRunner) {

        this.repository = repository;
        this.fileStore = fileStore;
        this.properties = properties;
        this.workerRunner = workerRunner;
    }

    @Scheduled(
            scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.narration.tts-cache-cleanup-interval-ms:600000}",
            initialDelayString = "60000")
    public void scheduledRun() {
        workerRunner.run(
                "tts-cache-cleanup",
                properties.isWorkerEnabled() && properties.isTtsCacheEnabled(),
                this::runOnce);
    }

    public boolean runOnce() {
        Map<String, TtsCacheEntry> candidates = new LinkedHashMap<>();
        for (TtsCacheEntry entry : repository.findOlderThan(
                properties.getTtsCacheTtl().toSeconds(), BATCH_LIMIT)) {
            candidates.put(entry.contentSha256(), entry);
        }
        long total = repository.countEntries();
        if (total > properties.getTtsCacheMaxEntries()) {
            int overflow = (int) Math.min(BATCH_LIMIT, total - properties.getTtsCacheMaxEntries());
            for (TtsCacheEntry entry : repository.findOldest(overflow)) {
                candidates.putIfAbsent(entry.contentSha256(), entry);
            }
        }

        int deleted = 0;
        for (TtsCacheEntry entry : new ArrayList<>(candidates.values())) {
            if (!fileStore.delete(entry.objectKey())) {
                log.warn("tts_cache_object_delete_failed key={} objectKey={}",
                        entry.contentSha256(), entry.objectKey());
                continue;
            }
            repository.deleteByHashAndObjectKey(entry.contentSha256(), entry.objectKey());
            deleted++;
        }
        if (deleted > 0) {
            log.info("tts_cache_cleaned deleted={}", deleted);
        }
        return deleted > 0;
    }
}
