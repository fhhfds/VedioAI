package com.vedioai.server.analysis.worker;

import com.vedioai.server.common.http.ModelRateLimitException;

import java.util.concurrent.Executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.domain.AnalysisInput;
import com.vedioai.server.analysis.domain.AnalysisProvider;
import com.vedioai.server.analysis.domain.AnalysisReport;
import com.vedioai.server.analysis.provider.AnalysisProviderException;
import com.vedioai.server.analysis.repository.AnalysisRepository;
import com.vedioai.server.analysis.repository.AnalysisRepository.AnalysisJob;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.common.mq.RetryableJobException;
import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.service.LongTranscriptService;
import com.vedioai.server.media.service.LongTranscriptService.Dependent;
import com.vedioai.server.media.service.MediaTranscriptService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AnalysisWorker {

    private static final Logger log = LoggerFactory.getLogger(AnalysisWorker.class);

    private final AnalysisRepository repository;
    private final AnalysisProvider provider;
    private final AnalysisProperties properties;
    private final ObjectMapper objectMapper;
    private final MediaTranscriptService transcriptService;
    private final LongTranscriptService longTranscripts;
    private final AsrTranscriptionPort asrPort;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor aiIoExecutor;
    private final LogicalCache logicalCache;

    @Value("${vedioai.mq.enabled:false}")
    private boolean mqEnabled;

    public AnalysisWorker(
            AnalysisRepository repository,
            AnalysisProvider provider,
            AnalysisProperties properties,
            ObjectMapper objectMapper,
            MediaTranscriptService transcriptService,
            LongTranscriptService longTranscripts,
            AsrTranscriptionPort asrPort,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor,
            LogicalCache logicalCache) {

        this.repository = repository;
        this.provider = provider;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transcriptService = transcriptService;
        this.longTranscripts = longTranscripts;
        this.asrPort = asrPort;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.aiIoExecutor = aiIoExecutor;
        this.logicalCache = logicalCache;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.analysis.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "analysis",
                properties.isWorkerEnabled() && !mqEnabled,
                aiIoExecutor,
                this::runOnce);
    }

    public boolean runOnce() {
        AnalysisJob job = repository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }
        return process(job, false);
    }

    public void runJob(String runUid, String eventUid) {
        AnalysisJob job = repository.claimByUid(runUid, eventUid).orElse(null);
        if (job == null) {
            return;
        }
        process(job, true);
    }

    private boolean process(AnalysisJob job, boolean mqMode) {
        workerRunner.recordQueueWait("analysis", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "analysis:" + job.id(),
                () -> repository.renewLease(job.id(), job.fenceToken(), 600))) {
            if (!"READY".equals(job.mediaStatus()) || job.objectKey() == null) {
                repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                evictAnalysis(job);
                return true;
            }

            try {
                String transcript;
                if (asrPort.isEnabled() && LongTranscriptService.requiresSegments(job.durationMs())) {
                    var ready = transcriptService.findReady(job.ownerId(), job.mediaId());
                    if (ready.isEmpty()) {
                        longTranscripts.await(job.ownerId(), job.mediaId(), job.durationMs(), asrPort.providerName(), asrPort.modelName(),
                                Dependent.ANALYSIS, job.id(), job.fenceToken());
                        evictAnalysis(job);
                        return true;
                    }
                    transcript = ready.get().fullText();
                } else {
                    transcript = transcriptService.getOrTranscribe(
                                job.ownerId(),
                                job.mediaId(),
                                job.objectKey(),
                                job.durationMs())
                        .map(MediaTranscript::fullText)
                        .orElse(null);
                }
                log.info("analysis_transcript runId={} chars={}",
                        job.runUid(), transcript == null ? 0 : transcript.length());
                if (!repository.isMediaReady(job.ownerId(), job.mediaId())) {
                    repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                    evictAnalysis(job);
                    log.info("analysis_media_not_ready runId={}", job.runUid());
                    return true;
                }
                repository.updateStage(job, "ANALYZING");
                evictAnalysis(job);
                AnalysisReport report = provider.analyze(new AnalysisInput(
                        job.displayName(),
                        job.durationMs(),
                        job.width(),
                        job.height(),
                        job.goal(),
                        job.model(),
                        transcript));
                if (!repository.complete(job, transcript, objectMapper.writeValueAsString(report))) {
                    repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                    evictAnalysis(job);
                    log.warn("analysis_complete_rejected runId={}", job.runUid());
                    return true;
                }
                evictAnalysis(job);
                return true;
            } catch (MediaTranscriptService.TranscriptInProgressException exception) {
                if (mqMode) {
                    evictAnalysis(job);
                    throw new RetryableJobException("字幕正在生成", exception, job.fenceToken());
                }
                boolean released = repository.release(job);
                evictAnalysis(job);
                log.info("analysis_released_transcript_busy runId={} released={}",
                        job.runUid(), released);
                return true;
            } catch (MediaTranscriptService.MediaNotReadyException exception) {
                repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                evictAnalysis(job);
                log.info("analysis_media_not_ready runId={}", job.runUid());
                return true;
            } catch (AnalysisProviderException | ModelRateLimitException exception) {
                if (mqMode && ModelRateLimitException.isRateLimit(exception)) {
                    evictAnalysis(job);
                    throw new RetryableJobException("AI 服务暂时不可用", exception, job.fenceToken());
                }
                repository.fail(job, "AI_PROVIDER_ERROR", exception.getMessage());
                evictAnalysis(job);
                log.warn("analysis_provider_failed runId={}", job.runUid());
                return true;
            } catch (RetryableJobException exception) {
                throw exception;
            } catch (Exception exception) {
                repository.fail(job, "ANALYSIS_FAILED", "视频分析失败");
                evictAnalysis(job);
                log.warn("analysis_failed runId={} type={}",
                        job.runUid(), exception.getClass().getSimpleName());
                return true;
            }
        }
    }

    private void evictAnalysis(AnalysisJob job) {
        logicalCache.evict(CacheKeys.analysisRun(job.ownerId(), job.runUid()));
    }
}
