ALTER TABLE mq_outbox
  ADD COLUMN claim_token BIGINT UNSIGNED NOT NULL DEFAULT 0,
  ADD COLUMN claim_until DATETIME(3) NULL;

ALTER TABLE job ADD COLUMN mq_event_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;

ALTER TABLE analysis_run
  ADD COLUMN mq_event_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL;
ALTER TABLE narration_project
  ADD COLUMN mq_event_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL;
ALTER TABLE narration_render
  ADD COLUMN mq_event_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL;
ALTER TABLE publish_batch
  ADD COLUMN mq_event_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL;

CREATE TABLE task_idempotency (
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  operation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_key VARBINARY(128) NOT NULL,
  request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  response_status SMALLINT UNSIGNED NULL,
  response_body MEDIUMTEXT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (owner_id, operation, request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

UPDATE highlight_candidate_job
SET status = 'FAILED', stage = 'FAILED', failure_code = 'FEATURE_RETIRED',
    failure_message = '高光打点已下线', finished_at = UTC_TIMESTAMP(3), lease_until = NULL
WHERE status IN ('QUEUED', 'RUNNING');

UPDATE highlight_export
SET status = 'FAILED', stage = 'FAILED', failure_code = 'FEATURE_RETIRED',
    failure_message = '高光打点已下线', finished_at = UTC_TIMESTAMP(3),
    lease_until = NULL, lease_owner = NULL
WHERE status IN ('QUEUED', 'RUNNING');

UPDATE mq_outbox
SET status = 'DEAD', last_error = 'FEATURE_RETIRED'
WHERE status = 'PENDING'
  AND JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.jobType')) IN ('HIGHLIGHT_CANDIDATE', 'HIGHLIGHT_EXPORT');
