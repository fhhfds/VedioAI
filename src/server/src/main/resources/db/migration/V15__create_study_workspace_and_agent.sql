-- VedioAI Phase 3A V15: study workspaces, media indexing, multi-turn agent threads/turns/messages,
-- and unified AI token usage governance ledger.

CREATE TABLE `study_workspace` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `workspace_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API workspaceId',
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `name` VARCHAR(120) NOT NULL,
  `category` VARCHAR(64) NOT NULL DEFAULT '',
  `source_local_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL COMMENT 'idempotent localStorage import key',
  `legacy_links_json` JSON NULL COMMENT 'validated legacy analysis_run.run_uid array',
  `version` BIGINT UNSIGNED NOT NULL DEFAULT 1,
  `archived_at` DATETIME(3) NULL DEFAULT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_workspace_uid` (`workspace_uid`),
  UNIQUE KEY `uk_study_workspace_local_key` (`owner_id`, `source_local_key`),
  KEY `ix_study_workspace_owner` (`owner_id`, `archived_at`, `updated_at` DESC, `id` DESC),
  CONSTRAINT `ck_study_workspace_version` CHECK (`version` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='study course workspace';

CREATE TABLE `study_workspace_media` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `sort_order` INT UNSIGNED NOT NULL DEFAULT 0,
  `added_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_ws_media` (`workspace_id`, `media_id`),
  KEY `ix_study_ws_media_order` (`workspace_id`, `sort_order`, `id`),
  KEY `ix_study_ws_media_media` (`media_id`),
  CONSTRAINT `fk_study_ws_media_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `fk_study_ws_media_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='workspace media membership';

CREATE TABLE `study_media_index` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `index_job_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API indexJobId',
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `index_version` INT UNSIGNED NOT NULL,
  `is_active` TINYINT(1) NULL DEFAULT NULL COMMENT '1 for active READY version, NULL otherwise',
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `stage` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'QUEUED',
  `transcript_version` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `transcript_granularity` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'NONE',
  `embedding_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `embedding_dimension` INT UNSIGNED NOT NULL,
  `chunk_count` INT UNSIGNED NOT NULL DEFAULT 0,
  `failure_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `failure_message` VARCHAR(512) NULL DEFAULT NULL,
  `attempt_no` INT UNSIGNED NOT NULL DEFAULT 0,
  `max_attempts` SMALLINT UNSIGNED NOT NULL DEFAULT 3,
  `execution_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `lease_owner` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `lease_until` DATETIME(3) NULL DEFAULT NULL,
  `next_attempt_at` DATETIME(3) NULL DEFAULT NULL,
  `mq_event_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `started_at` DATETIME(3) NULL DEFAULT NULL,
  `indexed_at` DATETIME(3) NULL DEFAULT NULL,
  `finished_at` DATETIME(3) NULL DEFAULT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_index_job_uid` (`index_job_uid`),
  UNIQUE KEY `uk_study_index_media_ver` (`media_id`, `index_version`),
  UNIQUE KEY `uk_study_index_active` (`media_id`, `is_active`),
  KEY `ix_study_index_owner_media` (`owner_id`, `media_id`, `index_version` DESC),
  KEY `ix_study_index_claim` (`status`, `next_attempt_at`, `lease_until`, `id`),
  CONSTRAINT `fk_study_index_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_study_index_status` CHECK (`status` IN ('QUEUED','RUNNING','READY','FAILED','DELETED')),
  CONSTRAINT `ck_study_index_stage` CHECK (`stage` IN ('QUEUED','TRANSCRIBING','CHUNKING','EMBEDDING','VERIFYING','DONE','FAILED','DELETED')),
  CONSTRAINT `ck_study_index_active` CHECK (`is_active` IS NULL OR `is_active` = 1),
  CONSTRAINT `ck_study_index_granularity` CHECK (`transcript_granularity` IN ('NONE','SEGMENT','COARSE')),
  CONSTRAINT `ck_study_index_attempt` CHECK (`max_attempts` > 0 AND `index_version` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='versioned study vector index job per media';

CREATE TABLE `study_index_chunk` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `chunk_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'chk_<mediaId>_<indexVersion>_<chunkNo>',
  `media_index_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `index_version` INT UNSIGNED NOT NULL,
  `chunk_no` INT UNSIGNED NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `segment_start_seq` INT UNSIGNED NOT NULL DEFAULT 0,
  `segment_end_seq` INT UNSIGNED NOT NULL DEFAULT 0,
  `granularity` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'SEGMENT',
  `chunk_text` TEXT NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_chunk_uid` (`chunk_uid`),
  UNIQUE KEY `uk_study_chunk_idx_no` (`media_index_id`, `chunk_no`),
  KEY `ix_study_chunk_media_ver_no` (`media_id`, `index_version`, `chunk_no`),
  KEY `ix_study_chunk_owner_media` (`owner_id`, `media_id`, `index_version`),
  CONSTRAINT `fk_study_chunk_index` FOREIGN KEY (`media_index_id`) REFERENCES `study_media_index` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `fk_study_chunk_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `ck_study_chunk_time` CHECK (`start_ms` <= `end_ms`),
  CONSTRAINT `ck_study_chunk_gran` CHECK (`granularity` IN ('SEGMENT','COARSE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='authoritative transcript chunks for study retrieval';

CREATE TABLE `study_thread` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `thread_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API threadId',
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `title` VARCHAR(160) NOT NULL,
  `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_thread_uid` (`thread_uid`),
  KEY `ix_study_thread_ws` (`workspace_id`, `updated_at` DESC, `id` DESC),
  KEY `ix_study_thread_owner` (`owner_id`, `id`),
  CONSTRAINT `fk_study_thread_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='study Q&A thread';

CREATE TABLE `study_turn` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `turn_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API turnId',
  `thread_id` BIGINT UNSIGNED NOT NULL,
  `workspace_id` BIGINT UNSIGNED NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `request_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `request_hash` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `question` TEXT NOT NULL,
  `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `scope_media_ids_json` JSON NOT NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'RUNNING',
  `active_slot` TINYINT(1) NULL DEFAULT 1 COMMENT '1 while RUNNING, NULL on terminal status',
  `evidence_status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `answer_text` LONGTEXT NULL,
  `citations_json` JSON NULL,
  `tool_steps_json` JSON NULL,
  `usage_json` JSON NULL,
  `failure_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `failure_message` VARCHAR(512) NULL DEFAULT NULL,
  `cancel_requested` TINYINT(1) NOT NULL DEFAULT 0,
  `deadline_at` DATETIME(3) NOT NULL,
  `finished_at` DATETIME(3) NULL DEFAULT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_turn_uid` (`turn_uid`),
  UNIQUE KEY `uk_study_turn_idempotency` (`owner_id`, `thread_id`, `request_key`),
  UNIQUE KEY `uk_study_turn_active` (`thread_id`, `active_slot`),
  KEY `ix_study_turn_thread` (`thread_id`, `id`),
  KEY `ix_study_turn_deadline` (`status`, `deadline_at`, `id`),
  CONSTRAINT `fk_study_turn_thread` FOREIGN KEY (`thread_id`) REFERENCES `study_thread` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `fk_study_turn_ws` FOREIGN KEY (`workspace_id`) REFERENCES `study_workspace` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_study_turn_status` CHECK (`status` IN ('RUNNING','COMPLETED','FAILED','CANCELLED','UNKNOWN')),
  CONSTRAINT `ck_study_turn_active` CHECK ((`status` = 'RUNNING' AND `active_slot` = 1) OR (`status` <> 'RUNNING' AND `active_slot` IS NULL)),
  CONSTRAINT `ck_study_turn_evidence` CHECK (`evidence_status` IN ('PENDING','VERIFIED','INSUFFICIENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='durable study Q&A turn';

CREATE TABLE `study_message` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `thread_id` BIGINT UNSIGNED NOT NULL,
  `turn_id` BIGINT UNSIGNED NOT NULL,
  `role` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `content` LONGTEXT NOT NULL,
  `citations_json` JSON NULL,
  `tool_steps_json` JSON NULL,
  `usage_json` JSON NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_study_message_turn_role` (`turn_id`, `role`),
  KEY `ix_study_message_thread` (`thread_id`, `id`),
  CONSTRAINT `fk_study_message_thread` FOREIGN KEY (`thread_id`) REFERENCES `study_thread` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `fk_study_message_turn` FOREIGN KEY (`turn_id`) REFERENCES `study_turn` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_study_message_role` CHECK (`role` IN ('USER','ASSISTANT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='study Q&A message history';

CREATE TABLE `ai_token_usage` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `call_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `ref_type` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `ref_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `scenario` VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `provider` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `quota_group` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `config_version` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'RESERVED',
  `reserved_tokens` INT UNSIGNED NOT NULL DEFAULT 0,
  `input_tokens` INT UNSIGNED NULL DEFAULT NULL,
  `output_tokens` INT UNSIGNED NULL DEFAULT NULL,
  `total_tokens` INT UNSIGNED NULL DEFAULT NULL,
  `usage_source` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'UNKNOWN',
  `latency_ms` INT UNSIGNED NULL DEFAULT NULL,
  `trace_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `error_code` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ai_usage_call_uid` (`call_uid`),
  KEY `ix_ai_usage_owner_day` (`owner_id`, `created_at`, `status`),
  KEY `ix_ai_usage_owner_inflight` (`owner_id`, `status`, `created_at`),
  KEY `ix_ai_usage_quota_inflight` (`quota_group`, `status`, `created_at`),
  KEY `ix_ai_usage_ref` (`ref_type`, `ref_uid`),
  CONSTRAINT `ck_ai_usage_status` CHECK (`status` IN ('RESERVED','SUCCEEDED','FAILED','CANCELLED','UNKNOWN')),
  CONSTRAINT `ck_ai_usage_source` CHECK (`usage_source` IN ('ACTUAL','ESTIMATED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI model call reservation and usage ledger';
