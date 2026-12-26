package com.vedioai.server.publish.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.artifact.repository.ArtifactRepository;
import com.vedioai.server.artifact.repository.ArtifactRepository.ArtifactRow;
import com.vedioai.server.common.mq.MqJobTypes;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.OutboxService;
import com.vedioai.server.publish.domain.PublishAdapter;
import com.vedioai.server.publish.domain.PublishPayload;
import com.vedioai.server.publish.domain.PublishResult;
import com.vedioai.server.publish.dto.PublishBatchView;
import com.vedioai.server.publish.dto.PublishItemView;
import com.vedioai.server.publish.dto.PublishTargetView;
import com.vedioai.server.publish.exception.PublishApiException;
import com.vedioai.server.publish.repository.PublishRepository;
import com.vedioai.server.publish.repository.PublishRepository.BatchRow;
import com.vedioai.server.publish.repository.PublishRepository.ItemRow;
import com.vedioai.server.publish.repository.PublishRepository.ItemSeed;
import com.vedioai.server.publish.repository.PublishRepository.TargetRow;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublishService {

    private static final int MAX_ITEMS = 20;

    private final PublishRepository repository;
    private final ArtifactRepository artifactRepository;
    private final PublishAdapter adapter;
    private final ObjectMapper objectMapper;
    private final OutboxService outboxService;

    public PublishService(
            PublishRepository repository,
            ArtifactRepository artifactRepository,
            PublishAdapter adapter,
            ObjectMapper objectMapper,
            OutboxService outboxService) {

        this.repository = repository;
        this.artifactRepository = artifactRepository;
        this.adapter = adapter;
        this.objectMapper = objectMapper;
        this.outboxService = outboxService;
    }

    public List<PublishTargetView> listTargets(String ownerId) {
        return repository.listTargets(ownerId).stream()
                .map(this::targetView)
                .toList();
    }

    public PublishTargetView createTarget(String ownerId, String name) {
        String normalized = name == null ? "" : name.trim();
        if (normalized.isEmpty() || normalized.length() > 80) {
            throw invalid("目标名称长度必须为 1–80 个字符");
        }
        String targetUid = repository.createTarget(ownerId, normalized);
        return targetView(repository.findTarget(ownerId, targetUid).orElseThrow());
    }

    @Transactional
    public PublishBatchView createBatch(
            String ownerId,
            String targetUid,
            List<String> artifactIds) {

        TargetRow target = repository.findTarget(ownerId, targetUid)
                .orElseThrow(() -> new PublishApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "发布目标不存在"));
        if (!target.enabled()) {
            throw new PublishApiException(
                    HttpStatus.CONFLICT, "TARGET_DISABLED", "发布目标已停用");
        }
        if (artifactIds == null || artifactIds.isEmpty()) {
            throw invalid("请选择要发布的成果");
        }
        Set<String> unique = new LinkedHashSet<>(artifactIds);
        if (unique.size() > MAX_ITEMS) {
            throw invalid("一次最多发布 " + MAX_ITEMS + " 个成果");
        }

        String batchUid = "pub_" + UUID.randomUUID().toString().replace("-", "");
        List<ItemSeed> items = new ArrayList<>();
        try {
            for (String artifactId : unique) {
                ArtifactRow artifact = artifactRepository.find(ownerId, artifactId)
                        .orElseThrow(() -> new PublishApiException(
                                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "成果不存在"));
                if (!"READY".equals(artifact.status())) {
                    throw new PublishApiException(
                            HttpStatus.CONFLICT, "ARTIFACT_NOT_READY", "成果不可发布");
                }
                Map<String, Object> payload = Map.of(
                        "ownerId", ownerId,
                        "batchUid", batchUid,
                        "rowKey", artifact.artifactUid(),
                        "artifactId", artifact.artifactUid(),
                        "objectKey", artifact.objectKey(),
                        "fileName", artifact.fileName(),
                        "kind", artifact.kind(),
                        "mediaName", artifact.mediaName(),
                        "contentType", artifact.contentType(),
                        "sizeBytes", artifact.sizeBytes());
                items.add(new ItemSeed(
                        artifact.artifactUid(),
                        artifact.id(),
                        objectMapper.writeValueAsString(payload)));
            }
        } catch (PublishApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("unable to freeze publish payload", exception);
        }

        repository.createBatch(
                ownerId, batchUid, repository.targetId(ownerId, targetUid), items);
        outboxService.enqueue(MqRoutes.PUBLISH_BATCH, MqJobTypes.PUBLISH_BATCH, batchUid);
        return batchView(ownerId, batchUid);
    }

    public PublishBatchView getBatch(String ownerId, String batchUid) {
        return batchView(ownerId, batchUid);
    }

    @Transactional
    public PublishBatchView retry(String ownerId, String batchUid) {
        if (!repository.retryBatch(ownerId, batchUid)) {
            BatchRow batch = findBatch(ownerId, batchUid);
            throw new PublishApiException(
                    HttpStatus.CONFLICT, "BATCH_NOT_RETRYABLE",
                    "当前状态不允许重试：" + batch.status());
        }
        outboxService.enqueue(MqRoutes.PUBLISH_BATCH, MqJobTypes.PUBLISH_BATCH, batchUid);
        return batchView(ownerId, batchUid);
    }

    @Transactional
    public PublishBatchView reconcile(String ownerId, String batchUid) {
        BatchRow batch = findBatch(ownerId, batchUid);
        List<ItemRow> unknown = repository.itemsByStatus(batch.id(), "UNKNOWN");
        if (unknown.isEmpty()) {
            return batchView(ownerId, batchUid);
        }
        for (ItemRow item : unknown) {
            PublishPayload payload = payload(item.payloadJson());
            PublishResult result = adapter.reconcile(payload);
            if ("SENT".equals(result.status())) {
                repository.markItemSent(
                        batch.id(), item.rowKey(), result.remoteId(), result.receipt());
            }
        }
        List<ItemRow> all = repository.items(batch.id());
        repository.finishBatch(batch.id(), batchStatus(all), null);
        return batchView(ownerId, batchUid);
    }

    public PublishPayload payload(String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            return new PublishPayload(
                    node.path("ownerId").asText(),
                    node.path("batchUid").asText(),
                    node.path("rowKey").asText(),
                    node.path("artifactId").asText(),
                    node.path("objectKey").asText(),
                    node.path("fileName").asText(),
                    node.path("kind").asText(),
                    node.path("mediaName").asText(),
                    node.path("contentType").asText(),
                    node.path("sizeBytes").asLong());
        } catch (Exception exception) {
            throw new IllegalStateException("publish payload is invalid", exception);
        }
    }

    public static String batchStatus(List<ItemRow> items) {
        long sent = items.stream().filter(item -> "SENT".equals(item.status())).count();
        long unknown = items.stream().filter(item -> "UNKNOWN".equals(item.status())).count();
        long failed = items.stream().filter(item -> "FAILED".equals(item.status())).count();
        if (unknown > 0) {
            return "UNKNOWN";
        }
        if (sent == items.size()) {
            return "SUCCEEDED";
        }
        if (sent > 0) {
            return "PARTIAL";
        }
        return failed > 0 ? "FAILED" : "QUEUED";
    }

    private PublishBatchView batchView(String ownerId, String batchUid) {
        BatchRow batch = findBatch(ownerId, batchUid);
        List<PublishItemView> items = repository.items(batch.id()).stream()
                .map(this::itemView)
                .toList();
        return new PublishBatchView(
                batch.batchUid(),
                batch.targetUid(),
                batch.targetName(),
                batch.status(),
                batch.itemCount(),
                batch.failureMessage(),
                items,
                batch.createdAt(),
                batch.updatedAt(),
                batch.finishedAt());
    }

    private PublishItemView itemView(ItemRow item) {
        String fileName = "";
        String artifactUid = "";
        try {
            JsonNode payload = objectMapper.readTree(item.payloadJson());
            fileName = payload.path("fileName").asText("");
            artifactUid = payload.path("artifactId").asText("");
        } catch (Exception ignored) {
            // Keep the receipt visible even if the frozen payload is unreadable.
        }
        return new PublishItemView(
                item.rowKey(),
                artifactUid,
                fileName,
                item.status(),
                item.remoteId(),
                item.receipt(),
                item.lastError(),
                item.attemptNo());
    }

    private BatchRow findBatch(String ownerId, String batchUid) {
        return repository.findBatch(ownerId, batchUid)
                .orElseThrow(() -> new PublishApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "发布批次不存在"));
    }

    private PublishTargetView targetView(TargetRow row) {
        return new PublishTargetView(
                row.targetUid(),
                row.name(),
                row.type(),
                row.enabled(),
                row.createdAt());
    }

    private static PublishApiException invalid(String message) {
        return new PublishApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", message);
    }
}