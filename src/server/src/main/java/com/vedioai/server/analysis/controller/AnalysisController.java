package com.vedioai.server.analysis.controller;

import java.util.List;

import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.dto.AnalysisAnswerView;
import com.vedioai.server.analysis.dto.AnalysisRunView;
import com.vedioai.server.analysis.dto.AnalysisSummaryView;
import com.vedioai.server.analysis.service.AnalysisService;
import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.idempotency.Idempotent;
import com.vedioai.server.common.ratelimit.RateLimit;
import com.vedioai.server.common.ratelimit.RateLimitKey;
import com.vedioai.server.common.web.TraceIdFilter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/analysis")
public class AnalysisController {

    private final AnalysisService analysisService;
    private final AnalysisProperties properties;
    private final CurrentActorProvider currentActorProvider;

    public AnalysisController(
            AnalysisService analysisService,
            AnalysisProperties properties,
            CurrentActorProvider currentActorProvider) {

        this.analysisService = analysisService;
        this.properties = properties;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/models")
    public ApiResponse<ModelsView> models(
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        return new ApiResponse<>(
                new ModelsView(List.copyOf(properties.getAllowedModels())),
                TraceIdFilter.traceId(request));
    }

    @GetMapping
    public ApiResponse<RunsView> list(
            @RequestParam @Size(min = 1, max = 128) String mediaId,
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                new RunsView(analysisService.list(actor.ownerId(), mediaId, limit)),
                TraceIdFilter.traceId(request));
    }

    @PostMapping
    @RateLimit(scope = "AI_ANALYSIS", windowSeconds = 60, maxRequests = 15, keyBy = RateLimitKey.USER)
    @Idempotent(operation = "ANALYSIS_CREATE")
    public ResponseEntity<ApiResponse<AnalysisRunView>> create(
            @Valid @RequestBody CreateRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        AnalysisRunView view = analysisService.create(
                actor.ownerId(), body.mediaId(), body.goal(), body.model());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Cache-Control", "no-store")
                .body(new ApiResponse<>(view, TraceIdFilter.traceId(request)));
    }

    @GetMapping("/{analysisId}")
    public ApiResponse<AnalysisRunView> get(
            @PathVariable
            @Size(min = 1, max = 128)
            String analysisId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                analysisService.get(actor.ownerId(), analysisId),
                TraceIdFilter.traceId(request));
    }

    @PostMapping("/{analysisId}/questions")
    @RateLimit(scope = "AI_ASK", windowSeconds = 60, maxRequests = 15, keyBy = RateLimitKey.USER)
    public ApiResponse<AnalysisAnswerView> ask(
            @PathVariable
            @Size(min = 1, max = 128)
            String analysisId,
            @Valid @RequestBody QuestionRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        return new ApiResponse<>(
                analysisService.ask(actor.ownerId(), analysisId, body.question()),
                TraceIdFilter.traceId(request));
    }

    public record CreateRequest(
            @NotBlank
            @Size(max = 128)
            String mediaId,
            @NotBlank
            @Size(max = 500)
            String goal,
            @Size(max = 128)
            String model) {
    }

    public record ModelsView(List<String> models) {
    }

    public record RunsView(List<AnalysisSummaryView> items) {
    }

    public record QuestionRequest(
            @NotBlank
            @Size(max = 1000)
            String question) {
    }
}