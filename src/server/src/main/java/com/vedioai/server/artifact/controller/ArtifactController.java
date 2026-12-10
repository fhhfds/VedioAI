package com.vedioai.server.artifact.controller;

import java.io.IOException;
import java.io.InputStream;

import com.vedioai.server.artifact.dto.ArtifactPage;
import com.vedioai.server.artifact.dto.ArtifactView;
import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.storage.FileStore;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@Validated
@RestController
@RequestMapping("/api/artifacts")
public class ArtifactController {

    private final ArtifactService artifactService;
    private final CurrentActorProvider currentActorProvider;
    private final FileStore fileStore;

    public ArtifactController(
            ArtifactService artifactService,
            CurrentActorProvider currentActorProvider,
            FileStore fileStore) {

        this.artifactService = artifactService;
        this.currentActorProvider = currentActorProvider;
        this.fileStore = fileStore;
    }

    @GetMapping
    public ApiResponse<ArtifactPage> list(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String mediaId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                artifactService.list(actor.ownerId(), kind, mediaId, page, pageSize),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/{artifactId}")
    public ApiResponse<ArtifactView> get(
            @PathVariable @Size(min = 1, max = 128) String artifactId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                artifactService.get(actor.ownerId(), artifactId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/{artifactId}/download")
    public ResponseEntity<StreamingResponseBody> download(
            @PathVariable @Size(min = 1, max = 128) String artifactId,
            HttpServletRequest request,
            HttpServletResponse response) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        ArtifactService.Download artifact = artifactService.download(
                actor.ownerId(), artifactId);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(artifact.contentType()));
        headers.setContentLength(artifact.sizeBytes());
        headers.setContentDispositionFormData("attachment", artifact.fileName());
        headers.setCacheControl("no-store");

        StreamingResponseBody body = output -> {
            try (InputStream input = fileStore.openRange(
                    artifact.objectKey(), 0, artifact.sizeBytes())) {
                input.transferTo(output);
            } catch (IOException exception) {
                throw exception;
            }
        };
        return ResponseEntity.status(HttpStatus.OK).headers(headers).body(body);
    }

    @DeleteMapping("/{artifactId}")
    public ResponseEntity<Void> delete(
            @PathVariable @Size(min = 1, max = 128) String artifactId,
            @RequestParam long expectedVersion,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        artifactService.delete(actor.ownerId(), artifactId, expectedVersion);
        return ResponseEntity.noContent()
                .header("Cache-Control", "no-store")
                .build();
    }
}