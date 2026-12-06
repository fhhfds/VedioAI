-- VedioAI highlight domain V7: manual highlight set, items and async export jobs.

CREATE TABLE `highlight_set` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `set_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `media_id` BIGINT UNSIGNED NOT NULL COMMENT 'source media internal id',
  `revision` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_highlight_set_uid` (`set_uid`),
  UNIQUE KEY `uk_highlight_set_owner_media` (`owner_id`, `media_id`),
  CONSTRAINT `fk_highlight_set_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='manual highlight set';

CREATE TABLE `highlight_item` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `set_id` BIGINT UNSIGNED NOT NULL,
  `item_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `title` VARCHAR(120) NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'ACCEPTED',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_highlight_item_uid` (`set_id`, `item_uid`),
  KEY `ix_highlight_item_set_start` (`set_id`, `start_ms`),
  CONSTRAINT `fk_highlight_item_set` FOREIGN KEY (`set_id`) REFERENCES `highlight_set` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_highlight_item_time` CHECK (`start_ms` < `end_ms`),
  CONSTRAINT `ck_highlight_item_status` CHECK (`status` IN ('ACCEPTED','PENDING','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='manual highlight item';

CREATE TABLE `highlight_export` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `export_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `set_id` BIGINT UNSIGNED NOT NULL,
  `set_revision` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `stage` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `item_count` INT UNSIGNED NOT NULL,
  `snapshot_json` JSON NOT NULL COMMENT 'accepted items frozen at submission',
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
  UNIQUE KEY `uk_highlight_export_uid` (`export_uid`),
  KEY `ix_highlight_export_claim` (`status`, `lease_until`, `id`),
  KEY `ix_highlight_export_owner` (`owner_id`, `created_at` DESC, `id` DESC),
  CONSTRAINT `fk_highlight_export_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `fk_highlight_export_set` FOREIGN KEY (`set_id`) REFERENCES `highlight_set` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_highlight_export_status` CHECK (`status` IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  CONSTRAINT `ck_highlight_export_stage` CHECK (`stage` IN ('QUEUED','RENDERING','PACKAGING','DONE','FAILED')),
  CONSTRAINT `ck_highlight_export_count` CHECK (`item_count` > 0 AND `max_attempts` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='async highlight export job';