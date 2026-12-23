-- VedioAI V13: timestamped ASR transcript source-of-truth, content-addressed TTS cache,
-- and artifact cleanup fencing token.

CREATE TABLE `media_transcript` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `media_id` BIGINT UNSIGNED NOT NULL COMMENT 'source media internal id',
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `asr_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `language` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `status` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `full_text` MEDIUMTEXT NULL,
  `segment_count` INT UNSIGNED NOT NULL DEFAULT 0,
  `duration_ms` BIGINT UNSIGNED NULL,
  `failure_message` VARCHAR(512) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_media_transcript_media` (`media_id`),
  KEY `ix_media_transcript_owner` (`owner_id`, `status`),
  CONSTRAINT `fk_media_transcript_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_media_transcript_status` CHECK (`status` IN ('PENDING','RUNNING','READY','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='reusable ASR transcript per media';

CREATE TABLE `media_transcript_segment` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `media_id` BIGINT UNSIGNED NOT NULL,
  `seq_no` INT UNSIGNED NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `text` TEXT NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_transcript_seg_media_seq` (`media_id`, `seq_no`),
  KEY `ix_transcript_seg_time` (`media_id`, `start_ms`, `end_ms`),
  CONSTRAINT `fk_transcript_seg_media` FOREIGN KEY (`media_id`) REFERENCES `media` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_transcript_seg_time` CHECK (`start_ms` <= `end_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='timestamped ASR transcript segment';

CREATE TABLE `tts_audio_cache` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `content_sha256` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tts_model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `voice` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `speed` DECIMAL(4,2) NOT NULL,
  `object_key` VARCHAR(512) NOT NULL,
  `size_bytes` BIGINT UNSIGNED NOT NULL,
  `duration_ms` BIGINT UNSIGNED NULL,
  `hit_count` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `last_hit_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tts_cache_hash` (`content_sha256`),
  KEY `ix_tts_cache_lru` (`last_hit_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='content-addressed TTS audio cache';

ALTER TABLE `artifact`
  ADD COLUMN `cleanup_fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER `cleanup_attempt_no`;
