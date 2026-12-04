-- VedioAI analysis domain V5: analysis runs, optional transcript and Q&A history.

CREATE TABLE `analysis_run` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `run_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API analysisId',
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `media_id` BIGINT UNSIGNED NOT NULL COMMENT 'source media internal id',
  `goal` VARCHAR(500) NOT NULL COMMENT 'user analysis goal',
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `stage` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `transcript` MEDIUMTEXT NULL COMMENT 'ASR transcript, null when unavailable',
  `report_json` JSON NULL COMMENT 'structured report + evidence',
  `failure_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `failure_message` VARCHAR(512) NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 3,
  `execution_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_owner` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `lease_until` DATETIME(3) NULL,
  `started_at` DATETIME(3) NULL,
  `finished_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_analysis_uid` (`run_uid`),
  KEY `ix_analysis_owner` (`owner_id`, `created_at` DESC, `id` DESC),
  KEY `ix_analysis_media` (`media_id`, `created_at` DESC, `id` DESC),
  KEY `ix_analysis_claim` (`status`, `lease_until`, `id`),
  CONSTRAINT `fk_analysis_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_analysis_status` CHECK (`status` IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  CONSTRAINT `ck_analysis_stage` CHECK (`stage` IN ('QUEUED','CONTEXT','ANALYZING','DONE','FAILED')),
  CONSTRAINT `ck_analysis_attempt` CHECK (`max_attempts` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='video analysis run';

CREATE TABLE `analysis_message` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `run_id` BIGINT UNSIGNED NOT NULL,
  `role` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `content` LONGTEXT NOT NULL,
  `evidence_json` JSON NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_analysis_message_run` (`run_id`, `id`),
  CONSTRAINT `fk_analysis_message_run` FOREIGN KEY (`run_id`) REFERENCES `analysis_run` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_analysis_message_role` CHECK (`role` IN ('USER','ASSISTANT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='analysis Q&A history';