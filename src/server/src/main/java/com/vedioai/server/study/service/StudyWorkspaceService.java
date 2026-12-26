package com.vedioai.server.study.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.study.dto.StudyDtos.ImportResult;
import com.vedioai.server.study.dto.StudyDtos.LegacyLink;
import com.vedioai.server.study.dto.StudyDtos.ThreadSummary;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceDetail;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceMember;
import com.vedioai.server.study.dto.StudyDtos.WorkspaceSummary;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.StudyThreadRepository;
import com.vedioai.server.study.repository.StudyWorkspaceRepository;
import com.vedioai.server.study.repository.StudyWorkspaceRepository.OwnedMedia;
import com.vedioai.server.study.repository.StudyWorkspaceRepository.WorkspaceRow;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudyWorkspaceService {

    private static final int MAX_MEMBERS_PER_WORKSPACE = 50;
    private static final int MAX_IMPORT_BATCH = 50;

    private final StudyWorkspaceRepository workspaceRepository;
    private final StudyThreadRepository threadRepository;
    private final StudyIndexService indexService;
    private final ObjectMapper objectMapper;

    public StudyWorkspaceService(
            StudyWorkspaceRepository workspaceRepository,
            StudyThreadRepository threadRepository,
            StudyIndexService indexService,
            ObjectMapper objectMapper) {

        this.workspaceRepository = workspaceRepository;
        this.threadRepository = threadRepository;
        this.indexService = indexService;
        this.objectMapper = objectMapper;
    }

    public List<WorkspaceSummary> list(String ownerId) {
        return workspaceRepository.listSummaries(ownerId);
    }

    public WorkspaceDetail get(String ownerId, String workspaceUid) {
        WorkspaceRow row = workspaceRepository.findActiveWorkspace(ownerId, workspaceUid)
                .orElseThrow(this::notFound);
        return buildDetail(ownerId, row);
    }

    @Transactional
    public WorkspaceDetail create(
            String ownerId,
            String name,
            String category,
            List<String> mediaIds) {

        String normalizedName = normalizeName(name);
        String normalizedCategory = normalizeCategory(category);
        List<String> uniqueMediaUids = deduplicateMediaIds(mediaIds);
        Map<String, OwnedMedia> owned = workspaceRepository.findOwnedMediaByUids(ownerId, uniqueMediaUids);
        if (owned.size() != uniqueMediaUids.size()) {
            throw new StudyApiException(
                    HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "包含不存在或无权访问的素材");
        }

        String workspaceUid = "sws_" + UUID.randomUUID().toString().replace("-", "");
        long workspaceId = workspaceRepository.insertWorkspace(
                workspaceUid, ownerId, normalizedName, normalizedCategory, null, null);
        List<Long> orderedMediaIds = uniqueMediaUids.stream()
                .map(uid -> owned.get(uid).id())
                .toList();
        workspaceRepository.replaceMembers(workspaceId, orderedMediaIds);

        for (String uid : uniqueMediaUids) {
            OwnedMedia media = owned.get(uid);
            if ("READY".equals(media.status())) {
                indexService.ensureIndexForReadyMedia(ownerId, media.id(), media.mediaUid());
            }
        }
        return get(ownerId, workspaceUid);
    }

    @Transactional
    public WorkspaceDetail update(
            String ownerId,
            String workspaceUid,
            String name,
            String category,
            List<String> mediaIds,
            Long expectedVersion) {

        if (expectedVersion == null || expectedVersion < 1) {
            throw new StudyApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "expectedVersion 必须为正整数");
        }
        String normalizedName = normalizeName(name);
        String normalizedCategory = normalizeCategory(category);
        List<String> uniqueMediaUids = deduplicateMediaIds(mediaIds);

        WorkspaceRow existing = workspaceRepository.findActiveWorkspace(ownerId, workspaceUid)
                .orElseThrow(this::notFound);
        Map<String, OwnedMedia> owned = workspaceRepository.findOwnedMediaByUids(ownerId, uniqueMediaUids);
        if (owned.size() != uniqueMediaUids.size()) {
            throw new StudyApiException(
                    HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "包含不存在或无权访问的素材");
        }

        int updated = workspaceRepository.updateWorkspaceOptimistic(
                existing.id(), ownerId, normalizedName, normalizedCategory, expectedVersion);
        if (updated != 1) {
            throw new StudyApiException(
                    HttpStatus.CONFLICT, "VERSION_CONFLICT", "课程版本已变化，请刷新后重试");
        }

        List<Long> orderedMediaIds = uniqueMediaUids.stream()
                .map(uid -> owned.get(uid).id())
                .toList();
        workspaceRepository.replaceMembers(existing.id(), orderedMediaIds);

        for (String uid : uniqueMediaUids) {
            OwnedMedia media = owned.get(uid);
            if ("READY".equals(media.status())) {
                indexService.ensureIndexForReadyMedia(ownerId, media.id(), media.mediaUid());
            }
        }
        return get(ownerId, workspaceUid);
    }

    @Transactional
    public void archive(String ownerId, String workspaceUid) {
        if (workspaceRepository.archiveWorkspace(ownerId, workspaceUid) != 1) {
            throw notFound();
        }
    }

    @Transactional
    public ImportResult importLocalWorkspaces(String ownerId, List<ImportItem> items) {
        if (items == null || items.isEmpty()) {
            return new ImportResult(List.of(), 0, 0);
        }
        if (items.size() > MAX_IMPORT_BATCH) {
            throw new StudyApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "单次最多导入 50 个本地工作区");
        }

        List<WorkspaceSummary> imported = new ArrayList<>();
        int skippedCount = 0;
        int filteredMediaCount = 0;
        Set<String> seenLocalKeys = new LinkedHashSet<>();

        for (ImportItem item : items) {
            if (item == null || item.localWorkspaceId() == null || item.localWorkspaceId().isBlank()) {
                throw new StudyApiException(
                        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "localWorkspaceId 不能为空");
            }
            String localKey = item.localWorkspaceId().trim();
            if (localKey.length() > 128 || !localKey.chars().allMatch(c -> c >= 0x20 && c <= 0x7E)) {
                throw new StudyApiException(
                        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "localWorkspaceId 格式不正确");
            }
            if (!seenLocalKeys.add(localKey)
                    || workspaceRepository.existsByOwnerAndLocalKey(ownerId, localKey)) {
                skippedCount++;
                continue;
            }

            String name = item.name() == null || item.name().trim().isEmpty()
                    ? "未命名课程"
                    : truncate(item.name().trim(), 120);
            String category = normalizeCategory(item.category());

            List<String> requestedMedia = deduplicateMediaIds(item.mediaIds());
            Map<String, OwnedMedia> ownedMedia = workspaceRepository.findOwnedMediaByUids(
                    ownerId, requestedMedia);
            List<OwnedMedia> validMedia = new ArrayList<>();
            for (String uid : requestedMedia) {
                OwnedMedia media = ownedMedia.get(uid);
                if (media != null) {
                    validMedia.add(media);
                } else {
                    filteredMediaCount++;
                }
            }

            List<String> requestedLegacy = deduplicateStrings(item.legacyAnalysisIds());
            List<String> validLegacy = workspaceRepository.filterOwnedAnalysisRunUids(
                    ownerId, requestedLegacy);
            String legacyJson = validLegacy.isEmpty() ? null : writeJson(validLegacy);

            String workspaceUid = "sws_" + UUID.randomUUID().toString().replace("-", "");
            long workspaceId;
            try {
                workspaceId = workspaceRepository.insertWorkspace(
                        workspaceUid, ownerId, name, category, localKey, legacyJson);
            } catch (DuplicateKeyException race) {
                skippedCount++;
                continue;
            }

            workspaceRepository.replaceMembers(
                    workspaceId,
                    validMedia.stream().map(OwnedMedia::id).toList());
            for (OwnedMedia media : validMedia) {
                if ("READY".equals(media.status())) {
                    indexService.ensureIndexForReadyMedia(ownerId, media.id(), media.mediaUid());
                }
            }
            workspaceRepository.findSummary(ownerId, workspaceUid).ifPresent(imported::add);
        }

        return new ImportResult(List.copyOf(imported), skippedCount, filteredMediaCount);
    }

    private WorkspaceDetail buildDetail(String ownerId, WorkspaceRow row) {
        List<WorkspaceMember> members = workspaceRepository.listMembers(row.id());
        List<ThreadSummary> threads = threadRepository.listThreads(ownerId, row.id());
        List<String> storedLegacyIds = readStringList(row.legacyLinksJson());
        List<LegacyLink> legacyLinks = workspaceRepository.findOwnedLegacyLinks(ownerId, storedLegacyIds);
        return new WorkspaceDetail(
                row.workspaceUid(),
                row.name(),
                row.category(),
                row.version(),
                members,
                threads,
                legacyLinks,
                row.createdAt(),
                row.updatedAt());
    }

    private StudyApiException notFound() {
        return new StudyApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "课程工作区不存在");
    }

    private static String normalizeName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 120) {
            throw new StudyApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "课程名称长度必须为 1–120 个字符");
        }
        return trimmed;
    }

    private static String normalizeCategory(String category) {
        if (category == null) {
            return "";
        }
        String trimmed = category.trim();
        if (trimmed.length() > 64) {
            throw new StudyApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "课程分类长度不能超过 64 个字符");
        }
        return trimmed;
    }

    private static List<String> deduplicateMediaIds(List<String> mediaIds) {
        List<String> unique = deduplicateStrings(mediaIds);
        if (unique.size() > MAX_MEMBERS_PER_WORKSPACE) {
            throw new StudyApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "单个课程最多关联 50 个素材");
        }
        return unique;
    }

    private static List<String> deduplicateStrings(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String value : input) {
            if (value != null && !value.isBlank()) {
                set.add(value.trim());
            }
        }
        return List.copyOf(set);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(
                    json,
                    objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception exception) {
            return List.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("unable to serialize study workspace json", exception);
        }
    }

    public record ImportItem(
            String localWorkspaceId,
            String name,
            String category,
            List<String> mediaIds,
            List<String> legacyAnalysisIds) {
    }
}
