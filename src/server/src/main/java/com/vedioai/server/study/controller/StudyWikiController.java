package com.vedioai.server.study.controller;

import java.util.List;
import java.util.Map;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.idempotency.Idempotent;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.service.StudyAudioService;
import com.vedioai.server.study.service.StudyAudioService.AudioView;
import com.vedioai.server.study.service.StudyAudioService.CardVersion;
import com.vedioai.server.study.service.StudyWikiService;
import com.vedioai.server.study.service.StudyWikiService.Card;
import com.vedioai.server.study.service.StudyWikiService.CardRelation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/study")
public class StudyWikiController {
    private final StudyWikiService wiki;
    private final StudyAudioService audio;
    private final CurrentActorProvider actor;

    public StudyWikiController(StudyWikiService wiki, StudyAudioService audio, CurrentActorProvider actor) {
        this.wiki = wiki;
        this.audio = audio;
        this.actor = actor;
    }

    @GetMapping("/workspaces/{workspace}/cards")
    public ResponseEntity<ApiResponse<Map<String, List<Card>>>> cards(@PathVariable String workspace, HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", wiki.list(owner(), workspace)), request);
    }

    @PostMapping("/workspaces/{workspace}/cards")
    @Idempotent(operation = "WIKI_CARD_CREATE")
    public ResponseEntity<ApiResponse<Card>> createCard(@PathVariable String workspace, @Valid @RequestBody CreateCard input,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.CREATED, wiki.create(owner(), workspace, input.turnId(), input.citationIds(),
                input.kind(), input.title(), input.body()), request);
    }

    @GetMapping("/cards/{id}")
    public ResponseEntity<ApiResponse<Card>> card(@PathVariable String id, HttpServletRequest request) {
        return reply(HttpStatus.OK, wiki.get(owner(), id), request);
    }

    @PatchMapping("/cards/{id}")
    public ResponseEntity<ApiResponse<Card>> editCard(@PathVariable String id, @Valid @RequestBody EditCard input,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, wiki.update(owner(), id, input.version(), input.kind(), input.title(), input.body()), request);
    }

    @DeleteMapping("/cards/{id}")
    public ResponseEntity<Void> deleteCard(@PathVariable String id, @RequestParam @Min(1) long expectedVersion) {
        wiki.delete(owner(), id, expectedVersion);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/cards/{id}/relations")
    public ResponseEntity<ApiResponse<Map<String, List<CardRelation>>>> relations(@PathVariable String id,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", wiki.listRelations(owner(), id)), request);
    }

    @PostMapping("/cards/{id}/relations")
    public ResponseEntity<ApiResponse<Map<String, List<CardRelation>>>> addRelation(@PathVariable String id,
            @Valid @RequestBody CardRelationInput input, HttpServletRequest request) {
        return reply(HttpStatus.CREATED, Map.of("items", wiki.addRelation(owner(), id,
                input.targetCardId(), input.relationType())), request);
    }

    @DeleteMapping("/cards/{id}/relations")
    public ResponseEntity<ApiResponse<Map<String, List<CardRelation>>>> deleteRelation(@PathVariable String id,
            @RequestParam @NotBlank String targetCardId, @RequestParam @NotBlank String relationType,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", wiki.deleteRelation(owner(), id, targetCardId, relationType)), request);
    }

    @GetMapping("/workspaces/{workspace}/audio-jobs")
    public ResponseEntity<ApiResponse<Map<String, List<AudioView>>>> jobs(@PathVariable String workspace, HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", audio.list(owner(), workspace)), request);
    }

    @PostMapping("/workspaces/{workspace}/audio-jobs")
    @Idempotent(operation = "STUDY_AUDIO_CREATE")
    public ResponseEntity<ApiResponse<AudioView>> createAudio(@PathVariable String workspace, @Valid @RequestBody CreateAudio input,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.ACCEPTED, audio.create(owner(), workspace, input.cards(), input.voice(), input.speed()), request);
    }

    @GetMapping("/audio-jobs/{id}")
    public ResponseEntity<ApiResponse<AudioView>> job(@PathVariable String id, HttpServletRequest request) {
        return reply(HttpStatus.OK, audio.get(owner(), id), request);
    }

    @PutMapping("/audio-jobs/{id}/script")
    public ResponseEntity<ApiResponse<AudioView>> script(@PathVariable String id, @Valid @RequestBody EditScript input,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, audio.edit(owner(), id, input.version(), input.script()), request);
    }

    @PostMapping("/audio-jobs/{id}/render")
    @Idempotent(operation = "STUDY_AUDIO_RENDER")
    public ResponseEntity<ApiResponse<AudioView>> render(@PathVariable String id, @Valid @RequestBody Version input,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.ACCEPTED, audio.render(owner(), id, input.version()), request);
    }

    private String owner() { return actor.requireCurrentActor().ownerId(); }

    private static void requireKey(String key) {
        if (key.isBlank()) throw new StudyApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "缺少 Idempotency-Key");
    }

    private static <T> ResponseEntity<ApiResponse<T>> reply(HttpStatus status, T data, HttpServletRequest request) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(data, TraceIdFilter.traceId(request)));
    }

    public record CreateCard(@NotBlank @Size(max = 64) String turnId,
            @NotEmpty @Size(max = 20) List<@NotBlank @Size(max = 64) String> citationIds,
            @NotBlank String kind, @NotBlank @Size(max = 255) String title, @NotBlank @Size(max = 6000) String body) { }
    public record EditCard(@Min(1) long version, @NotBlank String kind, @NotBlank @Size(max = 255) String title,
            @NotBlank @Size(max = 6000) String body) { }
    public record CreateAudio(@NotEmpty @Size(max = 12) List<@NotNull @Valid CardVersion> cards,
            @NotBlank String voice, double speed) { }
    public record EditScript(@Min(1) long version, @NotBlank @Size(max = 3500) String script) { }
    public record Version(@Min(1) long version) { }
    public record CardRelationInput(@NotBlank @Size(max = 64) String targetCardId,
            @NotBlank @Size(max = 16) String relationType) { }
}
