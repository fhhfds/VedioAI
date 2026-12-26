package com.vedioai.server.narration.worker;

import com.vedioai.server.common.http.ModelRateLimitException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.mq.RetryableJobException;
import com.vedioai.server.media.service.MediaTranscriptService;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.domain.NarrationScriptInput;
import com.vedioai.server.narration.domain.NarrationSegment;
import com.vedioai.server.narration.generator.NarrationScriptGenerator;
import com.vedioai.server.narration.repository.NarrationRepository;
import com.vedioai.server.narration.repository.NarrationRepository.AnalysisContext;
import com.vedioai.server.narration.repository.NarrationRepository.ProjectJob;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class NarrationScriptWorker {

    private static final Logger log = LoggerFactory.getLogger(NarrationScriptWorker.class);

    private final NarrationRepository repository;
    private final NarrationScriptGenerator generator;
    private final NarrationProperties properties;
    private final MediaTranscriptService transcriptService;
    private final boolean workerEnabled;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor aiIoExecutor;

    @Value("${vedioai.mq.enabled:false}")
    private boolean mqEnabled;

    public NarrationScriptWorker(
            NarrationRepository repository,
            NarrationScriptGenerator generator,
            NarrationProperties properties,
            MediaTranscriptService transcriptService,
            @Value("${vedioai.narration.worker-enabled:true}") boolean workerEnabled,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor) {

        this.repository = repository;
        this.generator = generator;
        this.properties = properties;
        this.transcriptService = transcriptService;
        this.workerEnabled = workerEnabled;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.aiIoExecutor = aiIoExecutor;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.narration.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "narration-script", workerEnabled && !mqEnabled, aiIoExecutor, this::runOnce);
    }

    public boolean runOnce() {
        ProjectJob job = repository.claimProject().orElse(null);
        if (job == null) {
            return false;
        }
        return process(job, false);
    }

    public void runJob(String projectUid, String eventUid) {
        ProjectJob job = repository.claimProjectByUid(projectUid, eventUid).orElse(null);
        if (job == null) {
            return;
        }
        process(job, true);
    }

    private boolean process(ProjectJob job, boolean mqMode) {
        workerRunner.recordQueueWait("narration-script", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "narration-script:" + job.id(),
                () -> repository.renewProjectLease(job.id(), job.fenceToken(), 900))) {
            AnalysisContext context = resolveContext(job.ownerId(), job.mediaId());
            List<NarrationSegment> generated;
            try {
                generated = generator.generate(new NarrationScriptInput(
                        job.displayName(),
                        job.durationMs(),
                        context.transcript(),
                        context.summary()));
            } catch (RuntimeException exception) {
                if (mqMode && ModelRateLimitException.isRateLimit(exception)) {
                    throw new RetryableJobException("解说脚本 AI 调用暂时失败", exception, job.fenceToken());
                }
                throw exception;
            }
            List<NarrationSegment> normalized = normalize(generated, job.durationMs());
            if (normalized.isEmpty()) {
                throw new IllegalStateException("脚本没有有效分段");
            }
            repository.completeScript(
                    job, normalized, generator.source(), generator.note());
            log.info("narration_script_generated projectId={} segments={} source={}",
                    job.projectUid(), normalized.size(), generator.source());
            return true;
        } catch (RetryableJobException exception) {
            throw exception;
        } catch (Exception exception) {
            repository.failScript(job, failureMessage(exception));
            log.warn("narration_script_failed projectId={} type={}",
                    job.projectUid(), exception.getClass().getSimpleName());
            return true;
        }
    }

    private AnalysisContext resolveContext(String ownerId, long mediaId) {
        Optional<String> transcript = transcriptService.findReadyText(ownerId, mediaId);
        Optional<AnalysisContext> latestAnalysis = repository.latestAnalysis(ownerId, mediaId);
        if (transcript.isPresent()) {
            String summary = latestAnalysis.map(AnalysisContext::summary).orElse(null);
            return new AnalysisContext(transcript.get(), summary);
        }
        return latestAnalysis.orElseThrow(() -> new IllegalStateException(
                "没有可用的字幕，请先完成视频分析"));
    }

    private List<NarrationSegment> normalize(List<NarrationSegment> generated, long durationMs) {
        List<NarrationSegment> segments = new ArrayList<>();
        for (NarrationSegment item : generated) {
            String text = item.text() == null ? "" : item.text().trim();
            if (text.isEmpty()) {
                continue;
            }
            if (text.length() > 1000) {
                text = text.substring(0, 1000);
            }
            long start = Math.max(0, item.startMs());
            long end = item.endMs();
            if (durationMs > 0) {
                start = Math.min(start, durationMs - 1);
                end = Math.min(end, durationMs);
            }
            if (end <= start) {
                continue;
            }
            segments.add(new NarrationSegment(
                    "nseg_" + UUID.randomUUID().toString().replace("-", ""),
                    start,
                    end,
                    text));
            if (segments.size() >= properties.getMaxSegments()) {
                break;
            }
        }
        segments.sort(Comparator.comparingLong(NarrationSegment::startMs));
        return segments;
    }

    private static String failureMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return "脚本生成失败";
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }
}