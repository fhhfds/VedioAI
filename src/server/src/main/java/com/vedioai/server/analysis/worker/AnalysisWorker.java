package com.vedioai.server.analysis.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.domain.AnalysisInput;
import com.vedioai.server.analysis.domain.AnalysisProvider;
import com.vedioai.server.analysis.domain.AnalysisReport;
import com.vedioai.server.analysis.provider.AnalysisProviderException;
import com.vedioai.server.analysis.repository.AnalysisRepository;
import com.vedioai.server.analysis.repository.AnalysisRepository.AnalysisJob;
import com.vedioai.server.analysis.service.AudioTranscriptionService;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AnalysisWorker {

    private static final Logger log = LoggerFactory.getLogger(AnalysisWorker.class);

    private final AnalysisRepository repository;
    private final AnalysisProvider provider;
    private final AnalysisProperties properties;
    private final ObjectMapper objectMapper;
    private final AudioTranscriptionService transcriptionService;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;

    public AnalysisWorker(
            AnalysisRepository repository,
            AnalysisProvider provider,
            AnalysisProperties properties,
            ObjectMapper objectMapper,
            AudioTranscriptionService transcriptionService,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer) {

        this.repository = repository;
        this.provider = provider;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transcriptionService = transcriptionService;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
    }

    @Scheduled(
            fixedDelayString = "${vedioai.analysis.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.run("analysis", properties.isWorkerEnabled(), this::runOnce);
    }

    public boolean runOnce() {
        AnalysisJob job = repository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }
        workerRunner.recordQueueWait("analysis", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "analysis:" + job.id(),
                () -> repository.renewLease(job.id(), job.fenceToken(), 600))) {
            if (!"READY".equals(job.mediaStatus()) || job.objectKey() == null) {
                repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                return true;
            }

            try {
                String transcript = transcriptionService.transcribe(job.objectKey());
                log.info("analysis_transcript runId={} chars={}",
                        job.runUid(), transcript == null ? 0 : transcript.length());
                repository.updateStage(job, "ANALYZING");
                AnalysisReport report = provider.analyze(new AnalysisInput(
                        job.displayName(),
                        job.durationMs(),
                        job.width(),
                        job.height(),
                        job.goal(),
                        job.model(),
                        transcript));
                repository.complete(job, transcript, objectMapper.writeValueAsString(report));
                return true;
            } catch (AnalysisProviderException exception) {
                repository.fail(job, "AI_PROVIDER_ERROR", exception.getMessage());
                log.warn("analysis_provider_failed runId={}", job.runUid());
                return true;
            } catch (Exception exception) {
                repository.fail(job, "ANALYSIS_FAILED", "视频分析失败");
                log.warn("analysis_failed runId={} type={}",
                        job.runUid(), exception.getClass().getSimpleName());
                return true;
            }
        }
    }
}