CREATE TABLE wiki_card (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  card_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  turn_id BIGINT UNSIGNED NOT NULL,
  kind VARCHAR(16) NOT NULL,
  title VARCHAR(255) NOT NULL,
  body TEXT NOT NULL,
  version BIGINT UNSIGNED NOT NULL DEFAULT 1,
  manually_edited BOOLEAN NOT NULL DEFAULT FALSE,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT ck_wiki_card_kind CHECK (kind IN ('CONCEPT','FORMULA','PITFALL','EXAMPLE')),
  CONSTRAINT fk_wiki_card_workspace FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT fk_wiki_card_turn FOREIGN KEY (turn_id) REFERENCES study_turn(id),
  KEY ix_wiki_workspace_cards (workspace_id, owner_id, updated_at DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE wiki_card_anchor (
  card_id BIGINT UNSIGNED NOT NULL,
  evidence_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  media_id BIGINT UNSIGNED NOT NULL,
  sort_order INT UNSIGNED NOT NULL,
  citation_json JSON NOT NULL,
  PRIMARY KEY (card_id, evidence_id),
  CONSTRAINT fk_wiki_anchor_card FOREIGN KEY (card_id) REFERENCES wiki_card(id) ON DELETE CASCADE,
  CONSTRAINT fk_wiki_anchor_media FOREIGN KEY (media_id) REFERENCES media(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE study_audio_job (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  job_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  sources_json JSON NOT NULL,
  voice_id VARCHAR(128) NOT NULL,
  speed DECIMAL(4,2) NOT NULL,
  tts_model VARCHAR(128) NOT NULL,
  chat_model VARCHAR(128) NOT NULL,
  script_text TEXT NULL,
  version BIGINT UNSIGNED NOT NULL DEFAULT 1,
  confirmed_json JSON NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'SCRIPT_QUEUED',
  attempt_no INT UNSIGNED NOT NULL DEFAULT 0,
  fence_token BIGINT UNSIGNED NOT NULL DEFAULT 0,
  lease_until DATETIME(3) NULL,
  next_attempt_at DATETIME(3) NULL,
  artifact_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  pending_object_key VARCHAR(512) NULL,
  failure_code VARCHAR(64) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_study_audio_workspace FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT ck_study_audio_status CHECK (status IN ('SCRIPT_QUEUED','SCRIPT_RUNNING','DRAFT','RENDER_QUEUED',
    'RENDER_RUNNING','COMPLETED','FAILED','UNKNOWN')),
  KEY ix_study_audio_queue (status, next_attempt_at, lease_until, id),
  KEY ix_study_audio_workspace (workspace_id, owner_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE artifact
  MODIFY media_id BIGINT UNSIGNED NULL,
  ADD workspace_id BIGINT UNSIGNED NULL,
  ADD CONSTRAINT fk_artifact_workspace FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  DROP CHECK ck_artifact_kind,
  ADD CONSTRAINT ck_artifact_kind CHECK (kind IN ('HIGHLIGHT_ZIP','NARRATION_MP4','SUBTITLE','EDL','AUDIO_MP3')),
  ADD CONSTRAINT ck_artifact_scope CHECK ((kind = 'AUDIO_MP3' AND workspace_id IS NOT NULL AND media_id IS NULL)
     OR (kind <> 'AUDIO_MP3' AND workspace_id IS NULL AND media_id IS NOT NULL)),
  ADD KEY ix_artifact_workspace (workspace_id, created_at DESC, id DESC);
