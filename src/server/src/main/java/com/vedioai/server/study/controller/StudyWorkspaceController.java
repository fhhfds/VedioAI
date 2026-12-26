package com.vedioai.server.study.controller;

import java.util.List;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.study.dto.StudyDtos.ImportResult;
import com.vedioai.server.study.dto.StudyDtos.IndexJobView;
import com.vedioai.server.study.dto.StudyDtos.ThreadDetail;
import com.vedioai.server.study.dto.StudyDtos.ThreadListView;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceDetail;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceListView;
import com.vedioai.server.study.service.StudyChatService;
import com.vedioai.server.study.service.StudyIndexService;
import com.vedioai.server.study.service.StudyWorkspaceService;
import com.vedioai.server.study.service.StudyWorkspaceService.ImportItem;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/study/workspaces")
public class StudyWorkspaceController {

    private final StudyWorkspaceService workspaceService;
    private final StudyIndexService indexService;
    private final StudyChatService chatService;
    private final CurrentActorProvider currentActorProvider;

    public StudyWorkspaceController(
            StudyWorkspaceService workspaceService,
            StudyIndexService indexService,
            StudyChatService chatService,
            CurrentActorProvider currentActorProvider) {

        this.workspaceService = workspaceService;
        this.indexService = indexService;
        this.chatService = chatService;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping
    public ApiResponse<WorkspaceListView> list(
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                new WorkspaceListView(workspaceService.list(actor.ownerId())),
                TraceIdFilter.traceId(request));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<WorkspaceDetail>> create(
            @Valid @RequestBody CreateWorkspaceRequest body,
            HttpServletRequest request) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        WorkspaceDetail detail = workspaceService.create(
                actor.ownerId(), body.name(), body.category(), body.mediaIds());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(detail, TraceIdFilter.traceId(request)));
    }

    @PostMapping("/imports")
    public ApiResponse<ImportResult> importWorkspaces(
            @Valid @RequestBody ImportWorkspacesRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        List<ImportItem> items = body.items() == null
                ? List.of()
                : body.items().stream()
                        .map(item -> new ImportItem(
                                item.localWorkspaceId(),
                                item.name(),
                                item.category(),
                                item.mediaIds(),
                                item.legacyAnalysisIds()))
                        .toList();
        return new ApiResponse<>(
                workspaceService.importLocalWorkspaces(actor.ownerId(), items),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/{workspaceId}")
    public ApiResponse<WorkspaceDetail> get(
            @PathVariable @Size(min = 1, max = 128) String workspaceId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                workspaceService.get(actor.ownerId(), workspaceId),
                TraceIdFilter.traceId(request));
    }

    @PutMapping("/{workspaceId}")
    public ApiResponse<WorkspaceDetail> update(
            @PathVariable @Size(min = 1, max = 128) String workspaceId,
            @Valid @RequestBody UpdateWorkspaceRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                workspaceService.update(
                        actor.ownerId(),
                        workspaceId,
                        body.name(),
                        body.category(),
                        body.mediaIds(),
                        body.expectedVersion()),
                TraceIdFilter.traceId(request));
    }

    @DeleteMapping("/{workspaceId}")
    public ResponseEntity<Void> archive(
            @PathVariable @Size(min = 1, max = 128) String workspaceId) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        workspaceService.archive(actor.ownerId(), workspaceId);
        return ResponseEntity.noContent()
                .header("Cache-Control", "no-store")
                .build();
    }

    @PostMapping("/{workspaceId}/media/{mediaId}/index-jobs")
    public ResponseEntity<ApiResponse<IndexJobView>> triggerIndexJob(
            @PathVariable @Size(min = 1, max = 128) String workspaceId,
            @PathVariable @Size(min = 1, max = 128) String mediaId,
            @RequestBody(required = false) TriggerIndexRequest body,
            HttpServletRequest request) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        boolean forceRebuild = body != null && Boolean.TRUE.equals(body.forceRebuild());
        IndexJobView view = indexService.triggerOrRebuild(
                actor.ownerId(), workspaceId, mediaId, forceRebuild);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/{workspaceId}/threads")
    public ApiResponse<ThreadListView> listThreads(
            @PathVariable @Size(min = 1, max = 128) String workspaceId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                new ThreadListView(chatService.listThreads(actor.ownerId(), workspaceId)),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/{workspaceId}/threads")
    public ResponseEntity<ApiResponse<ThreadDetail>> createThread(
            @PathVariable @Size(min = 1, max = 128) String workspaceId,
            @RequestBody(required = false) CreateThreadRequest body,
            HttpServletRequest request) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        String title = body == null ? null : body.title();
        String model = body == null ? null : body.model();
        ThreadDetail detail = chatService.createThread(actor.ownerId(), workspaceId, title, model);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(detail, TraceIdFilter.traceId(request)));
    }

    public record CreateWorkspaceRequest(
            @NotBlank @Size(max = 120) String name,
            @Size(max = 64) String category,
            List<String> mediaIds) {
    }

    public record UpdateWorkspaceRequest(
            @NotBlank @Size(max = 120) String name,
            @Size(max = 64) String category,
            List<String> mediaIds,
            @NotNull Long expectedVersion) {
    }

    public record ImportWorkspacesRequest(
            @NotNull List<ImportWorkspaceItem> items) {
    }

    public record ImportWorkspaceItem(
            String localWorkspaceId,
            String name,
            String category,
            List<String> mediaIds,
            List<String> legacyAnalysisIds) {
    }

    public record TriggerIndexRequest(Boolean forceRebuild) {
    }

    public record CreateThreadRequest(
            @Size(max = 160) String title,
            @Size(max = 128) String model) {
    }
}
