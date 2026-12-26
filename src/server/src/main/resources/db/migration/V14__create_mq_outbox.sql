-- Phase 2 V14: transactional outbox for RabbitMQ job messages.

CREATE TABLE `mq_outbox` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `event_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `exchange_name` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `routing_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload_json` JSON NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `next_run_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `last_error` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `sent_at` DATETIME(3) NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_mq_outbox_uid` (`event_uid`),
  KEY `ix_mq_outbox_pending` (`status`, `next_run_at`, `id`),
  CONSTRAINT `ck_mq_outbox_status` CHECK (`status` IN ('PENDING','SENT','DEAD'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='transactional outbox for RabbitMQ jobs';