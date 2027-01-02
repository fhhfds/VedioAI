package com.vedioai.server.study.controller;

import java.util.List;
import java.util.Map;

import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.idempotency.Idempotent;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.service.StudyAudioService.CardVersion;
import com.vedioai.server.study.service.StudyExtractService;
import com.vedioai.server.study.service.StudyExtractService.CandidateView;
import com.vedioai.server.study.service.StudyExtractService.ExtractJobView;
import com.vedioai.server.study.service.StudyNoteService;
import com.vedioai.server.study.service.StudyNoteService.ExportView;
import com.vedioai.server.study.service.StudyNoteService.NoteView;
import com.vedioai.server.study.service.StudyQuizService;
import com.vedioai.server.study.service.StudyQuizService.QuizAttemptView;
import com.vedioai.server.study.service.StudyQuizService.QuizItemView;
import com.vedioai.server.study.service.StudyQuizService.QuizJobView;
import com.vedioai.server.study.service.StudyTaskSummaryService;
import com.vedioai.server.study.service.StudyTaskSummaryService.TaskItem;
import com.vedioai.server.study.service.StudyWikiService.Card;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/study")
public class StudyPhase4bController {
    private final StudyNoteService notes;
    private final StudyQuizService quiz;
    private final StudyExtractService extract;
    private final StudyTaskSummaryService tasks;
    private final CurrentActorProvider actor;

    public StudyPhase4bController(StudyNoteService notes, StudyQuizService quiz,
            StudyExtractService extract, StudyTaskSummaryService tasks, CurrentActorProvider actor) {
        this.notes = notes;
        this.quiz = quiz;
        this.extract = extract;
        this.tasks = tasks;
        this.actor = actor;
    }

    // --- 3.1 Course Notes ---

    @GetMapping("/workspaces/{workspace}/notes")
    public ResponseEntity<ApiResponse<Map<String, List<NoteView>>>> listNotes(
            @PathVariable String workspace, HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", notes.list(owner(), workspace)), request);
    }

    @PostMapping("/workspaces/{workspace}/notes")
    @Idempotent(operation = "STUDY_NOTE_CREATE")
    public ResponseEntity<ApiResponse<NoteView>> createNote(@PathVariable String workspace,
            @Valid @RequestBody CreateNote input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.CREATED, notes.create(owner(), workspace, input.title(), input.body(),
                input.turnId(), input.citationIds(), input.cardId()), request);
    }

    @GetMapping("/notes/{id}")
    public ResponseEntity<ApiResponse<NoteView>> getNote(@PathVariable String id, HttpServletRequest request) {
        return reply(HttpStatus.OK, notes.get(owner(), id), request);
    }

    @PatchMapping("/notes/{id}")
    public ResponseEntity<ApiResponse<NoteView>> editNote(@PathVariable String id,
            @Valid @RequestBody EditNote input, HttpServletRequest request) {
        return reply(HttpStatus.OK, notes.update(owner(), id, input.version(), input.title(), input.body()), request);
    }

    @PostMapping("/notes/{id}/append")
    public ResponseEntity<ApiResponse<NoteView>> appendNote(@PathVariable String id,
            @Valid @RequestBody AppendNote input, HttpServletRequest request) {
        return reply(HttpStatus.OK, notes.append(owner(), id, input.version(), input.excerpt(),
                input.turnId(), input.citationIds(), input.cardId()), request);
    }

    @DeleteMapping("/notes/{id}")
    public ResponseEntity<Void> deleteNote(@PathVariable String id, @RequestParam @Min(1) long expectedVersion) {
        notes.delete(owner(), id, expectedVersion);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/notes/{id}/export")
    @Idempotent(operation = "STUDY_NOTE_EXPORT")
    public ResponseEntity<ApiResponse<ExportView>> exportNote(@PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.CREATED, notes.exportMarkdown(owner(), id), request);
    }

    // --- 3.2 Course Quiz ---

    @GetMapping("/workspaces/{workspace}/quiz-jobs")
    public ResponseEntity<ApiResponse<Map<String, List<QuizJobView>>>> listQuizJobs(
            @PathVariable String workspace, HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", quiz.listJobs(owner(), workspace)), request);
    }

    @PostMapping("/workspaces/{workspace}/quiz-jobs")
    @Idempotent(operation = "STUDY_QUIZ_CREATE")
    public ResponseEntity<ApiResponse<QuizJobView>> createQuizJob(@PathVariable String workspace,
            @Valid @RequestBody CreateQuiz input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.ACCEPTED, quiz.create(owner(), workspace, input.cards(), input.mediaIds(),
                input.count()), request);
    }

    @GetMapping("/quiz-jobs/{id}")
    public ResponseEntity<ApiResponse<QuizJobView>> getQuizJob(@PathVariable String id, HttpServletRequest request) {
        return reply(HttpStatus.OK, quiz.getJob(owner(), id), request);
    }

    @GetMapping("/workspaces/{workspace}/quiz-items")
    public ResponseEntity<ApiResponse<Map<String, List<QuizItemView>>>> listQuizItems(
            @PathVariable String workspace, @RequestParam(defaultValue = "false") boolean wrongOnly,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", quiz.listItems(owner(), workspace, wrongOnly)), request);
    }

    @PostMapping("/quiz-items/{id}/attempts")
    @Idempotent(operation = "STUDY_QUIZ_ATTEMPT")
    public ResponseEntity<ApiResponse<QuizAttemptView>> submitAttempt(@PathVariable String id,
            @Valid @RequestBody SubmitAttempt input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.CREATED, quiz.submitAttempt(owner(), id, input.selectedOption()), request);
    }

    @GetMapping("/workspaces/{workspace}/quiz-attempts")
    public ResponseEntity<ApiResponse<Map<String, List<QuizAttemptView>>>> listAttempts(
            @PathVariable String workspace, @RequestParam(defaultValue = "false") boolean wrongOnly,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", quiz.listAttempts(owner(), workspace, wrongOnly)), request);
    }

    // --- 3.3 Wiki Extraction & Candidates ---

    @GetMapping("/workspaces/{workspace}/wiki-extract-jobs")
    public ResponseEntity<ApiResponse<Map<String, List<ExtractJobView>>>> listExtractJobs(
            @PathVariable String workspace, HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", extract.listJobs(owner(), workspace)), request);
    }

    @PostMapping("/workspaces/{workspace}/wiki-extract-jobs")
    @Idempotent(operation = "STUDY_EXTRACT_CREATE")
    public ResponseEntity<ApiResponse<ExtractJobView>> createExtractJob(@PathVariable String workspace,
            @Valid @RequestBody CreateExtract input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.ACCEPTED, extract.createOrReuse(owner(), workspace, input.mediaId()), request);
    }

    @GetMapping("/wiki-extract-jobs/{id}")
    public ResponseEntity<ApiResponse<ExtractDetailView>> getExtractJob(@PathVariable String id,
            HttpServletRequest request) {
        return reply(HttpStatus.OK, new ExtractDetailView(extract.getJob(owner(), id),
                extract.listCandidates(owner(), id)), request);
    }

    @PostMapping("/extract-candidates/{id}/accept")
    @Idempotent(operation = "WIKI_CANDIDATE_ACCEPT")
    public ResponseEntity<ApiResponse<Card>> acceptCandidate(@PathVariable String id,
            @RequestBody(required = false) AcceptCandidate input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        String kind = input == null ? null : input.kind();
        String title = input == null ? null : input.title();
        String body = input == null ? null : input.body();
        return reply(HttpStatus.CREATED, extract.acceptCandidate(owner(), id, kind, title, body), request);
    }

    @PostMapping("/extract-candidates/{id}/merge")
    @Idempotent(operation = "WIKI_CANDIDATE_MERGE")
    public ResponseEntity<ApiResponse<Card>> mergeCandidate(@PathVariable String id,
            @Valid @RequestBody MergeCandidate input, @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        requireKey(key);
        return reply(HttpStatus.OK, extract.mergeCandidate(owner(), id, input.targetCardId(),
                input.expectedVersion(), input.appendBody()), request);
    }

    @PostMapping("/extract-candidates/{id}/ignore")
    public ResponseEntity<Void> ignoreCandidate(@PathVariable String id) {
        extract.ignoreCandidate(owner(), id);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    // --- Step 4 Task Popover Summary ---

    @GetMapping("/tasks/summary")
    public ResponseEntity<ApiResponse<Map<String, List<TaskItem>>>> taskSummary(HttpServletRequest request) {
        return reply(HttpStatus.OK, Map.of("items", tasks.listRecent(owner())), request);
    }

    private String owner() { return actor.requireCurrentActor().ownerId(); }

    private static void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw new StudyApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "缺少 Idempotency-Key");
        }
    }

    private static <T> ResponseEntity<ApiResponse<T>> reply(HttpStatus status, T data, HttpServletRequest request) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new ApiResponse<>(data, TraceIdFilter.traceId(request)));
    }

    public record CreateNote(@NotBlank @Size(max = 255) String title, @Size(max = 60000) String body,
            @Size(max = 128) String turnId, List<@Size(max = 128) String> citationIds,
            @Size(max = 64) String cardId) { }
    public record EditNote(@Min(1) long version, @NotBlank @Size(max = 255) String title,
            @Size(max = 60000) String body) { }
    public record AppendNote(@Min(1) long version, @Size(max = 6000) String excerpt,
            @Size(max = 128) String turnId, List<@Size(max = 128) String> citationIds,
            @Size(max = 64) String cardId) { }
    public record CreateQuiz(List<@Valid CardVersion> cards, List<@Size(max = 128) String> mediaIds,
            @Min(1) @Max(10) Integer count) { }
    public record SubmitAttempt(@NotBlank @Size(max = 16) String selectedOption) { }
    public record CreateExtract(@NotBlank @Size(max = 128) String mediaId) { }
    public record AcceptCandidate(@Size(max = 16) String kind, @Size(max = 255) String title,
            @Size(max = 6000) String body) { }
    public record MergeCandidate(@NotBlank @Size(max = 64) String targetCardId, @Min(1) long expectedVersion,
            @Size(max = 6000) String appendBody) { }
    public record ExtractDetailView(ExtractJobView job, List<CandidateView> candidates) { }
}
