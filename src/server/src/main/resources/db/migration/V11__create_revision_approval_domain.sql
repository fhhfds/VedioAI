-- VedioAI revision and approval V11: narration script revisions, highlight snapshots.

CREATE TABLE `narration_script_revision` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `revision_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `project_id` BIGINT UNSIGNED NOT NULL,
  `revision_no` INT UNSIGNED NOT NULL,
  `project_revision` BIGINT UNSIGNED NOT NULL,
  `voice` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `speed` DECIMAL(4,2) NOT NULL,
  `ducking_db` SMALLINT NOT NULL,
  `source` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
  `note` VARCHAR(512) NULL,
  `approval_status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
  `approved_at` DATETIME(3) NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_narration_revision_uid` (`revision_uid`),
  UNIQUE KEY `uk_narration_revision_no` (`project_id`, `revision_no`),
  KEY `ix_narration_revision_project` (`project_id`, `revision_no` DESC),
  CONSTRAINT `fk_narration_revision_project` FOREIGN KEY (`project_id`) REFERENCES `narration_project` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_narration_revision_approval` CHECK (`approval_status` IN ('PENDING','APPROVED','REVOKED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='immutable narration script revision';

CREATE TABLE `narration_script_revision_segment` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `revision_id` BIGINT UNSIGNED NOT NULL,
  `segment_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `text` TEXT NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_narration_revision_segment` (`revision_id`, `segment_uid`),
  KEY `ix_narration_revision_segment_start` (`revision_id`, `start_ms`),
  CONSTRAINT `fk_narration_revision_segment` FOREIGN KEY (`revision_id`) REFERENCES `narration_script_revision` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT,
  CONSTRAINT `ck_narration_revision_segment_time` CHECK (`start_ms` < `end_ms`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='narration revision segment snapshot';

CREATE TABLE `highlight_revision` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `revision_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `set_id` BIGINT UNSIGNED NOT NULL,
  `revision_no` INT UNSIGNED NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_highlight_revision_uid` (`revision_uid`),
  UNIQUE KEY `uk_highlight_revision_no` (`set_id`, `revision_no`),
  KEY `ix_highlight_revision_set` (`set_id`, `revision_no` DESC),
  CONSTRAINT `fk_highlight_revision_set` FOREIGN KEY (`set_id`) REFERENCES `highlight_set` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='immutable highlight set snapshot';

CREATE TABLE `highlight_revision_item` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `revision_id` BIGINT UNSIGNED NOT NULL,
  `item_uid` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `start_ms` BIGINT UNSIGNED NOT NULL,
  `end_ms` BIGINT UNSIGNED NOT NULL,
  `title` VARCHAR(120) NOT NULL,
  `status` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_highlight_revision_item` (`revision_id`, `item_uid`),
  KEY `ix_highlight_revision_item_start` (`revision_id`, `start_ms`),
  CONSTRAINT `fk_highlight_revision_item` FOREIGN KEY (`revision_id`) REFERENCES `highlight_revision` (`id`)
    ON DELETE CASCADE ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='highlight revision item snapshot';

ALTER TABLE `narration_render`
  ADD COLUMN `script_revision_id` BIGINT UNSIGNED NULL AFTER `project_revision`,
  ADD KEY `ix_narration_render_script_revision` (`script_revision_id`),
  ADD CONSTRAINT `fk_narration_render_script_revision`
    FOREIGN KEY (`script_revision_id`) REFERENCES `narration_script_revision` (`id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT;