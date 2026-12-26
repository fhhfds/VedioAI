package com.vedioai.server.media.worker;

import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executor;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.common.mq.RetryableJobException;
import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.domain.MediaIngestJob;
import com.vedioai.server.media.domain.MediaProbeResult;
import com.vedioai.server.media.domain.UploadPartAsset;
import com.vedioai.server.media.exception.MediaProbeException;
import com.vedioai.server.media.repository.MediaIngestRepository;
import com.vedioai.server.media.repository.UploadRepository;
import com.vedioai.server.media.service.MediaProbeService;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.study.service.StudyIndexService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MediaIngestWorker {

    private static final Logger log = LoggerFactory.getLogger(MediaIngestWorker.class);

    private final MediaIngestRepository mediaIngestRepository;
    private final UploadRepository uploadRepository;
    private final MediaProbeService mediaProbeService;
    private final FileStore fileStore;
    private final MediaProperties properties;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor ffmpegExecutor;
    private final LogicalCache logicalCache;
    private final StudyIndexService studyIndexService;

    @Value("${vedioai.mq.enabled:false}")
    private boolean mqEnabled;

    public MediaIngestWorker(
            MediaIngestRepository mediaIngestRepository,
            UploadRepository uploadRepository,
            MediaProbeService mediaProbeService,
            FileStore fileStore,
            MediaProperties properties,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.FFMPEG_EXECUTOR) Executor ffmpegExecutor,
            LogicalCache logicalCache,
            StudyIndexService studyIndexService) {

        this.mediaIngestRepository = mediaIngestRepository;
        this.uploadRepository = uploadRepository;
        this.mediaProbeService = mediaProbeService;
        this.fileStore = fileStore;
        this.properties = properties;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.ffmpegExecutor = ffmpegExecutor;
        this.logicalCache = logicalCache;
        this.studyIndexService = studyIndexService;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.media.worker-interval-ms:2000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "media-ingest",
                properties.isWorkerEnabled() && !mqEnabled,
                ffmpegExecutor,
                this::runOnce);
    }

    public boolean runOnce() {
        MediaIngestJob job = mediaIngestRepository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }
        return process(job, false);
    }

    public void runJob(String jobUid, String eventUid) {
        MediaIngestJob job = mediaIngestRepository.claimByUid(jobUid, eventUid).orElse(null);
        if (job == null) {
            return;
        }
        process(job, true);
    }

    private boolean process(MediaIngestJob job, boolean mqMode) {
        workerRunner.recordQueueWait("media-ingest", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "media-ingest:" + job.id(),
                () -> mediaIngestRepository.renewLease(job.id(), job.fenceToken(), 300))) {
            Long assetId = null;
            try {
                List<UploadPartAsset> parts = uploadRepository.partAssets(job.uploadSessionId());
                long bytes = 0;
                for (UploadPartAsset part : parts) {
                    bytes += part.sizeBytes();
                }
                if (parts.size() != job.totalParts() || bytes != job.expectedSizeBytes()) {
                    mediaIngestRepository.fail(
                            job, "UPLOAD_INCOMPLETE", "上传分片不完整", null);
                    return true;
                }

                List<String> keys = parts.stream().map(UploadPartAsset::objectKey).toList();
                List<String> partSha256s = parts.stream().map(UploadPartAsset::sha256).toList();
                FileStore.StoredObject original = fileStore.storeOriginal(
                        job.uploadUid(), keys, partSha256s, job.expectedSizeBytes());
                assetId = mediaIngestRepository.insertOriginalAsset(
                        job,
                        fileStore.storageProfile(),
                        original.objectKey(),
                        original.sizeBytes(),
                        HexFormat.of().parseHex(original.sha256()));

                MediaProbeResult probe = mediaProbeService.probe(
                        fileStore.readableSource(original.objectKey()));
                if (!mediaIngestRepository.complete(job, assetId, probe)) {
                    mediaIngestRepository.orphanAsset(assetId);
                    fileStore.delete(original.objectKey());
                } else {
                    try {
                        studyIndexService.onMediaReady(job.ownerId(), job.mediaId(), job.mediaUid());
                    } catch (RuntimeException indexError) {
                        log.warn("media_ingest_study_index_enqueue_failed mediaId={} type={}",
                                job.mediaUid(), indexError.getClass().getSimpleName());
                    }
                }
                evictMedia(job);
                return true;
            } catch (MediaProbeException exception) {
                mediaIngestRepository.fail(
                        job, exception.getCode(), exception.getMessage(), assetId);
                evictMedia(job);
                log.warn("media_ingest_failed jobId={} code={}", job.jobUid(), exception.getCode());
                return true;
            } catch (IOException exception) {
                if (mqMode) {
                    throw new RetryableJobException("媒体入库暂时失败", exception, job.fenceToken());
                }
                mediaIngestRepository.release(job);
                log.warn("media_ingest_released jobId={} type={}",
                        job.jobUid(), exception.getClass().getSimpleName());
                return false;
            } catch (RuntimeException exception) {
                mediaIngestRepository.fail(
                        job, "INGEST_FAILED", "视频处理失败", assetId);
                evictMedia(job);
                log.warn("media_ingest_failed jobId={} type={}",
                        job.jobUid(), exception.getClass().getSimpleName());
                return true;
            }
        }
    }

    private void evictMedia(MediaIngestJob job) {
        logicalCache.evict(CacheKeys.mediaDetail(job.ownerId(), job.mediaUid()));
    }
}