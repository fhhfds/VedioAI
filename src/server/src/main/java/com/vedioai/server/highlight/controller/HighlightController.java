package com.vedioai.server.highlight.controller;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.highlight.domain.HighlightItem;
import com.vedioai.server.highlight.dto.HighlightCandidateApplyView;
import com.vedioai.server.highlight.dto.HighlightCandidateJobView;
import com.vedioai.server.highlight.dto.HighlightExportView;
import com.vedioai.server.highlight.dto.HighlightRestoreView;
import com.vedioai.server.highlight.dto.HighlightRevisionView;
import com.vedioai.server.highlight.dto.HighlightSetView;
import com.vedioai.server.highlight.service.HighlightService;
import com.vedioai.server.media.storage.FileStore;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@Validated
@RestController
@RequestMapping("/api/highlights")
public class HighlightController {

    private final HighlightService highlightService;
    private final CurrentActorProvider currentActorProvider;
    private final FileStore fileStore;

    public HighlightController(
            HighlightService highlightService,
            CurrentActorProvider currentActorProvider,
            FileStore fileStore) {

        this.highlightService = highlightService;
        this.currentActorProvider = currentActorProvider;
        this.fileStore = fileStore;
    }

    @GetMapping
    public ApiResponse<HighlightSetView> get(
            @RequestParam @Size(min = 1, max = 128) String mediaId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.get(actor.ownerId(), mediaId),
                TraceIdFilter.traceId(request));
    }

    @PutMapping
    public ApiResponse<HighlightSetView> save(
            @RequestParam @Size(min = 1, max = 128) String mediaId,
            @Valid @RequestBody SaveRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        List<HighlightItem> items = body.items() == null
                ? List.of()
                : body.items().stream()
                        .map(item -> new HighlightItem(
                                item.itemId(),
                                item.startMs(),
                                item.endMs(),
                                item.title(),
                                item.status()))
                        .toList();
        return new ApiResponse<>(
                highlightService.save(
                        actor.ownerId(), mediaId, body.expectedRevision(), items),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/revisions")
    public ApiResponse<HighlightRevisionView> createRevision(
            @Valid @RequestBody RevisionCreateRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.createRevision(actor.ownerId(), body.mediaId()),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/revisions")
    public ApiResponse<List<HighlightRevisionView>> listRevisions(
            @RequestParam @Size(min = 1, max = 128) String mediaId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.listRevisions(actor.ownerId(), mediaId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/revisions/{revisionId}")
    public ApiResponse<HighlightRevisionView> getRevision(
            @PathVariable @Size(min = 1, max = 128) String revisionId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.getRevision(actor.ownerId(), revisionId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/revisions/{revisionId}/restore")
    public ApiResponse<HighlightRestoreView> restoreRevision(
            @PathVariable @Size(min = 1, max = 128) String revisionId,
            @Valid @RequestBody RevisionRestoreRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.restoreRevision(
                        actor.ownerId(), revisionId, body.expectedRevision()),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/candidate-jobs")
    public ResponseEntity<ApiResponse<HighlightCandidateJobView>> createCandidateJob(
            @Valid @RequestBody CandidateCreateRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        HighlightCandidateJobView view = highlightService.createCandidateJob(
                actor.ownerId(), body.mediaId(), body.count());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/candidate-jobs/{jobId}")
    public ApiResponse<HighlightCandidateJobView> getCandidateJob(
            @PathVariable @Size(min = 1, max = 128) String jobId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.getCandidateJob(actor.ownerId(), jobId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/candidate-jobs/{jobId}/apply")
    public ApiResponse<HighlightCandidateApplyView> applyCandidates(
            @PathVariable @Size(min = 1, max = 128) String jobId,
            @Valid @RequestBody CandidateApplyRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.applyCandidates(
                        actor.ownerId(), jobId, body.expectedRevision(), body.itemIds()),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/exports")
    public ResponseEntity<ApiResponse<HighlightExportView>> createExport(
            @Valid @RequestBody ExportRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        HighlightExportView view = highlightService.createExport(
                actor.ownerId(), body.mediaId(), body.expectedRevision());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/exports/{exportId}")
    public ApiResponse<HighlightExportView> getExport(
            @PathVariable @Size(min = 1, max = 128) String exportId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                highlightService.getExport(actor.ownerId(), exportId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/exports/{exportId}/download")
    public ResponseEntity<StreamingResponseBody> download(
            @PathVariable @Size(min = 1, max = 128) String exportId,
            HttpServletRequest request,
            HttpServletResponse response) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        HighlightService.ExportDownload export = highlightService.download(
                actor.ownerId(), exportId);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentLength(export.sizeBytes());
        headers.setContentDispositionFormData("attachment", export.fileName());
        headers.setCacheControl("no-store");

        StreamingResponseBody body = output -> {
            try (InputStream input = fileStore.openRange(
                    export.objectKey(), 0, export.sizeBytes())) {
                input.transferTo(output);
            } catch (IOException exception) {
                throw exception;
            }
        };
        return ResponseEntity.status(HttpStatus.OK).headers(headers).body(body);
    }

    public record SaveRequest(long expectedRevision, List<ItemRequest> items) {
    }

    public record ItemRequest(
            String itemId,
            long startMs,
            long endMs,
            String title,
            String status) {
    }

    public record ExportRequest(String mediaId, long expectedRevision) {
    }

    public record RevisionCreateRequest(String mediaId) {
    }

    public record RevisionRestoreRequest(long expectedRevision) {
    }

    public record CandidateCreateRequest(String mediaId, int count) {
    }

    public record CandidateApplyRequest(long expectedRevision, List<String> itemIds) {
    }
}