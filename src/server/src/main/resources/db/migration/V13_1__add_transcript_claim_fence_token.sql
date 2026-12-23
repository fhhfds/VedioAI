-- Fencing token for media_transcript RUNNING claims so a stale ASR execution cannot
-- overwrite or release a transcript claim that has been reclaimed by another worker.

ALTER TABLE `media_transcript`
  ADD COLUMN `claim_fence_token` BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER `failure_message`;