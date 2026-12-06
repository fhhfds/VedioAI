package com.vedioai.server.narration.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.narration.domain.NarrationMedia;
import com.vedioai.server.narration.domain.NarrationSegment;
import com.vedioai.server.narration.dto.NarrationProjectView;
import com.vedioai.server.narration.dto.NarrationRenderView;
import com.vedioai.server.narration.dto.NarrationSegmentView;
import com.vedioai.server.narration.exception.NarrationApiException;
import com.vedioai.server.narration.repository.NarrationRepository;
import com.vedioai.server.narration.repository.NarrationRepository.ProjectRow;
import com.vedioai.server.narration.repository.NarrationRepository.RenderRow;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NarrationService {

    private static final int MAX_SEGMENTS = 30;
    private static final int MAX_SEGMENT_CHARS = 1000;
    private static final long END_TOLERANCE_MS = 1000;
    private static final Set<String> VOICES = Set.of("doc", "tech", "film");
    private static final Pattern SEGMENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final NarrationRepository repository;
    private final ObjectMapper objectMapper;

    public NarrationService(NarrationRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public NarrationProjectView get(String ownerId, String mediaId) {
        NarrationMedia media = requireMedia(ownerId, mediaId);
        ProjectRow project = repository.findProject(ownerId, media.mediaUid()).orElse(null);
        return project == null ? null : view(project, ownerId);
    }

    public NarrationProjectView create(String ownerId, String mediaId) {
        NarrationMedia media = requireMedia(ownerId, mediaId);
        ProjectRow project = repository.ensureProject(ownerId, media.id());
        return view(project, ownerId);
    }

    public NarrationProjectView getById(String ownerId, String projectUid) {
        return view(requireProject(ownerId, projectUid), ownerId);
    }

    public NarrationProjectView generate(String ownerId, String projectUid) {
        requireProject(ownerId, projectUid);
        if (!repository.requestGeneration(ownerId, projectUid)) {
            throw new NarrationApiException(
                    HttpStatus.CONFLICT, "GENERATION_IN_PROGRESS", "脚本正在生成中");
        }
        return view(requireProject(ownerId, projectUid), ownerId);
    }

    public NarrationProjectView save(
            String ownerId,
            String projectUid,
            long expectedRevision,
            String voice,
            double speed,
            int duckingDb,
            List<NarrationSegment> requested) {

        ProjectRow project = requireProject(ownerId, projectUid);
        NarrationMedia media = requireMedia(ownerId, project.mediaUid());
        if ("QUEUED".equals(project.status()) || "GENERATING".equals(project.status())) {
            throw new NarrationApiException(
                    HttpStatus.CONFLICT, "GENERATION_IN_PROGRESS", "脚本正在生成中");
        }
        String checkedVoice = VOICES.contains(voice) ? voice : "doc";
        double checkedSpeed = Math.max(0.80, Math.min(1.40, speed));
        int checkedDucking = Math.max(-24, Math.min(-4, duckingDb));
        List<NarrationSegment> segments = validate(media, requested);
        String status = segments.isEmpty() ? "DRAFT" : "READY";
        long revision = repository.saveProject(
                repository.projectId(ownerId, projectUid),
                expectedRevision,
                checkedVoice,
                checkedSpeed,
                checkedDucking,
                segments,
                status);
        if (revision < 0) {
            throw conflict();
        }
        return view(requireProject(ownerId, projectUid), ownerId);
    }

    @Transactional
    public NarrationRenderView createRender(
            String ownerId,
            String projectUid,
            long expectedRevision) {

        ProjectRow project = requireProject(ownerId, projectUid);
        NarrationMedia media = requireMedia(ownerId, project.mediaUid());
        if (!"READY".equals(project.status())) {
            throw new NarrationApiException(
                    HttpStatus.CONFLICT, "SCRIPT_NOT_READY", "请先生成或保存解说脚本");
        }
        if (project.revision() != expectedRevision) {
            throw conflict();
        }
        List<NarrationSegment> segments = repository.segments(
                repository.projectId(ownerId, projectUid));
        if (segments.isEmpty()) {
            throw new NarrationApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "解说脚本不能为空");
        }
        try {
            String snapshot = objectMapper.writeValueAsString(Map.of(
                    "voice", project.voice(),
                    "speed", project.speed(),
                    "duckingDb", project.duckingDb(),
                    "segments", segments));
            String renderUid = repository.createRender(
                    ownerId,
                    repository.projectId(ownerId, projectUid),
                    media.id(),
                    project.revision(),
                    segments.size(),
                    snapshot,
                    "narration-" + media.mediaUid() + ".mp4");
            return view(repository.findRender(ownerId, renderUid).orElseThrow());
        } catch (NarrationApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("unable to create narration render", exception);
        }
    }

    public NarrationRenderView getRender(String ownerId, String renderUid) {
        return view(findRender(ownerId, renderUid));
    }

    public RenderDownload download(String ownerId, String renderUid) {
        RenderRow row = findRender(ownerId, renderUid);
        if (!"SUCCEEDED".equals(row.status()) || row.objectKey() == null) {
            throw new NarrationApiException(
                    HttpStatus.CONFLICT, "RENDER_NOT_READY", "解说成片尚未生成完成");
        }
        return new RenderDownload(
                row.objectKey(),
                row.sizeBytes() == null ? 0 : row.sizeBytes(),
                row.fileName() == null ? "narration.mp4" : row.fileName());
    }

    private List<NarrationSegment> validate(
            NarrationMedia media,
            List<NarrationSegment> requested) {

        if (requested == null) {
            return List.of();
        }
        if (requested.size() > MAX_SEGMENTS) {
            throw invalid("解说分段不能超过 " + MAX_SEGMENTS + " 条");
        }
        Set<String> ids = new HashSet<>();
        List<NarrationSegment> segments = new ArrayList<>(requested.size());
        for (NarrationSegment item : requested) {
            if (item == null) {
                throw invalid("解说分段不能为空");
            }
            String segmentId = item.segmentId() == null || item.segmentId().isBlank()
                    ? "nseg_" + java.util.UUID.randomUUID().toString().replace("-", "")
                    : item.segmentId().trim();
            if (!SEGMENT_ID.matcher(segmentId).matches() || !ids.add(segmentId)) {
                throw invalid("解说不分段 ID 无效或重复");
            }
            if (item.startMs() < 0 || item.endMs() <= item.startMs()) {
                throw invalid("解说片段时间范围无效");
            }
            if (media.durationMs() > 0
                    && item.endMs() > media.durationMs() + END_TOLERANCE_MS) {
                throw invalid("解说片段超出素材时长");
            }
            String text = item.text() == null ? "" : item.text().trim();
            if (text.isEmpty() || text.length() > MAX_SEGMENT_CHARS) {
                throw invalid("解说文案长度必须为 1–" + MAX_SEGMENT_CHARS + " 个字符");
            }
            segments.add(new NarrationSegment(segmentId, item.startMs(), item.endMs(), text));
        }
        segments.sort((left, right) -> Long.compare(left.startMs(), right.startMs()));
        return segments;
    }

    private NarrationMedia requireMedia(String ownerId, String mediaId) {
        return repository.findMedia(ownerId, mediaId)
                .orElseThrow(() -> new NarrationApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));
    }

    private ProjectRow requireProject(String ownerId, String projectUid) {
        return repository.findProjectByUid(ownerId, projectUid)
                .orElseThrow(() -> new NarrationApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "解说项目不存在"));
    }

    private RenderRow findRender(String ownerId, String renderUid) {
        return repository.findRender(ownerId, renderUid)
                .orElseThrow(() -> new NarrationApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "解说成片任务不存在"));
    }

    private NarrationProjectView view(ProjectRow project, String ownerId) {
        List<NarrationSegmentView> segments = repository.segments(
                        repository.projectId(ownerId, project.projectUid()))
                .stream()
                .map(item -> new NarrationSegmentView(
                        item.segmentId(), item.startMs(), item.endMs(), item.text()))
                .toList();
        return new NarrationProjectView(
                project.projectUid(),
                project.mediaUid(),
                project.status(),
                project.revision(),
                project.voice(),
                project.speed(),
                project.duckingDb(),
                project.scriptSource(),
                project.scriptNote(),
                project.scriptError(),
                segments,
                project.createdAt(),
                project.updatedAt());
    }

    private NarrationRenderView view(RenderRow row) {
        return new NarrationRenderView(
                row.renderUid(),
                row.projectUid(),
                row.mediaUid(),
                row.revision(),
                row.status(),
                row.stage(),
                row.segmentCount(),
                row.fileName(),
                row.sizeBytes(),
                row.failureCode(),
                row.failureMessage(),
                "SUCCEEDED".equals(row.status()) && row.objectKey() != null,
                row.createdAt(),
                row.updatedAt());
    }

    private static NarrationApiException invalid(String message) {
        return new NarrationApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", message);
    }

    private static NarrationApiException conflict() {
        return new NarrationApiException(
                HttpStatus.CONFLICT, "REVISION_CONFLICT", "解说脚本已被其他页面修改，请刷新后重试");
    }

    public record RenderDownload(String objectKey, long sizeBytes, String fileName) {
    }
}