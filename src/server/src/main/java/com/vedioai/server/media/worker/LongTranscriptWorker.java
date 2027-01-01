package com.vedioai.server.media.worker;

import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowFailure;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowResult;
import com.vedioai.server.media.service.LongTranscriptService;
import com.vedioai.server.media.service.LongTranscriptService.Part;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.service.ModelGovernanceService.UsageReservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class LongTranscriptWorker {
    private static final Logger log = LoggerFactory.getLogger(LongTranscriptWorker.class);
    private static final String REF = "MEDIA_ASR";

    private final LongTranscriptService jobs;
    private final AsrTranscriptionPort adapter;
    private final ModelGovernanceService governance;
    private final StudyProperties study;
    private final JobLeaseRenewer renewer;
    private final WorkerRunner runner;
    private final Executor executor;
    private final TransactionTemplate transactions;
    private final boolean enabled;

    public LongTranscriptWorker(LongTranscriptService jobs, AsrTranscriptionPort adapter,
            ModelGovernanceService governance, StudyProperties study, JobLeaseRenewer renewer, WorkerRunner runner,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor executor, PlatformTransactionManager transactionManager,
            @Value("${vedioai.media.asr-worker-enabled:true}") boolean enabled) {
        this.jobs = jobs;
        this.adapter = adapter;
        this.governance = governance;
        this.study = study;
        this.renewer = renewer;
        this.runner = runner;
        this.executor = executor;
        this.transactions = new TransactionTemplate(transactionManager);
        this.enabled = enabled;
    }

    @Scheduled(scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER, fixedDelay = 2000)
    public void dispatch() {
        runner.dispatch("media-asr-1", enabled && adapter.isEnabled(), executor, this::runOnce);
        runner.dispatch("media-asr-2", enabled && adapter.isEnabled(), executor, this::runOnce);
    }

    public boolean runOnce() {
        Part part = jobs.claim();
        if (part == null) return false;
        try (var lease = renewer.register("media-asr:" + part.id() + ":" + part.fence(), () -> jobs.renew(part))) {
            if ("SENDING".equals(part.previousStatus())) {
                transactions.executeWithoutResult(status -> {
                    jobs.fail(part, LongTranscriptService.UNKNOWN, null, null);
                    governance.settleReservedByRef(REF, part.ref(), "UNKNOWN", "LEASE_EXPIRED");
                });
            } else if (!"ACTIVE".equals(part.jobStatus())) {
                jobs.defer(part, 5);
            } else if (part.exhausted()) {
                jobs.fail(part, "ASR_RETRY_LIMIT", null, null);
            } else if (!part.provider().equals(adapter.providerName()) || !part.model().equals(adapter.modelName())) {
                jobs.fail(part, "ASR_SOURCE_CHANGED", null, null);
            } else {
                transcribe(part);
            }
        }
        return true;
    }

    private void transcribe(Part part) {
        var reservation = new AtomicReference<UsageReservation>();
        String requestId = UUID.randomUUID().toString();
        long started = System.nanoTime();
        try {
            WindowResult result = adapter.transcribeWindow(part.objectKey(), part.start(), part.end() - part.start(),
                    requestId, () -> reservation.set(enter(part, requestId)));
            validate(result, part.end() - part.start());
            if (saveResult(part, result, reservation.get())) {
                log.info("transcript_part_ready mediaId={} part={} durationMs={} elapsedMs={} billedMs={}",
                        part.media(), part.number(), part.end() - part.start(), (System.nanoTime() - started) / 1_000_000, result.billedMs());
            }
        } catch (StudyApiException limited) {
            if ("CONCURRENCY_LIMIT_EXCEEDED".equals(limited.getCode())) jobs.defer(part, 4);
            else jobs.fail(part, limited.getCode(), null, null);
        } catch (ClaimLost lost) {
            jobs.defer(part, 5);
        } catch (WindowFailure failure) {
            saveFailure(part, reservation.get(), failure.code(), failure.retryAfterSeconds(), failure.providerTraceId());
            log.warn("transcript_part_failed mediaId={} part={} code={}", part.media(), part.number(), failure.code());
        } catch (RuntimeException failure) {
            String code = reservation.get() == null ? "AUDIO_EXTRACT_FAILED" : LongTranscriptService.UNKNOWN;
            saveFailure(part, reservation.get(), code, null, null);
            log.warn("transcript_part_error mediaId={} part={} type={}", part.media(), part.number(), failure.getClass().getSimpleName());
        }
    }

    private boolean saveResult(Part part, WindowResult result, UsageReservation reservation) {
        int estimated = ModelGovernanceService.estimateTokens(result.payload() == null ? null : result.payload().fullText());
        TransactionCallback<Boolean> write = status -> {
            boolean saved = jobs.complete(part, result);
            governance.settleSucceeded(reservation, estimated, 0, estimated, "ESTIMATED");
            return saved;
        };
        try {
            return Boolean.TRUE.equals(transactions.execute(write));
        } catch (TransientDataAccessException retry) {
            // A database retry can reuse the in-memory response without a second provider call.
            return Boolean.TRUE.equals(transactions.execute(write));
        }
    }

    private UsageReservation enter(Part part, String requestId) {
        return transactions.execute(status -> {
            var reservation = governance.reserveAsr(part.owner(), REF, part.ref(), part.provider(), part.model(),
                    study.getReserveEmbeddingTokens(), MDC.get("traceId"));
            if (!jobs.markSending(part, requestId)) throw new ClaimLost();
            return reservation;
        });
    }

    private static void validate(WindowResult result, long duration) {
        if (result.payload() == null) return;
        var segments = result.payload().segments();
        if (segments.isEmpty() || segments.stream().anyMatch(s -> s.startMs() < 0 || s.endMs() <= s.startMs()
                || s.endMs() > duration + 1_000)) {
            throw new WindowFailure("ASR_TIMESTAMPS_MISSING", null, result.providerTraceId());
        }
    }

    private void saveFailure(Part part, UsageReservation reservation, String code, Integer delay, String trace) {
        transactions.executeWithoutResult(status -> {
            jobs.fail(part, code, delay, trace);
            if (LongTranscriptService.UNKNOWN.equals(code)) governance.settleUnknown(reservation, code);
            else governance.settleFailed(reservation, code);
        });
    }

    private static final class ClaimLost extends RuntimeException { }
}
