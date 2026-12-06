package com.vedioai.server.highlight.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.highlight.domain.HighlightItem;
import com.vedioai.server.highlight.domain.HighlightMedia;
import com.vedioai.server.highlight.dto.HighlightExportView;
import com.vedioai.server.highlight.dto.HighlightItemView;
import com.vedioai.server.highlight.dto.HighlightSetView;
import com.vedioai.server.highlight.exception.HighlightApiException;
import com.vedioai.server.highlight.repository.HighlightRepository;
import com.vedioai.server.highlight.repository.HighlightRepository.ExportRow;
import com.vedioai.server.highlight.repository.HighlightRepository.SetRow;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HighlightService {

    private static final int MAX_ITEMS = 100;
    private static final int MAX_TITLE_LENGTH = 120;
    private static final long END_TOLERANCE_MS = 1000;
    private static final long MAX_CLIP_MS = 600_000;
    private static final Set<String> STATUSES = Set.of("ACCEPTED", "PENDING", "REJECTED");
    private static final Pattern ITEM_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final HighlightRepository repository;
    private final ObjectMapper objectMapper;

    public HighlightService(HighlightRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public HighlightSetView get(String ownerId, String mediaId) {
        HighlightMedia media = requireMedia(ownerId, mediaId);
        SetRow set = repository.findSet(ownerId, media.id()).orElse(null);
        if (set == null) {
            return new HighlightSetView(media.mediaUid(), 0, List.of());
        }
        return new HighlightSetView(
                media.mediaUid(),
                set.revision(),
                repository.items(set.id()).stream().map(this::view).toList());
    }

    public HighlightSetView save(
            String ownerId,
            String mediaId,
            long expectedRevision,
            List<HighlightItem> requested) {

        HighlightMedia media = requireMedia(ownerId, mediaId);
        if (expectedRevision < 0) {
            throw invalid("expectedRevision 不能为负数");
        }
        List<HighlightItem> items = validate(media, requested);

        SetRow set = repository.findSet(ownerId, media.id()).orElse(null);
        if (set == null) {
            if (expectedRevision != 0) {
                throw conflict();
            }
            set = repository.ensureSet(ownerId, media.id());
        } else if (set.revision() != expectedRevision) {
            throw conflict();
        }

        long revision = repository.replaceItems(set.id(), expectedRevision, items);
        if (revision < 0) {
            throw conflict();
        }
        return new HighlightSetView(
                media.mediaUid(),
                revision,
                items.stream().map(this::view).toList());
    }

    @Transactional
    public HighlightExportView createExport(
            String ownerId,
            String mediaId,
            long expectedRevision) {

        HighlightMedia media = requireMedia(ownerId, mediaId);
        SetRow set = repository.findSet(ownerId, media.id())
                .orElseThrow(() -> invalid("还没有可导出的高光打点"));
        if (repository.lockRevision(set.id()) != expectedRevision) {
            throw conflict();
        }
        List<HighlightItem> accepted = repository.items(set.id()).stream()
                .filter(item -> "ACCEPTED".equals(item.status()))
                .toList();
        if (accepted.isEmpty()) {
            throw invalid("没有已采纳的高光片段");
        }
        try {
            String exportUid = repository.createExport(
                    ownerId,
                    media.id(),
                    set.id(),
                    set.revision(),
                    accepted.size(),
                    objectMapper.writeValueAsString(accepted),
                    "highlights-" + media.mediaUid() + ".zip");
            return view(repository.findExport(ownerId, exportUid).orElseThrow());
        } catch (Exception exception) {
            throw new IllegalStateException("unable to create highlight export", exception);
        }
    }

    public HighlightExportView getExport(String ownerId, String exportUid) {
        return view(findExport(ownerId, exportUid));
    }

    public ExportDownload download(String ownerId, String exportUid) {
        ExportRow row = findExport(ownerId, exportUid);
        if (!"SUCCEEDED".equals(row.status()) || row.objectKey() == null) {
            throw new HighlightApiException(
                    HttpStatus.CONFLICT, "EXPORT_NOT_READY", "导出尚未完成");
        }
        return new ExportDownload(
                row.objectKey(),
                row.sizeBytes() == null ? 0 : row.sizeBytes(),
                row.fileName() == null ? "highlights.zip" : row.fileName());
    }

    private ExportRow findExport(String ownerId, String exportUid) {
        return repository.findExport(ownerId, exportUid)
                .orElseThrow(() -> new HighlightApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "导出任务不存在"));
    }

    private HighlightMedia requireMedia(String ownerId, String mediaId) {
        return repository.findMedia(ownerId, mediaId)
                .orElseThrow(() -> new HighlightApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));
    }

    private List<HighlightItem> validate(
            HighlightMedia media,
            List<HighlightItem> requested) {

        if (requested == null) {
            return List.of();
        }
        if (requested.size() > MAX_ITEMS) {
            throw invalid("高光片段不能超过 " + MAX_ITEMS + " 条");
        }
        Set<String> ids = new HashSet<>();
        List<HighlightItem> items = new ArrayList<>(requested.size());
        for (HighlightItem item : requested) {
            if (item == null) {
                throw invalid("高光片段不能为空");
            }
            String itemId = item.itemId() == null ? "" : item.itemId().trim();
            if (!ITEM_ID.matcher(itemId).matches() || !ids.add(itemId)) {
                throw invalid("高光片段 ID 无效或重复");
            }
            if (item.startMs() < 0 || item.endMs() <= item.startMs()) {
                throw invalid("高光片段时间范围无效");
            }
            if (item.endMs() - item.startMs() > MAX_CLIP_MS) {
                throw invalid("单个高光片段不能超过 600 秒");
            }
            if (media.durationMs() > 0
                    && item.endMs() > media.durationMs() + END_TOLERANCE_MS) {
                throw invalid("高光片段超出素材时长");
            }
            String title = item.title() == null ? "" : item.title().trim();
            if (title.isEmpty() || title.length() > MAX_TITLE_LENGTH) {
                throw invalid("高光标题长度必须为 1–" + MAX_TITLE_LENGTH + " 个字符");
            }
            String status = item.status() == null ? "" : item.status().trim().toUpperCase();
            if (!STATUSES.contains(status)) {
                throw invalid("高光状态无效");
            }
            items.add(new HighlightItem(itemId, item.startMs(), item.endMs(), title, status));
        }
        items.sort((left, right) -> Long.compare(left.startMs(), right.startMs()));
        return items;
    }

    private HighlightItemView view(HighlightItem item) {
        return new HighlightItemView(
                item.itemId(),
                item.startMs(),
                item.endMs(),
                item.title(),
                item.status());
    }

    private HighlightExportView view(ExportRow row) {
        return new HighlightExportView(
                row.exportUid(),
                row.mediaUid(),
                row.revision(),
                row.status(),
                row.stage(),
                row.itemCount(),
                row.fileName(),
                row.sizeBytes(),
                row.failureCode(),
                row.failureMessage(),
                "SUCCEEDED".equals(row.status()) && row.objectKey() != null,
                row.createdAt(),
                row.updatedAt());
    }

    private static HighlightApiException invalid(String message) {
        return new HighlightApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", message);
    }

    private static HighlightApiException conflict() {
        return new HighlightApiException(
                HttpStatus.CONFLICT, "REVISION_CONFLICT", "高光打点已被其他页面修改，请刷新后重试");
    }

    public record ExportDownload(String objectKey, long sizeBytes, String fileName) {
    }
}