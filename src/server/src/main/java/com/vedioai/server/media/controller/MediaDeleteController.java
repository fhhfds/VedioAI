package com.vedioai.server.media.controller;

import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.media.service.MediaDeleteService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/media")
public class MediaDeleteController {

    private final MediaDeleteService deleteService;
    private final CurrentActorProvider currentActorProvider;

    public MediaDeleteController(
            MediaDeleteService deleteService,
            CurrentActorProvider currentActorProvider) {

        this.deleteService = deleteService;
        this.currentActorProvider = currentActorProvider;
    }

    @DeleteMapping("/{mediaId}")
    public ResponseEntity<Void> delete(
            @PathVariable
            @Size(min = 1, max = 128)
            String mediaId,
            @RequestParam
            @Min(1)
            long expectedVersion,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        deleteService.delete(actor.ownerId(), mediaId, expectedVersion);
        return ResponseEntity.noContent().build();
    }
}