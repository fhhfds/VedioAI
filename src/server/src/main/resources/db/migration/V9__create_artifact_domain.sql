-- VedioAI artifact domain V9: unified export registry and retention cleanup.

CREATE TABLE `artifact` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `artifact_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `kind` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `source_type` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `source_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `object_key` VARCHAR(512) NOT NULL,
  `content_type` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `file_name` VARCHAR(255) NOT NULL,
  `size_bytes` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'READY',
  `version` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `retain_until` DATETIME(3) NULL,
  `cleanup_state` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'NONE',
  `cleanup_attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `cleanup_next_run_at` DATETIME(3) NULL,
  `cleanup_lease_until` DATETIME(3) NULL,
  `cleanup_error` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_artifact_uid` (`artifact_uid`),
  UNIQUE KEY `uk_artifact_source` (`source_type`, `source_uid`),
  KEY `ix_artifact_owner_time` (`owner_id`, `created_at` DESC, `id` DESC),
  KEY `ix_artifact_media` (`media_id`, `created_at` DESC),
  KEY `ix_artifact_cleanup` (`cleanup_state`, `cleanup_next_run_at`, `id`),
  CONSTRAINT `fk_artifact_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_artifact_kind` CHECK (`kind` IN ('HIGHLIGHT_ZIP','NARRATION_MP4','SUBTITLE','EDL')),
  CONSTRAINT `ck_artifact_status` CHECK (`status` IN ('READY','DELETED')),
  CONSTRAINT `ck_artifact_cleanup_state` CHECK (`cleanup_state` IN ('NONE','QUEUED','RUNNING','DONE','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='unified export artifact';

CREATE TABLE `artifact_ref` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `artifact_id` BIGINT UNSIGNED NOT NULL,
  `ref_type` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `ref_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `retain_until` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_artifact_ref` (`artifact_id`, `ref_type`, `ref_id`),
  KEY `ix_artifact_ref_active` (`artifact_id`, `retain_until`),
  CONSTRAINT `fk_artifact_ref_artifact` FOREIGN KEY (`artifact_id`) REFERENCES `artifact` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='artifact retention reference';