-- VedioAI publish domain V12: owner targets, frozen batches and row receipts.

CREATE TABLE `publish_target` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `target_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` VARCHAR(80) NOT NULL,
  `target_type` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'LOCAL_OUTBOX',
  `enabled` BOOLEAN NOT NULL DEFAULT TRUE,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_publish_target_uid` (`target_uid`),
  UNIQUE KEY `uk_publish_target_owner_name` (`owner_id`, `name`),
  CONSTRAINT `ck_publish_target_type` CHECK (`target_type` IN ('LOCAL_OUTBOX'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='publish destination';

CREATE TABLE `publish_batch` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `batch_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `target_id` BIGINT UNSIGNED NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `item_count` INT UNSIGNED NOT NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 2,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_until` DATETIME(3) NULL,
  `failure_message` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `finished_at` DATETIME(3) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_publish_batch_uid` (`batch_uid`),
  KEY `ix_publish_batch_claim` (`status`, `lease_until`, `id`),
  KEY `ix_publish_batch_owner` (`owner_id`, `created_at` DESC, `id` DESC),
  CONSTRAINT `fk_publish_batch_target` FOREIGN KEY (`target_id`) REFERENCES `publish_target` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_publish_batch_status` CHECK (`status` IN ('QUEUED','RUNNING','PARTIAL','SUCCEEDED','FAILED','UNKNOWN')),
  CONSTRAINT `ck_publish_batch_count` CHECK (`item_count` > 0 AND `max_attempts` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='publish batch';

CREATE TABLE `publish_item` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `batch_id` BIGINT UNSIGNED NOT NULL,
  `row_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `artifact_id` BIGINT UNSIGNED NOT NULL,
  `payload_json` JSON NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `remote_id` VARCHAR(255) NULL,
  `receipt_json` JSON NULL,
  `last_error` VARCHAR(512) NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `available_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_publish_item_row` (`batch_id`, `row_key`),
  KEY `ix_publish_item_status` (`batch_id`, `status`, `available_at`, `id`),
  CONSTRAINT `fk_publish_item_batch` FOREIGN KEY (`batch_id`) REFERENCES `publish_batch` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `fk_publish_item_artifact` FOREIGN KEY (`artifact_id`) REFERENCES `artifact` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_publish_item_status` CHECK (`status` IN ('PENDING','SENT','FAILED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='publish row receipt';