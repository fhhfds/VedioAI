package com.vedioai.server.artifact.service;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Registers exports created before the artifact table existed.
 * Inserts are idempotent by (source_type, source_uid).
 */
@Component
public class ArtifactBackfill {

    private static final Logger log = LoggerFactory.getLogger(ArtifactBackfill.class);

    private final JdbcTemplate jdbcTemplate;
    private final ArtifactService artifactService;

    public ArtifactBackfill(JdbcTemplate jdbcTemplate, ArtifactService artifactService) {
        this.jdbcTemplate = jdbcTemplate;
        this.artifactService = artifactService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        backfillHighlights();
        backfillNarrations();
    }

    private void backfillHighlights() {
        List<ExportRow> rows = jdbcTemplate.query(
                """
                SELECT owner_id, media_id, export_uid, object_key, size_bytes, file_name
                FROM highlight_export
                WHERE status = 'SUCCEEDED' AND object_key IS NOT NULL
                  AND size_bytes IS NOT NULL
                """,
                (rs, rowNum) -> new ExportRow(
                        rs.getString("owner_id"),
                        rs.getLong("media_id"),
                        rs.getString("export_uid"),
                        rs.getString("object_key"),
                        rs.getLong("size_bytes"),
                        rs.getString("file_name")));
        for (ExportRow row : rows) {
            register(row, "HIGHLIGHT_ZIP", "HIGHLIGHT_EXPORT", "application/zip",
                    row.uid() + ".zip");
        }
    }

    private void backfillNarrations() {
        List<ExportRow> rows = jdbcTemplate.query(
                """
                SELECT owner_id, media_id, render_uid AS export_uid,
                       object_key, size_bytes, file_name
                FROM narration_render
                WHERE status = 'SUCCEEDED' AND object_key IS NOT NULL
                  AND size_bytes IS NOT NULL
                """,
                (rs, rowNum) -> new ExportRow(
                        rs.getString("owner_id"),
                        rs.getLong("media_id"),
                        rs.getString("export_uid"),
                        rs.getString("object_key"),
                        rs.getLong("size_bytes"),
                        rs.getString("file_name")));
        for (ExportRow row : rows) {
            register(row, "NARRATION_MP4", "NARRATION_RENDER", "video/mp4",
                    row.uid() + ".mp4");
        }
    }

    private void register(
            ExportRow row,
            String kind,
            String sourceType,
            String contentType,
            String fallbackName) {

        try {
            artifactService.register(
                    row.ownerId(),
                    row.mediaId(),
                    kind,
                    sourceType,
                    row.uid(),
                    row.objectKey(),
                    contentType,
                    row.fileName() == null ? fallbackName : row.fileName(),
                    row.sizeBytes());
        } catch (RuntimeException exception) {
            log.warn("artifact_backfill_failed sourceType={} sourceUid={}",
                    sourceType, row.uid());
        }
    }

    private record ExportRow(
            String ownerId,
            long mediaId,
            String uid,
            String objectKey,
            long sizeBytes,
            String fileName) {
    }
}