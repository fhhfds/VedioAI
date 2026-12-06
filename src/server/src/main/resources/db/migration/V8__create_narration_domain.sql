-- VedioAI narration domain V8: script project, segments and async render jobs.

CREATE TABLE `narration_project` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `project_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `media_id` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'DRAFT',
  `revision` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `voice` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'doc',
  `speed` DECIMAL(4,2) NOT NULL DEFAULT 1.05,
  `ducking_db` SMALLINT NOT NULL DEFAULT -14,
  `script_source` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `script_note` VARCHAR(512) NULL,
  `script_error` VARCHAR(512) NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 2,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_until` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_narration_project_uid` (`project_uid`),
  UNIQUE KEY `uk_narration_project_owner_media` (`owner_id`, `media_id`),
  KEY `ix_narration_project_claim` (`status`, `lease_until`, `id`),
  CONSTRAINT `fk_narration_project_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_narration_project_status` CHECK (`status` IN ('DRAFT','QUEUED','GENERATING','READY','FAILED')),
  CONSTRAINT `ck_narration_project_voice` CHECK (`voice` IN ('doc','tech','film')),
  CONSTRAINT `ck_narration_project_speed` CHECK (`speed` BETWEEN 0.80 AND 1.40),
  CONSTRAINT `ck_narration_project_ducking` CHECK (`ducking_db` BETWEEN -24 AND -4)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='narration script project';

CREATE TABLE `narration_segment` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `project_id` BIGINT UNSIGNED NOT NULL,
  `segment_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `text` TEXT NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_narration_segment_uid` (`project_id`, `segment_uid`),
  KEY `ix_narration_segment_start` (`project_id`, `start_ms`),
  CONSTRAINT `fk_narration_segment_project` FOREIGN KEY (`project_id`) REFERENCES `narration_project` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_narration_segment_time` CHECK (`start_ms` < `end_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='narration script segment';

CREATE TABLE `narration_render` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `render_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `project_id` BIGINT UNSIGNED NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `project_revision` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `stage` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `segment_count` INT UNSIGNED NOT NULL,
  `snapshot_json` JSON NOT NULL,
  `object_key` VARCHAR(512) NULL,
  `size_bytes` BIGINT UNSIGNED NULL,
  `file_name` VARCHAR(255) NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 2,
  `execution_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_owner` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `lease_until` DATETIME(3) NULL,
  `failure_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `failure_message` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `finished_at` DATETIME(3) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_narration_render_uid` (`render_uid`),
  KEY `ix_narration_render_claim` (`status`, `lease_until`, `id`),
  KEY `ix_narration_render_owner` (`owner_id`, `created_at` DESC, `id` DESC),
  CONSTRAINT `fk_narration_render_project` FOREIGN KEY (`project_id`) REFERENCES `narration_project` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_narration_render_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_narration_render_status` CHECK (`status` IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  CONSTRAINT `ck_narration_render_stage` CHECK (`stage` IN ('QUEUED','TTS','MIXING','DONE','FAILED')),
  CONSTRAINT `ck_narration_render_count` CHECK (`segment_count` > 0 AND `max_attempts` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='async narration render job';