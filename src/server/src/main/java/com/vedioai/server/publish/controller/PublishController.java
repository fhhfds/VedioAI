package com.vedioai.server.publish.controller;

import java.util.List;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.idempotency.Idempotent;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.publish.dto.PublishBatchView;
import com.vedioai.server.publish.dto.PublishTargetView;
import com.vedioai.server.publish.service.PublishService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api")
public class PublishController {

    private final PublishService publishService;
    private final CurrentActorProvider currentActorProvider;

    public PublishController(
            PublishService publishService,
            CurrentActorProvider currentActorProvider) {

        this.publishService = publishService;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/publish-targets")
    public ApiResponse<List<PublishTargetView>> listTargets(
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                publishService.listTargets(actor.ownerId()),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/publish-targets")
    public ApiResponse<PublishTargetView> createTarget(
            @Valid @RequestBody TargetRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                publishService.createTarget(actor.ownerId(), body.name()),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/publish-batches")
    @Idempotent(operation = "PUBLISH_BATCH")
    public ResponseEntity<ApiResponse<PublishBatchView>> createBatch(
            @Valid @RequestBody BatchRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        PublishBatchView view = publishService.createBatch(
                actor.ownerId(), body.targetId(), body.artifactIds());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/publish-batches/{batchId}")
    public ApiResponse<PublishBatchView> getBatch(
            @PathVariable @Size(min = 1, max = 128) String batchId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                publishService.getBatch(actor.ownerId(), batchId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/publish-batches/{batchId}/retry")
    public ResponseEntity<ApiResponse<PublishBatchView>> retry(
            @PathVariable @Size(min = 1, max = 128) String batchId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        PublishBatchView view = publishService.retry(actor.ownerId(), batchId);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @PostMapping("/publish-batches/{batchId}/reconcile")
    public ApiResponse<PublishBatchView> reconcile(
            @PathVariable @Size(min = 1, max = 128) String batchId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                publishService.reconcile(actor.ownerId(), batchId),
                TraceIdFilter.traceId(request));
    }

    public record TargetRequest(String name) {
    }

    public record BatchRequest(String targetId, List<String> artifactIds) {
    }
}