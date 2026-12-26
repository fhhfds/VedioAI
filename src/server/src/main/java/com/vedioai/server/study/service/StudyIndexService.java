package com.vedioai.server.study.service;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.mq.MqJobTypes;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.OutboxService;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.dto.StudyDtos.IndexJobView;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.repository.StudyIndexRepository.IndexRow;
import com.vedioai.server.study.repository.StudyWorkspaceRepository;
import com.vedioai.server.study.repository.StudyWorkspaceRepository.OwnedMedia;
import com.vedioai.server.study.repository.StudyWorkspaceRepository.WorkspaceRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class StudyIndexService {

    private static final Logger log = LoggerFactory.getLogger(StudyIndexService.class);

    private final StudyWorkspaceRepository workspaceRepository;
    private final StudyIndexRepository indexRepository;
    private final StudyVectorStore vectorStore;
    private final ModelGovernanceService governanceService;
    private final OutboxService outboxService;
    private final StudyProperties properties;
    private final Executor aiIoExecutor;

    public StudyIndexService(
            StudyWorkspaceRepository workspaceRepository,
            StudyIndexRepository indexRepository,
            StudyVectorStore vectorStore,
            ModelGovernanceService governanceService,
            OutboxService outboxService,
            StudyProperties properties,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor) {

        this.workspaceRepository = workspaceRepository;
        this.indexRepository = indexRepository;
        this.vectorStore = vectorStore;
        this.governanceService = governanceService;
        this.outboxService = outboxService;
        this.properties = properties;
        this.aiIoExecutor = aiIoExecutor;
    }

    @Transactional
    public void ensureIndexForReadyMedia(String ownerId, long mediaId, String mediaUid) {
        if (indexRepository.findInFlightJob(mediaId).isPresent()) {
            return;
        }
        if (indexRepository.findActiveIndex(mediaId).isPresent()) {
            return;
        }
        enqueueNewIndexJob(ownerId, mediaId, mediaUid);
    }

    @Transactional
    public void onMediaReady(String ownerId, long mediaId, String mediaUid) {
        if (!workspaceRepository.isMediaInAnyActiveWorkspace(ownerId, mediaId)) {
            return;
        }
        ensureIndexForReadyMedia(ownerId, mediaId, mediaUid);
    }

    @Transactional
    public IndexJobView triggerOrRebuild(
            String ownerId,
            String workspaceUid,
            String mediaUid,
            boolean forceRebuild) {

        WorkspaceRow workspace = workspaceRepository.findActiveWorkspace(ownerId, workspaceUid)
                .orElseThrow(() -> new StudyApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "课程工作区不存在"));
        OwnedMedia media = workspaceRepository.findWorkspaceMemberMedia(ownerId, workspace.id(), mediaUid)
                .orElseThrow(() -> new StudyApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "课程中不存在该素材"));
        if (!"READY".equals(media.status())) {
            throw new StudyApiException(
                    HttpStatus.CONFLICT, "MEDIA_NOT_READY", "素材尚未就绪，暂不能建立索引");
        }

        governanceService.checkRateLimit(
                "AI_STUDY_INDEX", ownerId, properties.getRateLimitIndexPerMinute());

        if (!forceRebuild) {
            Optional<IndexRow> inFlight = indexRepository.findInFlightJob(media.id());
            if (inFlight.isPresent()) {
                return indexRepository.toView(inFlight.get());
            }
            Optional<IndexRow> active = indexRepository.findActiveIndex(media.id());
            if (active.isPresent()) {
                String mediaVer = media.mediaUid() + "_v" + active.get().indexVersion();
                if (vectorStore.isIndexHealthyWithMediaVer(ownerId, mediaVer)) {
                    return indexRepository.toView(active.get());
                }
                log.info("study_index_redis_missing_rebuilding mediaId={} mediaVer={}",
                        media.mediaUid(), mediaVer);
            }
        }

        IndexRow created = enqueueNewIndexJob(ownerId, media.id(), media.mediaUid());
        return indexRepository.toView(created);
    }

    /**
     * Must run inside MediaDeleteService's transaction so DB index rows are revoked atomically
     * with the media tombstone, and Redis vectors are cleaned up only after transaction commit.
     */
    public void onMediaDeleted(String ownerId, long mediaId, String mediaUid) {
        List<String> chunkUids = indexRepository.markDeletedForMedia(mediaId);
        Runnable asyncCleanup = () -> aiIoExecutor.execute(
                () -> vectorStore.deleteByMedia(ownerId, mediaUid, chunkUids));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    asyncCleanup.run();
                }
            });
        } else {
            asyncCleanup.run();
        }
    }

    private IndexRow enqueueNewIndexJob(String ownerId, long mediaId, String mediaUid) {
        IndexRow row = indexRepository.insertQueuedJob(
                ownerId,
                mediaId,
                mediaUid,
                properties.getEmbeddingModel(),
                properties.getEmbeddingDimension());
        outboxService.enqueue(MqRoutes.STUDY_INDEX, MqJobTypes.STUDY_INDEX, row.indexJobUid());
        return row;
    }
}
