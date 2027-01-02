-- VedioAI Phase 4B V17: course notes, markdown artifacts, quizzes, wiki extraction candidates,
-- and directed wiki card relations.

ALTER TABLE wiki_card
  MODIFY turn_id BIGINT UNSIGNED NULL,
  ADD COLUMN source_media_id BIGINT UNSIGNED NULL AFTER turn_id,
  ADD CONSTRAINT fk_wiki_card_source_media FOREIGN KEY (source_media_id) REFERENCES media(id) ON DELETE SET NULL;

ALTER TABLE artifact
  DROP CHECK ck_artifact_kind,
  DROP CHECK ck_artifact_scope,
  ADD CONSTRAINT ck_artifact_kind CHECK (kind IN ('HIGHLIGHT_ZIP','NARRATION_MP4','SUBTITLE','EDL','AUDIO_MP3','STUDY_NOTE_MD')),
  ADD CONSTRAINT ck_artifact_scope CHECK ((kind IN ('AUDIO_MP3','STUDY_NOTE_MD') AND workspace_id IS NOT NULL AND media_id IS NULL)
     OR (kind NOT IN ('AUDIO_MP3','STUDY_NOTE_MD') AND workspace_id IS NULL AND media_id IS NOT NULL));

CREATE TABLE study_note (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  note_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  title VARCHAR(255) NOT NULL,
  body LONGTEXT NOT NULL,
  version BIGINT UNSIGNED NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_study_note_workspace FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT ck_study_note_version CHECK (version > 0),
  KEY ix_study_note_workspace (workspace_id, owner_id, updated_at DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE study_note_anchor (
  note_id BIGINT UNSIGNED NOT NULL,
  evidence_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  media_id BIGINT UNSIGNED NOT NULL,
  sort_order INT UNSIGNED NOT NULL,
  citation_json JSON NOT NULL,
  PRIMARY KEY (note_id, evidence_id),
  CONSTRAINT fk_study_note_anchor_note FOREIGN KEY (note_id) REFERENCES study_note(id) ON DELETE CASCADE,
  CONSTRAINT fk_study_note_anchor_media FOREIGN KEY (media_id) REFERENCES media(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE study_quiz_job (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  job_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_type VARCHAR(16) NOT NULL,
  sources_json JSON NOT NULL,
  item_count TINYINT UNSIGNED NOT NULL,
  chat_model VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
  attempt_no INT UNSIGNED NOT NULL DEFAULT 0,
  fence_token BIGINT UNSIGNED NOT NULL DEFAULT 0,
  lease_until DATETIME(3) NULL,
  next_attempt_at DATETIME(3) NULL,
  failure_code VARCHAR(64) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_study_quiz_job_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT ck_study_quiz_source CHECK (source_type IN ('CARDS','MEDIA')),
  CONSTRAINT ck_study_quiz_status CHECK (status IN ('QUEUED','RUNNING','COMPLETED','FAILED','UNKNOWN')),
  KEY ix_study_quiz_job_queue (status, next_attempt_at, lease_until, id),
  KEY ix_study_quiz_job_ws (workspace_id, owner_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE study_quiz_item (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  item_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  job_id BIGINT UNSIGNED NOT NULL,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  kind VARCHAR(16) NOT NULL,
  stem VARCHAR(1000) NOT NULL,
  options_json JSON NOT NULL,
  correct_option VARCHAR(16) NOT NULL,
  explanation TEXT NOT NULL,
  anchors_json JSON NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_study_quiz_item_job FOREIGN KEY (job_id) REFERENCES study_quiz_job(id) ON DELETE CASCADE,
  CONSTRAINT fk_study_quiz_item_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT ck_study_quiz_item_kind CHECK (kind IN ('SINGLE_CHOICE','TRUE_FALSE')),
  KEY ix_study_quiz_item_ws (workspace_id, owner_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE study_quiz_attempt (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  attempt_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  item_id BIGINT UNSIGNED NOT NULL,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  selected_option VARCHAR(16) NOT NULL,
  is_correct BOOLEAN NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_study_quiz_attempt_item FOREIGN KEY (item_id) REFERENCES study_quiz_item(id) ON DELETE CASCADE,
  CONSTRAINT fk_study_quiz_attempt_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  KEY ix_study_quiz_attempt_ws (workspace_id, owner_id, id DESC),
  KEY ix_study_quiz_attempt_item (item_id, owner_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE wiki_extract_job (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  job_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  media_id BIGINT UNSIGNED NOT NULL,
  index_version INT UNSIGNED NOT NULL,
  prompt_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  chat_model VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
  attempt_no INT UNSIGNED NOT NULL DEFAULT 0,
  fence_token BIGINT UNSIGNED NOT NULL DEFAULT 0,
  lease_until DATETIME(3) NULL,
  next_attempt_at DATETIME(3) NULL,
  failure_code VARCHAR(64) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_wiki_extract_source (workspace_id, media_id, index_version, prompt_version),
  CONSTRAINT fk_wiki_extract_job_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT fk_wiki_extract_job_media FOREIGN KEY (media_id) REFERENCES media(id),
  CONSTRAINT ck_wiki_extract_status CHECK (status IN ('QUEUED','RUNNING','COMPLETED','FAILED','UNKNOWN')),
  KEY ix_wiki_extract_queue (status, next_attempt_at, lease_until, id),
  KEY ix_wiki_extract_ws (workspace_id, owner_id, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE wiki_extract_candidate (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
  candidate_uid VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
  job_id BIGINT UNSIGNED NOT NULL,
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  media_id BIGINT UNSIGNED NOT NULL,
  kind VARCHAR(16) NOT NULL,
  title VARCHAR(255) NOT NULL,
  body TEXT NOT NULL,
  anchors_json JSON NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  target_card_id BIGINT UNSIGNED NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_wiki_cand_job FOREIGN KEY (job_id) REFERENCES wiki_extract_job(id) ON DELETE CASCADE,
  CONSTRAINT fk_wiki_cand_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT fk_wiki_cand_media FOREIGN KEY (media_id) REFERENCES media(id),
  CONSTRAINT fk_wiki_cand_card FOREIGN KEY (target_card_id) REFERENCES wiki_card(id) ON DELETE SET NULL,
  CONSTRAINT ck_wiki_cand_kind CHECK (kind IN ('CONCEPT','FORMULA','PITFALL','EXAMPLE')),
  CONSTRAINT ck_wiki_cand_status CHECK (status IN ('PENDING','SAVED','MERGED','IGNORED')),
  KEY ix_wiki_cand_job (job_id, id),
  KEY ix_wiki_cand_ws (workspace_id, owner_id, status, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE wiki_card_relation (
  workspace_id BIGINT UNSIGNED NOT NULL,
  owner_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  source_card_id BIGINT UNSIGNED NOT NULL,
  target_card_id BIGINT UNSIGNED NOT NULL,
  relation_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (source_card_id, target_card_id, relation_type),
  CONSTRAINT fk_wiki_rel_ws FOREIGN KEY (workspace_id) REFERENCES study_workspace(id),
  CONSTRAINT fk_wiki_rel_src FOREIGN KEY (source_card_id) REFERENCES wiki_card(id) ON DELETE CASCADE,
  CONSTRAINT fk_wiki_rel_tgt FOREIGN KEY (target_card_id) REFERENCES wiki_card(id) ON DELETE CASCADE,
  CONSTRAINT ck_wiki_rel_type CHECK (relation_type IN ('RELATED','PREREQUISITE','CONTRASTS')),
  CONSTRAINT ck_wiki_rel_distinct CHECK (source_card_id <> target_card_id),
  KEY ix_wiki_rel_tgt (target_card_id, workspace_id, owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
