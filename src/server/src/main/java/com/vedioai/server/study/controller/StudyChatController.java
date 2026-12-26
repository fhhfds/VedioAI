package com.vedioai.server.study.controller;

import java.util.List;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.study.dto.StudyDtos.ThreadDetail;
import com.vedioai.server.study.dto.StudyDtos.TurnView;
import com.vedioai.server.study.dto.StudyDtos.UsageSummaryView;
import com.vedioai.server.study.service.ModelGovernanceService;
import com.vedioai.server.study.service.StudyChatService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/study")
public class StudyChatController {

    private final StudyChatService chatService;
    private final ModelGovernanceService governanceService;
    private final CurrentActorProvider currentActorProvider;

    public StudyChatController(
            StudyChatService chatService,
            ModelGovernanceService governanceService,
            CurrentActorProvider currentActorProvider) {

        this.chatService = chatService;
        this.governanceService = governanceService;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/threads/{threadId}")
    public ApiResponse<ThreadDetail> getThread(
            @PathVariable @Size(min = 1, max = 128) String threadId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                chatService.getThread(actor.ownerId(), threadId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/threads/{threadId}/ask")
    public SseEmitter ask(
            @PathVariable @Size(min = 1, max = 128) String threadId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody AskRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        CurrentActor actor = currentActorProvider.requireCurrentActor();
        SseEmitter emitter = chatService.ask(
                actor.ownerId(),
                threadId,
                idempotencyKey,
                body.question(),
                body.model(),
                body.scopeMediaIds(),
                TraceIdFilter.traceId(request));
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        return emitter;
    }

    @GetMapping("/turns/{turnId}")
    public ApiResponse<TurnView> getTurn(
            @PathVariable @Size(min = 1, max = 128) String turnId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                chatService.getTurn(actor.ownerId(), turnId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/turns/{turnId}/cancel")
    public ApiResponse<TurnView> cancelTurn(
            @PathVariable @Size(min = 1, max = 128) String turnId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                chatService.cancelTurn(actor.ownerId(), turnId),
                TraceIdFilter.traceId(request));
    }

    @GetMapping("/usage/summary")
    public ApiResponse<UsageSummaryView> usageSummary(
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                governanceService.getSummary(actor.ownerId()),
                TraceIdFilter.traceId(request));
    }

    public record AskRequest(
            @NotBlank @Size(max = 2000) String question,
            @Size(max = 128) String model,
            List<String> scopeMediaIds) {
    }
}
