package com.vedioai.server.study.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

import com.vedioai.server.analysis.provider.AnalysisProviderException;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.http.ModelRateLimitException;
import com.vedioai.server.common.mq.RetryableJobException;
import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.service.LongTranscriptService;
import com.vedioai.server.media.service.LongTranscriptService.Dependent;
import com.vedioai.server.media.service.MediaTranscriptService;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.domain.TranscriptChunker;
import com.vedioai.server.study.domain.TranscriptChunker.ChunkingResult;
import com.vedioai.server.study.domain.TranscriptChunker.TranscriptChunk;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.repository.StudyIndexRepository.CutoverResult;
import com.vedioai.server.study.repository.StudyIndexRepository.IndexJob;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.service.ModelGovernanceService.UsageReservation;
import com.vedioai.server.study.service.StudyVectorStore;
import com.vedioai.server.study.service.StudyVectorStore.VectorDocument;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class StudyIndexWorker {

    private static final Logger log = LoggerFactory.getLogger(StudyIndexWorker.class);

    private final StudyIndexRepository indexRepository;
    private final MediaTranscriptService transcriptService;
    private final LongTranscriptService longTranscripts;
    private final AsrTranscriptionPort asrPort;
    private final EmbeddingModel embeddingModel;
    private final StudyVectorStore vectorStore;
    private final ModelGovernanceService governanceService;
    private final StudyProperties properties;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor aiIoExecutor;
    private final TransactionTemplate transactions;

    @Value("${vedioai.mq.enabled:false}")
    private boolean mqEnabled;

    public StudyIndexWorker(
            StudyIndexRepository indexRepository,
            MediaTranscriptService transcriptService,
            LongTranscriptService longTranscripts,
            AsrTranscriptionPort asrPort,
            EmbeddingModel embeddingModel,
            StudyVectorStore vectorStore,
            ModelGovernanceService governanceService,
            StudyProperties properties,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            PlatformTransactionManager transactionManager,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor) {

        this.indexRepository = indexRepository;
        this.transcriptService = transcriptService;
        this.longTranscripts = longTranscripts;
        this.asrPort = asrPort;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.governanceService = governanceService;
        this.properties = properties;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.aiIoExecutor = aiIoExecutor;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.study.worker-interval-ms:3000}",
            initialDelayString = "4000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "study-index",
                properties.isWorkerEnabled() && !mqEnabled,
                aiIoExecutor,
                this::runOnce);
    }

    public boolean runOnce() {
        IndexJob job = indexRepository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }
        return process(job, false);
    }

    public void runJob(String indexJobUid, String eventUid) {
        IndexJob job = indexRepository.claimByUid(indexJobUid, eventUid).orElse(null);
        if (job == null) {
            return;
        }
        process(job, true);
    }

    private boolean process(IndexJob job, boolean mqMode) {
        workerRunner.recordQueueWait("study-index", job.queueWaitMs());
        String mediaVer = job.mediaUid() + "_v" + job.indexVersion();

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "study-index:" + job.id(),
                () -> indexRepository.renewLease(job.id(), job.fenceToken(), 600))) {

            if (!"READY".equals(job.mediaStatus())) {
                indexRepository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                return true;
            }

            try {
                // 1. Reuse existing ready transcript first; otherwise transcribe via ASR.
                Optional<MediaTranscript> existing = transcriptService.findReady(
                        job.ownerId(), job.mediaId());
                MediaTranscript transcript;
                if (existing.isPresent()) {
                    transcript = existing.get();
                } else {
                    if (!asrPort.isEnabled()) {
                        indexRepository.fail(
                                job, "ASR_NOT_CONFIGURED", "未配置语音转写服务，无法生成字幕索引");
                        return true;
                    }
                    if (job.objectKey() == null || job.objectKey().isBlank()) {
                        indexRepository.fail(job, "MEDIA_NOT_READY", "素材原始文件不可用");
                        return true;
                    }
                    if (LongTranscriptService.requiresSegments(job.durationMs())) {
                        longTranscripts.await(job.ownerId(), job.mediaId(), job.durationMs(), asrPort.providerName(), asrPort.modelName(),
                                Dependent.STUDY, job.id(), job.fenceToken());
                        return true;
                    }
                    UsageReservation asrReservation = governanceService.reserveAsr(
                            job.ownerId(),
                            "STUDY_INDEX",
                            job.indexJobUid(),
                            asrPort.providerName(),
                            asrPort.modelName(),
                            properties.getReserveEmbeddingTokens(),
                            MDC.get("traceId"));
                    try {
                        Optional<MediaTranscript> generated = transcriptService.getOrTranscribe(
                                job.ownerId(), job.mediaId(), job.objectKey(), job.durationMs());
                        if (generated.isEmpty()) {
                            governanceService.settleFailed(asrReservation, "TRANSCRIPT_EMPTY");
                            indexRepository.fail(job, "TRANSCRIPT_EMPTY", "语音转写未产出可用字幕");
                            return true;
                        }
                        transcript = generated.get();
                        int estimated = ModelGovernanceService.estimateTokens(transcript.fullText());
                        governanceService.settleSucceeded(
                                asrReservation, estimated, 0, estimated, "ESTIMATED");
                    } catch (MediaTranscriptService.TranscriptInProgressException busy) {
                        governanceService.settleFailed(asrReservation, "TRANSCRIPT_IN_PROGRESS");
                        throw busy;
                    } catch (RuntimeException exception) {
                        governanceService.settleFailed(asrReservation, "ASR_FAILED");
                        throw exception;
                    }
                }

                String transcriptVersion = indexRepository
                        .currentTranscriptVersion(job.ownerId(), job.mediaId())
                        .orElse("tv_0");

                // 2. Chunk transcript deterministically.
                indexRepository.updateStage(job, "CHUNKING");
                ChunkingResult chunking = TranscriptChunker.chunk(
                        job.mediaId(),
                        job.indexVersion(),
                        transcript,
                        job.durationMs(),
                        properties.getChunkMinSeconds(),
                        properties.getChunkMaxSeconds(),
                        properties.getChunkOverlapSeconds());
                List<TranscriptChunk> chunks = chunking.chunks();
                if (chunks.isEmpty()) {
                    indexRepository.fail(job, "TRANSCRIPT_EMPTY", "字幕内容为空，无法建立索引");
                    return true;
                }
                // 3. Embed outside the transaction. Fence both stores for the short staging write.
                indexRepository.updateStage(job, "EMBEDDING");
                List<VectorDocument> documents = embedAllChunks(job, mediaVer, chunks);
                boolean staged = Boolean.TRUE.equals(transactions.execute(status -> {
                    if (!indexRepository.replaceChunks(job, chunks)) {
                        return false;
                    }
                    vectorStore.upsertChunks(documents);
                    return true;
                }));
                if (!staged) {
                    indexRepository.fail(job, "PUBLISH_REJECTED", "素材已不可用");
                    return true;
                }

                // 4. Verify all expected chunks are searchable in Redis Stack before atomic cutover.
                indexRepository.updateStage(job, "VERIFYING");
                if (!verifyVectorsSearchable(job.ownerId(), mediaVer, chunks.size())) {
                    return handleRetryable(job, mqMode, "向量索引校验未就绪", null);
                }

                // 5. Atomically publish version after re-checking READY status and transcript version.
                CutoverResult cutover = indexRepository.activateVersion(
                        job, transcriptVersion, chunking.granularity(), chunks.size());
                if (!cutover.activated()) {
                    String reason = cutover.rejectReason();
                    String message = "INDEX_SUPERSEDED".equals(reason)
                            ? "索引已被更新版本替代" : "素材或字幕状态在索引发布前发生变化";
                    if (indexRepository.fail(job, reason, message)) {
                        List<String> newChunkUids = chunks.stream().map(TranscriptChunk::chunkUid).toList();
                        vectorStore.deleteByMediaVer(job.ownerId(), mediaVer, newChunkUids);
                    }
                    log.warn("study_index_cutover_rejected jobId={} reason={}",
                            job.indexJobUid(), cutover.rejectReason());
                    return true;
                }

                // 6. Reclaim previous active version's vectors from Redis best-effort.
                if (cutover.previousVersion() != null) {
                    String oldMediaVer = job.mediaUid() + "_v" + cutover.previousVersion();
                    vectorStore.deleteByMediaVer(
                            job.ownerId(), oldMediaVer, cutover.previousChunkUids());
                }
                log.info("study_index_ready jobId={} mediaId={} version={} chunks={} granularity={}",
                        job.indexJobUid(), job.mediaUid(), job.indexVersion(),
                        chunks.size(), chunking.granularity());
                return true;
            } catch (MediaTranscriptService.TranscriptInProgressException busy) {
                return handleRetryable(job, mqMode, "字幕正在生成", busy);
            } catch (MediaTranscriptService.MediaNotReadyException notReady) {
                indexRepository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                return true;
            } catch (StudyApiException apiException) {
                if ("CONCURRENCY_LIMIT_EXCEEDED".equals(apiException.getCode())) {
                    return handleRetryable(job, mqMode, apiException.getMessage(), apiException);
                }
                indexRepository.fail(job, apiException.getCode(), apiException.getMessage());
                return true;
            } catch (AnalysisProviderException | ModelRateLimitException providerEx) {
                if (ModelRateLimitException.isRateLimit(providerEx)) {
                    return handleRetryable(job, mqMode, "模型服务暂时限流", providerEx);
                }
                indexRepository.fail(job, "AI_PROVIDER_ERROR", providerEx.getMessage());
                return true;
            } catch (RetryableJobException retryable) {
                throw retryable;
            } catch (Exception exception) {
                if (isRetryableInfrastructureError(exception)) {
                    return handleRetryable(job, mqMode, "索引依赖暂时不可用", exception);
                }
                indexRepository.fail(job, "INDEX_FAILED", "索引构建失败");
                log.warn("study_index_failed jobId={} type={} msg={}",
                        job.indexJobUid(), exception.getClass().getSimpleName(), exception.getMessage());
                return true;
            }
        }
    }

    private List<VectorDocument> embedAllChunks(
            IndexJob job,
            String mediaVer,
            List<TranscriptChunk> chunks) {

        int batchSize = Math.max(1, properties.getEmbeddingBatchSize());
        List<VectorDocument> documents = new ArrayList<>(chunks.size());
        for (int start = 0; start < chunks.size(); start += batchSize) {
            int end = Math.min(chunks.size(), start + batchSize);
            List<TranscriptChunk> batch = chunks.subList(start, end);
            List<TextSegment> segments = batch.stream()
                    .map(c -> TextSegment.from(c.text()))
                    .toList();

            int estimatedBatchTokens = batch.stream()
                    .mapToInt(c -> ModelGovernanceService.estimateTokens(c.text()))
                    .sum();
            int reserveTokens = Math.max(properties.getReserveEmbeddingTokens(), estimatedBatchTokens);

            UsageReservation reservation = governanceService.reserve(
                    job.ownerId(),
                    "STUDY_INDEX",
                    job.indexJobUid(),
                    "STUDY_EMBEDDING",
                    job.embeddingModel(),
                    reserveTokens,
                    MDC.get("traceId"));
            try {
                Response<List<Embedding>> response = embeddingModel.embedAll(segments);
                List<Embedding> embeddings = response == null ? null : response.content();
                if (embeddings == null || embeddings.size() != batch.size()) {
                    governanceService.settleFailed(reservation, "EMBEDDING_SIZE_MISMATCH");
                    throw new IllegalStateException("embedding result count mismatch");
                }
                TokenUsage usage = response.tokenUsage();
                if (usage != null && (usage.inputTokenCount() != null || usage.totalTokenCount() != null)) {
                    Integer input = usage.inputTokenCount();
                    Integer output = usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
                    Integer total = usage.totalTokenCount() != null
                            ? usage.totalTokenCount()
                            : (input == null ? 0 : input) + output;
                    governanceService.settleSucceeded(reservation, input, output, total, "ACTUAL");
                } else {
                    governanceService.settleSucceeded(
                            reservation, estimatedBatchTokens, 0, estimatedBatchTokens, "ESTIMATED");
                }

                for (int i = 0; i < batch.size(); i++) {
                    TranscriptChunk chunk = batch.get(i);
                    documents.add(new VectorDocument(
                            job.ownerId(),
                            mediaVer,
                            job.mediaUid(),
                            chunk.chunkUid(),
                            chunk.granularity(),
                            chunk.startMs(),
                            chunk.endMs(),
                            chunk.text(),
                            embeddings.get(i)));
                }
            } catch (RuntimeException exception) {
                governanceService.settleFailed(reservation, "EMBEDDING_ERROR");
                throw exception;
            }
        }
        return documents;
    }

    private boolean verifyVectorsSearchable(String ownerId, String mediaVer, int expectedCount) {
        for (int attempt = 0; attempt < 10; attempt++) {
            long indexed = vectorStore.countByMediaVer(ownerId, mediaVer);
            if (indexed >= expectedCount) {
                return true;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return vectorStore.countByMediaVer(ownerId, mediaVer) >= expectedCount;
    }

    private boolean handleRetryable(IndexJob job, boolean mqMode, String reason, Throwable cause) {
        if (mqMode) {
            throw new RetryableJobException(reason, cause, job.fenceToken());
        }
        indexRepository.release(job, 10);
        log.info("study_index_released jobId={} reason={}", job.indexJobUid(), reason);
        return false;
    }

    private static boolean isRetryableInfrastructureError(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            String name = cursor.getClass().getName();
            if (name.contains("Jedis") || name.contains("Timeout") || name.contains("ConnectException")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}
