package com.vedioai.server.media.repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.dto.MediaFolderView;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MediaFolderRepository {

    private final JdbcTemplate jdbcTemplate;

    public MediaFolderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<MediaFolderView> listWithCounts(String ownerId) {
        return jdbcTemplate.query(
                """
                SELECT f.folder_uid, f.name, f.created_at, COUNT(m.id) AS media_count
                FROM media_folder f
                LEFT JOIN media m ON m.folder_id = f.id
                    AND m.status <> 'DELETED' AND m.deleted_at IS NULL
                WHERE f.owner_id = ?
                GROUP BY f.id, f.folder_uid, f.name, f.created_at
                ORDER BY f.created_at ASC, f.id ASC
                """,
                (rs, rowNum) -> new MediaFolderView(
                        rs.getString("folder_uid"),
                        rs.getString("name"),
                        rs.getLong("media_count"),
                        instant(rs.getTimestamp("created_at"))),
                ownerId);
    }

    public Optional<MediaFolderView> findView(String ownerId, String folderUid) {
        List<MediaFolderView> rows = jdbcTemplate.query(
                """
                SELECT f.folder_uid, f.name, f.created_at,
                       (SELECT COUNT(*) FROM media m
                        WHERE m.folder_id = f.id
                          AND m.status <> 'DELETED' AND m.deleted_at IS NULL) AS media_count
                FROM media_folder f
                WHERE f.owner_id = ? AND f.folder_uid = ?
                """,
                (rs, rowNum) -> new MediaFolderView(
                        rs.getString("folder_uid"),
                        rs.getString("name"),
                        rs.getLong("media_count"),
                        instant(rs.getTimestamp("created_at"))),
                ownerId,
                folderUid);
        return rows.stream().findFirst();
    }

    public long countUnfiled(String ownerId) {
        Long count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM media m
                WHERE m.owner_id = ? AND m.status <> 'DELETED' AND m.deleted_at IS NULL
                  AND m.folder_id IS NULL
                """,
                Long.class,
                ownerId);
        return count == null ? 0L : count;
    }

    public long countAll(String ownerId) {
        Long count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM media m
                WHERE m.owner_id = ? AND m.status <> 'DELETED' AND m.deleted_at IS NULL
                """,
                Long.class,
                ownerId);
        return count == null ? 0L : count;
    }

    public long countFolders(String ownerId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_folder WHERE owner_id = ?",
                Long.class,
                ownerId);
        return count == null ? 0L : count;
    }

    public Optional<Long> findFolderId(String ownerId, String folderUid) {
        List<Long> rows = jdbcTemplate.query(
                "SELECT id FROM media_folder WHERE owner_id = ? AND folder_uid = ?",
                (rs, rowNum) -> rs.getLong("id"),
                ownerId,
                folderUid);
        return rows.stream().findFirst();
    }

    public Optional<FolderRef> lockFolder(String ownerId, String folderUid) {
        return findFolder(ownerId, folderUid, "FOR UPDATE");
    }

    public Optional<FolderRef> shareFolder(String ownerId, String folderUid) {
        return findFolder(ownerId, folderUid, "FOR SHARE");
    }

    private Optional<FolderRef> findFolder(String ownerId, String folderUid, String lockClause) {
        List<FolderRef> rows = jdbcTemplate.query(
                "SELECT id, folder_uid, name FROM media_folder "
                        + "WHERE owner_id = ? AND folder_uid = ? " + lockClause,
                (rs, rowNum) -> new FolderRef(
                        rs.getLong("id"),
                        rs.getString("folder_uid"),
                        rs.getString("name")),
                ownerId,
                folderUid);
        return rows.stream().findFirst();
    }

    public void ensureGuard(String ownerId) {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) "
                        + "ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);
    }

    public void insertFolder(String ownerId, String folderUid, String name) {
        jdbcTemplate.update(
                "INSERT INTO media_folder (folder_uid, owner_id, name) VALUES (?, ?, ?)",
                folderUid,
                ownerId,
                name);
    }

    public int renameFolder(long id, String name) {
        return jdbcTemplate.update(
                """
                UPDATE media_folder
                SET name = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                name,
                id);
    }

    public List<String> mediaUidsInFolder(long folderId) {
        return jdbcTemplate.query(
                """
                SELECT media_uid FROM media
                WHERE folder_id = ? AND status <> 'DELETED' AND deleted_at IS NULL
                """,
                (rs, rowNum) -> rs.getString("media_uid"),
                folderId);
    }

    public int clearFolderFromMedia(long folderId) {
        return jdbcTemplate.update(
                """
                UPDATE media
                SET folder_id = NULL, updated_at = UTC_TIMESTAMP(3)
                WHERE folder_id = ?
                """,
                folderId);
    }

    public int deleteFolder(long id) {
        return jdbcTemplate.update("DELETE FROM media_folder WHERE id = ?", id);
    }

    public Optional<Long> lockMedia(String ownerId, String mediaUid) {
        List<Long> rows = jdbcTemplate.query(
                """
                SELECT id FROM media
                WHERE media_uid = ? AND owner_id = ? AND status <> 'DELETED' AND deleted_at IS NULL
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getLong("id"),
                mediaUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public void assignMediaFolder(long mediaId, Long folderId) {
        jdbcTemplate.update(
                """
                UPDATE media
                SET folder_id = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                folderId,
                mediaId);
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    public record FolderRef(long id, String folderUid, String name) {
    }
}