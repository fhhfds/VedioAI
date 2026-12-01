package com.vedioai.server.media.repository;

import java.util.List;

import com.vedioai.server.media.domain.PlaybackAsset;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MediaPlaybackRepository {

    private final JdbcTemplate jdbcTemplate;

    public MediaPlaybackRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public PlaybackStatus findStatus(String ownerId, String mediaId) {
        List<PlaybackStatus> rows = jdbcTemplate.query(
                """
                SELECT m.status, fa.id AS asset_id, fa.object_key, fa.actual_size_bytes
                FROM media m
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE m.media_uid = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> new PlaybackStatus(
                        rs.getString("status"),
                        rs.getObject("asset_id") == null ? null : rs.getLong("asset_id"),
                        rs.getString("object_key"),
                        rs.getObject("actual_size_bytes") == null
                                ? null : rs.getLong("actual_size_bytes")),
                mediaId,
                ownerId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public PlaybackAsset findTicketAsset(String ownerId, String mediaId, long fileAssetId) {
        List<PlaybackAsset> rows = jdbcTemplate.query(
                """
                SELECT fa.id, fa.object_key, fa.actual_size_bytes
                FROM media m
                JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE m.media_uid = ?
                  AND m.owner_id = ?
                  AND m.status = 'READY'
                  AND m.deleted_at IS NULL
                  AND fa.id = ?
                  AND fa.status IN ('REFERENCED','STORED')
                """,
                (rs, rowNum) -> new PlaybackAsset(
                        rs.getLong("id"),
                        rs.getString("object_key"),
                        rs.getLong("actual_size_bytes")),
                mediaId,
                ownerId,
                fileAssetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public record PlaybackStatus(
            String status,
            Long fileAssetId,
            String objectKey,
            Long sizeBytes) {
    }
}