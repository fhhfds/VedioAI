package com.vedioai.server.media.controller;

import java.io.InputStream;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.ratelimit.RateLimit;
import com.vedioai.server.common.ratelimit.RateLimitKey;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.dto.UploadCompletionView;
import com.vedioai.server.media.dto.UploadPartView;
import com.vedioai.server.media.dto.UploadView;
import com.vedioai.server.media.service.UploadCompletionService;
import com.vedioai.server.media.service.UploadPartService;
import com.vedioai.server.media.service.UploadService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/uploads")
public class UploadController {

    private final UploadService uploadService;
    private final UploadPartService uploadPartService;
    private final UploadCompletionService uploadCompletionService;
    private final CurrentActorProvider currentActorProvider;

    public UploadController(
            UploadService uploadService,
            UploadPartService uploadPartService,
            UploadCompletionService uploadCompletionService,
            CurrentActorProvider currentActorProvider) {

        this.uploadService = uploadService;
        this.uploadPartService = uploadPartService;
        this.uploadCompletionService = uploadCompletionService;
        this.currentActorProvider = currentActorProvider;
    }

    @PostMapping
    @RateLimit(scope = "UPLOAD_INIT", windowSeconds = 60, maxRequests = 10, keyBy = RateLimitKey.USER)
    public ResponseEntity<ApiResponse<UploadView>> create(
            @RequestHeader(value = "Idempotency-Key", required = false)
            String idempotencyKey,
            @Valid @RequestBody CreateRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        UploadService.Creation result = uploadService.create(
                actor.ownerId(),
                idempotencyKey,
                body.filename(),
                body.sizeBytes(),
                body.contentType());

        ResponseEntity.BodyBuilder builder = ResponseEntity
                .status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header("Cache-Control", "no-store");
        if (result.created()) {
            builder.header("Location", "/api/uploads/" + result.view().uploadId());
        }
        return builder.body(new ApiResponse<>(result.view(), TraceIdFilter.traceId(request)));
    }

    @GetMapping("/{uploadId}")
    public ApiResponse<UploadView> get(
            @PathVariable
            @Size(min = 1, max = 128)
            String uploadId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                uploadService.get(actor.ownerId(), uploadId),
                TraceIdFilter.traceId(request));
    }

    @PutMapping(
            value = "/{uploadId}/parts/{partNo}",
            consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<ApiResponse<UploadPartView>> storePart(
            @PathVariable
            @Size(min = 1, max = 128)
            String uploadId,
            @PathVariable
            @Min(0)
            int partNo,
            @RequestHeader(value = "X-Part-SHA256", required = false)
            String sha256,
            HttpServletRequest request,
            HttpServletResponse response) throws java.io.IOException {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();

        UploadPartService.PartResult result;
        try (InputStream input = request.getInputStream()) {
            result = uploadPartService.store(
                    actor.ownerId(),
                    uploadId,
                    partNo,
                    sha256,
                    request.getContentLengthLong(),
                    input);
        }

        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(
                        new UploadPartView(
                                result.part().partNo(),
                                result.part().sizeBytes(),
                                result.part().sha256()),
                        TraceIdFilter.traceId(request)));
    }

    @PostMapping("/{uploadId}/complete")
    public ResponseEntity<ApiResponse<UploadCompletionView>> complete(
            @PathVariable
            @Size(min = 1, max = 128)
            String uploadId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        UploadCompletionService.Completion result = uploadCompletionService.complete(
                actor.ownerId(), uploadId);

        return ResponseEntity.status(result.accepted() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .header("Cache-Control", "no-store")
                .header("Location", "/api/jobs/" + result.view().jobId())
                .header("Retry-After", "2")
                .body(new ApiResponse<>(result.view(), TraceIdFilter.traceId(request)));
    }

    @DeleteMapping("/{uploadId}")
    public ResponseEntity<Void> cancel(
            @PathVariable
            @Size(min = 1, max = 128)
            String uploadId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        uploadService.cancel(actor.ownerId(), uploadId);
        return ResponseEntity.noContent().build();
    }

    public record CreateRequest(
            @NotBlank
            @Size(max = 255)
            String filename,
            @NotNull
            @Min(1)
            Long sizeBytes,
            @NotBlank
            @Size(max = 100)
            String contentType) {
    }
}