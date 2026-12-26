package com.vedioai.server.narration.controller;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.idempotency.Idempotent;
import com.vedioai.server.common.ratelimit.RateLimit;
import com.vedioai.server.common.ratelimit.RateLimitKey;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.domain.NarrationSegment;
import com.vedioai.server.narration.dto.NarrationProjectView;
import com.vedioai.server.narration.dto.NarrationRenderView;
import com.vedioai.server.narration.dto.NarrationRevisionView;
import com.vedioai.server.narration.service.NarrationService;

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
@RequestMapping("/api/narrations")
public class NarrationController {

    private final NarrationService narrationService;
    private final CurrentActorProvider currentActorProvider;
    private final FileStore fileStore;

    public NarrationController(
            NarrationService narrationService,
            CurrentActorProvider currentActorProvider,
            FileStore fileStore) {

        this.narrationService = narrationService;
        this.currentActorProvider = currentActorProvider;
        this.fileStore = fileStore;
    }

    @GetMapping
    public ApiResponse<NarrationProjectView> get(
            @RequestParam @Size(min = 1, max = 128) String mediaId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.get(actor.ownerId(), mediaId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping
    public ApiResponse<NarrationProjectView> create(
            @Valid @RequestBody CreateRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.create(actor.ownerId(), body.mediaId()),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/{projectId}")
    public ApiResponse<NarrationProjectView> getById(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.getById(actor.ownerId(), projectId),
                TraceIdFilter.traceId(request));
    }

    @PutMapping("/{projectId}")
    public ApiResponse<NarrationProjectView> save(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            @Valid @RequestBody SaveRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        List<NarrationSegment> segments = body.segments() == null
                ? List.of()
                : body.segments().stream()
                        .map(item -> new NarrationSegment(
                                item.segmentId(),
                                item.startMs(),
                                item.endMs(),
                                item.text()))
                        .toList();
        return new ApiResponse<>(
                narrationService.save(
                        actor.ownerId(),
                        projectId,
                        body.expectedRevision(),
                        body.voice(),
                        body.speed(),
                        body.duckingDb(),
                        segments),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/{projectId}/generate")
    @RateLimit(scope = "AI_NARRATION_SCRIPT", windowSeconds = 60, maxRequests = 15, keyBy = RateLimitKey.USER)
    @Idempotent(operation = "NARRATION_SCRIPT")
    public ResponseEntity<ApiResponse<NarrationProjectView>> generate(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        NarrationProjectView view = narrationService.generate(actor.ownerId(), projectId);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @PostMapping("/{projectId}/segments/{segmentId}/preview")
    @RateLimit(scope = "TTS_PREVIEW", windowSeconds = 60, maxRequests = 15, keyBy = RateLimitKey.USER)
    public ResponseEntity<byte[]> preview(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            @PathVariable @Size(min = 1, max = 128) String segmentId,
            @Valid @RequestBody PreviewRequest body,
            HttpServletResponse response) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        byte[] audio = narrationService.preview(
                actor.ownerId(),
                projectId,
                segmentId,
                body.text(),
                body.voice(),
                body.speed());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("audio/mpeg"));
        headers.setContentLength(audio.length);
        headers.setCacheControl("no-store");
        headers.setContentDispositionFormData("inline", segmentId + ".mp3");
        response.setHeader("Cache-Control", "no-store");
        return ResponseEntity.ok().headers(headers).body(audio);
    }

    @PostMapping("/{projectId}/revisions")
    public ApiResponse<NarrationRevisionView> createRevision(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.createRevision(actor.ownerId(), projectId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/{projectId}/revisions")
    public ApiResponse<List<NarrationRevisionView>> listRevisions(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.listRevisions(actor.ownerId(), projectId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/revisions/{revisionId}")
    public ApiResponse<NarrationRevisionView> getRevision(
            @PathVariable @Size(min = 1, max = 128) String revisionId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.getRevision(actor.ownerId(), revisionId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/revisions/{revisionId}/approve")
    public ApiResponse<NarrationRevisionView> approveRevision(
            @PathVariable @Size(min = 1, max = 128) String revisionId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.approveRevision(actor.ownerId(), revisionId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/{projectId}/renders")
    @RateLimit(scope = "TTS_NARRATION_RENDER", windowSeconds = 60, maxRequests = 15, keyBy = RateLimitKey.USER)
    @Idempotent(operation = "NARRATION_RENDER")
    public ResponseEntity<ApiResponse<NarrationRenderView>> createRender(
            @PathVariable @Size(min = 1, max = 128) String projectId,
            @Valid @RequestBody RenderRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        NarrationRenderView view = narrationService.createRender(
                actor.ownerId(), projectId, body.revisionId());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/renders/{renderId}")
    public ApiResponse<NarrationRenderView> getRender(
            @PathVariable @Size(min = 1, max = 128) String renderId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                narrationService.getRender(actor.ownerId(), renderId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/renders/{renderId}/download")
    public ResponseEntity<StreamingResponseBody> download(
            @PathVariable @Size(min = 1, max = 128) String renderId,
            HttpServletRequest request,
            HttpServletResponse response) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        NarrationService.RenderDownload render = narrationService.download(
                actor.ownerId(), renderId);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("video/mp4"));
        headers.setContentLength(render.sizeBytes());
        headers.setContentDispositionFormData("attachment", render.fileName());
        headers.setCacheControl("no-store");

        StreamingResponseBody body = output -> {
            try (InputStream input = fileStore.openRange(
                    render.objectKey(), 0, render.sizeBytes())) {
                input.transferTo(output);
            } catch (IOException exception) {
                throw exception;
            }
        };
        return ResponseEntity.status(HttpStatus.OK).headers(headers).body(body);
    }

    public record CreateRequest(String mediaId) {
    }

    public record SaveRequest(
            long expectedRevision,
            String voice,
            double speed,
            int duckingDb,
            List<SegmentRequest> segments) {
    }

    public record SegmentRequest(
            String segmentId,
            long startMs,
            long endMs,
            String text) {
    }

    public record RenderRequest(String revisionId) {
    }

    public record PreviewRequest(String text, String voice, double speed) {
    }
}