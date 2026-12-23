package com.vedioai.server.highlight.worker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.highlight.domain.HighlightCandidate;
import com.vedioai.server.highlight.domain.HighlightCandidateInput;
import com.vedioai.server.highlight.generator.HighlightCandidateGenerator;
import com.vedioai.server.highlight.repository.HighlightRepository;
import com.vedioai.server.highlight.repository.HighlightRepository.AnalysisContext;
import com.vedioai.server.highlight.repository.HighlightRepository.CandidateJob;
import com.vedioai.server.media.service.MediaTranscriptService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HighlightCandidateWorker {

    private static final Logger log = LoggerFactory.getLogger(HighlightCandidateWorker.class);
    private static final long MAX_CLIP_MS = 600_000;

    private final HighlightRepository repository;
    private final HighlightCandidateGenerator generator;
    private final ObjectMapper objectMapper;
    private final MediaTranscriptService transcriptService;
    private final boolean workerEnabled;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor aiIoExecutor;

    public HighlightCandidateWorker(
            HighlightRepository repository,
            HighlightCandidateGenerator generator,
            ObjectMapper objectMapper,
            MediaTranscriptService transcriptService,
            @Value("${vedioai.highlight.candidate-worker-enabled:true}")
            boolean workerEnabled,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor) {

        this.repository = repository;
        this.generator = generator;
        this.objectMapper = objectMapper;
        this.transcriptService = transcriptService;
        this.workerEnabled = workerEnabled;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.aiIoExecutor = aiIoExecutor;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.highlight.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "highlight-candidate", workerEnabled, aiIoExecutor, this::runOnce);
    }

    public boolean runOnce() {
        CandidateJob job = repository.claimCandidateJob().orElse(null);
        if (job == null) {
            return false;
        }
        workerRunner.recordQueueWait("highlight-candidate", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "highlight-candidate:" + job.id(),
                () -> repository.renewCandidateLease(job.id(), job.fenceToken(), 600))) {
            AnalysisContext context = resolveContext(job.ownerId(), job.mediaId());
            repository.updateCandidateStage(job, "GENERATING");
            List<HighlightCandidate> generated = generator.generate(new HighlightCandidateInput(
                    job.displayName(),
                    job.durationMs(),
                    context.transcript(),
                    context.summary(),
                    job.requestedCount()));
            List<HighlightCandidate> candidates = normalize(
                    generated, job.durationMs(), job.requestedCount());
            if (candidates.isEmpty()) {
                throw new IllegalStateException("没有生成有效候选");
            }
            repository.completeCandidateJob(
                    job,
                    candidates.size(),
                    generator.source(),
                    objectMapper.writeValueAsString(candidates));
            log.info("highlight_candidates_generated jobId={} count={} source={}",
                    job.jobUid(), candidates.size(), generator.source());
            return true;
        } catch (Exception exception) {
            repository.failCandidateJob(job, "CANDIDATE_FAILED", failureMessage(exception));
            log.warn("highlight_candidates_failed jobId={} type={}",
                    job.jobUid(), exception.getClass().getSimpleName());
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

    private List<HighlightCandidate> normalize(
            List<HighlightCandidate> generated,
            long durationMs,
            int requestedCount) {

        List<HighlightCandidate> normalized = new ArrayList<>();
        for (HighlightCandidate item : generated) {
            String title = item.title() == null ? "" : item.title().trim();
            if (title.isEmpty()) {
                continue;
            }
            if (title.length() > 120) {
                title = title.substring(0, 120);
            }
            String reason = item.reason() == null ? "" : item.reason().trim();
            if (reason.length() > 500) {
                reason = reason.substring(0, 500);
            }
            long start = Math.max(0, item.startMs());
            long end = item.endMs();
            if (durationMs > 0) {
                start = Math.min(start, durationMs - 1);
                end = Math.min(end, durationMs);
            }
            if (end <= start || end - start > MAX_CLIP_MS) {
                continue;
            }
            List<String> keywords = item.keywords() == null
                    ? List.of()
                    : item.keywords().stream()
                            .filter(value -> value != null && !value.isBlank())
                            .map(String::trim)
                            .limit(5)
                            .toList();
            normalized.add(new HighlightCandidate(
                    "hlc_" + UUID.randomUUID().toString().replace("-", ""),
                    start,
                    end,
                    title,
                    reason,
                    keywords));
        }

        normalized.sort(Comparator.comparingLong(HighlightCandidate::startMs));
        List<HighlightCandidate> deduped = new ArrayList<>();
        for (HighlightCandidate candidate : normalized) {
            if (deduped.size() >= requestedCount) {
                break;
            }
            boolean overlaps = deduped.stream().anyMatch(existing ->
                    overlapRatio(existing, candidate) > 0.5);
            if (!overlaps) {
                deduped.add(candidate);
            }
        }
        return deduped;
    }

    private static double overlapRatio(HighlightCandidate left, HighlightCandidate right) {
        long intersection = Math.max(0, Math.min(left.endMs(), right.endMs())
                - Math.max(left.startMs(), right.startMs()));
        long minLength = Math.min(
                left.endMs() - left.startMs(),
                right.endMs() - right.startMs());
        return minLength <= 0 ? 0 : (double) intersection / minLength;
    }

    private static String failureMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return "高光候选生成失败";
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }
}