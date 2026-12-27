CREATE TABLE `study_provider_quota_guard` (
  `provider` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `quota_group` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY (`provider`, `quota_group`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE `ai_token_usage`
  DROP INDEX `ix_ai_usage_quota_inflight`,
  ADD KEY `ix_ai_usage_quota_inflight` (`provider`, `quota_group`, `status`, `created_at`);
