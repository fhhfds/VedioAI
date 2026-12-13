package com.vedioai.server.publish.worker;

import java.util.List;

import com.vedioai.server.publish.config.PublishProperties;
import com.vedioai.server.publish.domain.PublishAdapter;
import com.vedioai.server.publish.domain.PublishPayload;
import com.vedioai.server.publish.domain.PublishResult;
import com.vedioai.server.publish.repository.PublishRepository;
import com.vedioai.server.publish.repository.PublishRepository.BatchJob;
import com.vedioai.server.publish.repository.PublishRepository.ItemRow;
import com.vedioai.server.publish.service.PublishService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PublishWorker {

    private static final Logger log = LoggerFactory.getLogger(PublishWorker.class);

    private final PublishRepository repository;
    private final PublishService service;
    private final PublishAdapter adapter;
    private final PublishProperties properties;

    public PublishWorker(
            PublishRepository repository,
            PublishService service,
            PublishAdapter adapter,
            PublishProperties properties) {

        this.repository = repository;
        this.service = service;
        this.adapter = adapter;
        this.properties = properties;
    }

    @Scheduled(
            fixedDelayString = "${vedioai.publish.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        if (properties.isWorkerEnabled()) {
            runOnce();
        }
    }

    public boolean runOnce() {
        BatchJob job = repository.claimBatch().orElse(null);
        if (job == null) {
            return false;
        }

        List<ItemRow> pending = repository.pendingItems(job.id());
        for (ItemRow item : pending) {
            try {
                PublishPayload payload = service.payload(item.payloadJson());
                PublishResult result = adapter.publish(payload);
                switch (result.status()) {
                    case "SENT" -> repository.markItemSent(
                            job.id(), item.rowKey(), result.remoteId(), result.receipt());
                    case "UNKNOWN" -> repository.markItemUnknown(
                            job.id(), item.rowKey(), result.error());
                    default -> repository.markItemFailed(
                            job.id(), item.rowKey(), result.error());
                }
            } catch (Exception exception) {
                repository.markItemFailed(job.id(), item.rowKey(), "发布执行失败");
            }
        }

        List<ItemRow> all = repository.items(job.id());
        String status = PublishService.batchStatus(all);
        repository.finishBatch(job.id(), status, null);
        log.info("publish_batch_finished batchId={} status={}", job.batchUid(), status);
        return true;
    }
}