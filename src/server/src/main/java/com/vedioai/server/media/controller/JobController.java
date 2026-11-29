package com.vedioai.server.media.controller;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.MediaIngestRepository;
import com.vedioai.server.media.repository.MediaIngestRepository.JobView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/jobs")
public class JobController {

    private final MediaIngestRepository mediaIngestRepository;
    private final CurrentActorProvider currentActorProvider;

    public JobController(
            MediaIngestRepository mediaIngestRepository,
            CurrentActorProvider currentActorProvider) {

        this.mediaIngestRepository = mediaIngestRepository;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/{jobId}")
    public ApiResponse<JobView> get(
            @PathVariable
            @Size(min = 1, max = 128)
            String jobId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        JobView view = mediaIngestRepository.findJob(actor.ownerId(), jobId)
                .orElseThrow(() -> new MediaApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "任务不存在"));
        return new ApiResponse<>(view, TraceIdFilter.traceId(request));
    }
}