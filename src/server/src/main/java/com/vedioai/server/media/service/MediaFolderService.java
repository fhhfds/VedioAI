package com.vedioai.server.media.service;

import java.util.List;
import java.util.UUID;

import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.media.dto.MediaFolderAssignmentView;
import com.vedioai.server.media.dto.MediaFolderListView;
import com.vedioai.server.media.dto.MediaFolderView;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.MediaFolderRepository;
import com.vedioai.server.media.repository.MediaFolderRepository.FolderRef;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MediaFolderService {

    private static final int MAX_NAME_CODE_POINTS = 80;
    private static final int MAX_FOLDERS_PER_OWNER = 200;

    private final MediaFolderRepository repository;
    private final LogicalCache logicalCache;

    public MediaFolderService(
            MediaFolderRepository repository,
            LogicalCache logicalCache) {

        this.repository = repository;
        this.logicalCache = logicalCache;
    }

    public MediaFolderListView list(String ownerId) {
        return new MediaFolderListView(
                repository.listWithCounts(ownerId),
                repository.countUnfiled(ownerId),
                repository.countAll(ownerId));
    }

    @Transactional
    public MediaFolderView create(String ownerId, String rawName) {
        String name = normalizeName(rawName);
        repository.ensureGuard(ownerId);
        if (repository.countFolders(ownerId) >= MAX_FOLDERS_PER_OWNER) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "FOLDER_LIMIT", "文件夹数量已达上限");
        }
        String folderUid = "fld_" + UUID.randomUUID().toString().replace("-", "");
        try {
            repository.insertFolder(ownerId, folderUid, name);
        } catch (DuplicateKeyException exception) {
            throw nameConflict();
        }
        return repository.findView(ownerId, folderUid)
                .orElseThrow(() -> new IllegalStateException("created media folder missing"));
    }

    @Transactional
    public MediaFolderView rename(String ownerId, String folderUid, String rawName) {
        String name = normalizeName(rawName);
        FolderRef folder = repository.lockFolder(ownerId, folderUid)
                .orElseThrow(this::folderNotFound);
        try {
            repository.renameFolder(folder.id(), name);
        } catch (DuplicateKeyException exception) {
            throw nameConflict();
        }
        evictFolderMediaDetails(ownerId, folder.id());
        return repository.findView(ownerId, folderUid)
                .orElseThrow(this::folderNotFound);
    }

    @Transactional
    public void delete(String ownerId, String folderUid) {
        FolderRef folder = repository.lockFolder(ownerId, folderUid)
                .orElseThrow(this::folderNotFound);
        evictFolderMediaDetails(ownerId, folder.id());
        repository.clearFolderFromMedia(folder.id());
        repository.deleteFolder(folder.id());
    }

    private void evictFolderMediaDetails(String ownerId, long folderId) {
        List<String> mediaUids = repository.mediaUidsInFolder(folderId);
        if (!mediaUids.isEmpty()) {
            logicalCache.evictAll(mediaUids.stream()
                    .map(mediaUid -> CacheKeys.mediaDetail(ownerId, mediaUid))
                    .toList());
        }
    }

    @Transactional
    public MediaFolderAssignmentView assign(String ownerId, String mediaId, String rawFolderId) {
        String folderUid = normalizeFolderId(rawFolderId);
        FolderRef folder = null;
        if (folderUid != null) {
            folder = repository.shareFolder(ownerId, folderUid)
                    .orElseThrow(this::folderNotFound);
        }
        long mediaRowId = repository.lockMedia(ownerId, mediaId)
                .orElseThrow(() -> new MediaApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));
        repository.assignMediaFolder(mediaRowId, folder == null ? null : folder.id());
        logicalCache.evict(CacheKeys.mediaDetail(ownerId, mediaId));
        return new MediaFolderAssignmentView(
                mediaId,
                folder == null ? null : folder.folderUid(),
                folder == null ? null : folder.name());
    }

    private String normalizeName(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "文件夹名称不能为空");
        }
        if (name.codePointCount(0, name.length()) > MAX_NAME_CODE_POINTS) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "文件夹名称最长 80 个字符");
        }
        for (int index = 0; index < name.length(); index++) {
            char value = name.charAt(index);
            if (value < 0x20 || value == 0x7F) {
                throw new MediaApiException(
                        HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "文件夹名称不合法");
            }
        }
        return name;
    }

    private static String normalizeFolderId(String rawFolderId) {
        if (rawFolderId == null) {
            return null;
        }
        String trimmed = rawFolderId.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private MediaApiException nameConflict() {
        return new MediaApiException(
                HttpStatus.CONFLICT, "FOLDER_NAME_CONFLICT", "文件夹名称已存在");
    }

    private MediaApiException folderNotFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "文件夹不存在");
    }
}