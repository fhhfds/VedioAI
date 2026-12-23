package com.vedioai.server.media.service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Manages reusable timestamped ASR transcripts per media asset. Subsequent analysis, highlight,
 * and narration runs read directly from {@code media_transcript} with zero FFmpeg/ASR calls.
 */
@Service
public class MediaTranscriptService {

    private static final Logger log = LoggerFactory.getLogger(MediaTranscriptService.class);
    private static final Duration CONCURRENT_WAIT_TIMEOUT = Duration.ofMinutes(15);
    private static final long CONCURRENT_WAIT_POLL_MILLIS = 500;

    private final MediaTranscriptRepository repository;
    private final AsrTranscriptionPort asrPort;
    private final MeterRegistry meterRegistry;
    private final JobLeaseRenewer leaseRenewer;

    public MediaTranscriptService(
            MediaTranscriptRepository repository,
            AsrTranscriptionPort asrPort,
            MeterRegistry meterRegistry,
            JobLeaseRenewer leaseRenewer) {

        this.repository = repository;
        this.asrPort = asrPort;
        this.meterRegistry = meterRegistry;
        this.leaseRenewer = leaseRenewer;
    }

    public Optional<MediaTranscript> findReady(String ownerId, long mediaId) {
        return repository.findReady(ownerId, mediaId);
    }

    public Optional<String> findReadyText(String ownerId, long mediaId) {
        return repository.findReadyText(ownerId, mediaId);
    }

    public Optional<MediaTranscript> getOrTranscribe(
            String ownerId,
            long mediaId,
            String objectKey,
            Long durationMs) {

        Optional<MediaTranscript> cached = repository.findReady(ownerId, mediaId);
        if (cached.isPresent()) {
            recordCacheHit(mediaId, cached.get());
            return cached;
        }
        if (!asrPort.isEnabled()) {
            return Optional.empty();
        }

        String asrModel = asrPort.modelName();
        ClaimResult claim = claimOrWait(ownerId, mediaId, asrModel, durationMs);
        if (claim.ready() != null) {
            return Optional.of(claim.ready());
        }
        if (claim.unavailable()) {
            throw new MediaNotReadyException();
        }
        long fenceToken = claim.fenceToken();
        meterRegistry.counter("vedioai.asr.cache", "result", "miss").increment();

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "transcript:" + mediaId + ":" + fenceToken,
                () -> repository.renewClaim(ownerId, mediaId, fenceToken))) {
            try {
                TranscriptPayload payload = asrPort.transcribeDetailed(objectKey, durationMs);
                if (payload == null || payload.fullText() == null || payload.fullText().isBlank()) {
                    if (!repository.releaseEmptyClaim(mediaId, ownerId, fenceToken)) {
                        Optional<MediaTranscript> ready = repository.findReady(ownerId, mediaId);
                        if (ready.isPresent()) {
                            recordCacheHit(mediaId, ready.get());
                            return ready;
                        }
                        throw new TranscriptInProgressException("字幕正在生成，请稍后重试");
                    }
                    return Optional.empty();
                }
                List<TranscriptSegment> segments = payload.segments() == null
                        ? List.of()
                        : payload.segments();
                String savedModel = asrPort.modelName();
                boolean saved = repository.saveReady(
                        mediaId,
                        ownerId,
                        savedModel,
                        payload.language(),
                        payload.fullText(),
                        durationMs,
                        segments,
                        fenceToken);
                if (!saved) {
                    Optional<MediaTranscript> ready = repository.findReady(ownerId, mediaId);
                    if (ready.isPresent()) {
                        recordCacheHit(mediaId, ready.get());
                        return ready;
                    }
                    throw new TranscriptInProgressException("字幕状态已变化，请稍后重试");
                }
                log.info("media_transcript_saved mediaId={} segments={} chars={}",
                        mediaId, segments.size(), payload.fullText().length());
                return Optional.of(new MediaTranscript(
                        mediaId,
                        ownerId,
                        savedModel,
                        payload.language(),
                        "READY",
                        payload.fullText(),
                        segments,
                        durationMs));
            } catch (TranscriptInProgressException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                repository.markFailed(mediaId, ownerId, fenceToken, exception.getMessage());
                throw exception;
            }
        }
    }

    private ClaimResult claimOrWait(
            String ownerId,
            long mediaId,
            String asrModel,
            Long durationMs) {

        long deadline = System.nanoTime() + CONCURRENT_WAIT_TIMEOUT.toNanos();
        while (true) {
            Optional<Long> claimed = repository.tryClaimRunning(
                    mediaId, ownerId, asrModel, durationMs);
            if (claimed.isPresent()) {
                return new ClaimResult(claimed.get(), null, false);
            }

            Optional<MediaTranscript> ready = repository.findReady(ownerId, mediaId);
            if (ready.isPresent()) {
                recordCacheHit(mediaId, ready.get());
                return new ClaimResult(0L, ready.get(), false);
            }
            if (!repository.isClaimActive(ownerId, mediaId)
                    && !repository.isMediaReady(ownerId, mediaId)) {
                return new ClaimResult(0L, null, true);
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new TranscriptInProgressException("字幕正在生成，请稍后重试");
            }
            try {
                Thread.sleep(CONCURRENT_WAIT_POLL_MILLIS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new TranscriptInProgressException("字幕生成等待被中断");
            }
        }
    }

    private void recordCacheHit(long mediaId, MediaTranscript transcript) {
        meterRegistry.counter("vedioai.asr.cache", "result", "hit").increment();
        log.info("media_transcript_cache_hit mediaId={} segments={}",
                mediaId, transcript.segments().size());
    }

    public static class TranscriptInProgressException extends RuntimeException {

        public TranscriptInProgressException(String message) {
            super(message);
        }
    }

    public static class MediaNotReadyException extends RuntimeException {

        public MediaNotReadyException() {
            super("素材尚未就绪");
        }
    }

    private record ClaimResult(
            long fenceToken,
            MediaTranscript ready,
            boolean unavailable) {
    }
}
