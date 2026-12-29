CREATE TABLE media_transcription_job (
  media_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  file_asset_id BIGINT UNSIGNED NOT NULL,
  asr_model VARCHAR(128) CHARACTER SET ascii NOT NULL,
  duration_ms BIGINT UNSIGNED NOT NULL,
  window_ms INT UNSIGNED NOT NULL,
  overlap_ms INT UNSIGNED NOT NULL,
  total_parts INT UNSIGNED NOT NULL,
  done_parts INT UNSIGNED NOT NULL DEFAULT 0,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  failure_code VARCHAR(48) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_transcription_job_media FOREIGN KEY (media_id) REFERENCES media(id) ON DELETE CASCADE,
  CONSTRAINT ck_transcription_job_status CHECK (status IN ('ACTIVE','READY','FAILED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE media_transcription_part (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  media_id BIGINT UNSIGNED NOT NULL,
  part_no INT UNSIGNED NOT NULL,
  start_ms BIGINT UNSIGNED NOT NULL,
  end_ms BIGINT UNSIGNED NOT NULL,
  extract_start_ms BIGINT UNSIGNED NOT NULL,
  extract_end_ms BIGINT UNSIGNED NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
  attempt_no INT UNSIGNED NOT NULL DEFAULT 0,
  fence_token BIGINT UNSIGNED NOT NULL DEFAULT 0,
  lease_until DATETIME(3) NULL,
  next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  request_id VARCHAR(64) NULL,
  provider_trace_id VARCHAR(128) NULL,
  billed_ms BIGINT UNSIGNED NULL,
  failure_code VARCHAR(48) NULL,
  result_json JSON NULL,
  UNIQUE KEY uk_transcription_part (media_id, part_no),
  KEY ix_transcription_part_due (status, next_attempt_at, id),
  KEY ix_transcription_part_lease (status, lease_until),
  CONSTRAINT fk_transcription_part_job FOREIGN KEY (media_id) REFERENCES media_transcription_job(media_id) ON DELETE CASCADE,
  CONSTRAINT ck_transcription_part_status CHECK (status IN ('QUEUED','RUNNING','SENDING','SUCCEEDED','FAILED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE study_media_index DROP CHECK ck_study_index_stage,
  ADD CONSTRAINT ck_study_index_stage CHECK (stage IN ('QUEUED','WAITING_TRANSCRIPT','TRANSCRIBING','CHUNKING','EMBEDDING','VERIFYING','DONE','FAILED','DELETED'));

ALTER TABLE analysis_run DROP CHECK ck_analysis_stage,
  ADD CONSTRAINT ck_analysis_stage CHECK (stage IN ('QUEUED','WAITING_TRANSCRIPT','CONTEXT','ANALYZING','DONE','FAILED'));
