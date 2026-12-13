-- VedioAI highlight candidate generation V10.

CREATE TABLE `highlight_candidate_job` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `job_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `stage` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `requested_count` INT UNSIGNED NOT NULL,
  `actual_count` INT UNSIGNED NOT NULL DEFAULT 0,
  `source` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `result_json` JSON NULL,
  `failure_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `failure_message` VARCHAR(512) NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 2,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_until` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `finished_at` DATETIME(3) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_highlight_candidate_job_uid` (`job_uid`),
  KEY `ix_highlight_candidate_claim` (`status`, `lease_until`, `id`),
  KEY `ix_highlight_candidate_owner` (`owner_id`, `created_at` DESC, `id` DESC),
  CONSTRAINT `fk_highlight_candidate_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_highlight_candidate_status` CHECK (`status` IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  CONSTRAINT `ck_highlight_candidate_stage` CHECK (`stage` IN ('QUEUED','ANALYZING','GENERATING','DONE','FAILED')),
  CONSTRAINT `ck_highlight_candidate_count` CHECK (`requested_count` BETWEEN 1 AND 10 AND `max_attempts` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI highlight candidate job';