package com.vedioai.server.media.controller;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.dto.MediaFolderAssignmentView;
import com.vedioai.server.media.dto.MediaFolderListView;
import com.vedioai.server.media.dto.MediaFolderView;
import com.vedioai.server.media.service.MediaFolderService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/media")
public class MediaFolderController {

    private final MediaFolderService folderService;
    private final CurrentActorProvider currentActorProvider;

    public MediaFolderController(
            MediaFolderService folderService,
            CurrentActorProvider currentActorProvider) {

        this.folderService = folderService;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/folders")
    public ApiResponse<MediaFolderListView> list(
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                folderService.list(actor.ownerId()),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/folders")
    public ResponseEntity<ApiResponse<MediaFolderView>> create(
            @Valid @RequestBody FolderNameRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        MediaFolderView created = folderService.create(actor.ownerId(), body.name());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Cache-Control", "no-store")
                .header("Location", "/api/media/folders/" + created.folderId())
                .body(new ApiResponse<>(created, TraceIdFilter.traceId(request)));
    }

    @PatchMapping("/folders/{folderId}")
    public ApiResponse<MediaFolderView> rename(
            @PathVariable
            @Size(min = 1, max = 128)
            String folderId,
            @Valid @RequestBody FolderNameRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                folderService.rename(actor.ownerId(), folderId, body.name()),
                TraceIdFilter.traceId(request));
    }

    @DeleteMapping("/folders/{folderId}")
    public ResponseEntity<Void> delete(
            @PathVariable
            @Size(min = 1, max = 128)
            String folderId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        folderService.delete(actor.ownerId(), folderId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{mediaId}/folder")
    public ApiResponse<MediaFolderAssignmentView> assign(
            @PathVariable
            @Size(min = 1, max = 128)
            String mediaId,
            @Valid @RequestBody FolderAssignmentRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                folderService.assign(actor.ownerId(), mediaId, body.folderId()),
                TraceIdFilter.traceId(request));
    }

    public record FolderNameRequest(
            @NotBlank
            @Size(max = 80)
            String name) {
    }

    public record FolderAssignmentRequest(
            @Size(max = 128)
            String folderId) {
    }
}