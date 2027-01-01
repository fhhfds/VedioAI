ALTER TABLE media_transcription_job
  ADD COLUMN asr_provider VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'siliconflow' AFTER file_asset_id;

ALTER TABLE media_transcription_part
  ADD COLUMN asr_provider VARCHAR(24) CHARACTER SET ascii NULL AFTER request_id,
  ADD COLUMN asr_model VARCHAR(128) CHARACTER SET ascii NULL AFTER asr_provider;

UPDATE media_transcription_part p JOIN media_transcription_job j ON j.media_id = p.media_id
SET p.asr_provider = j.asr_provider, p.asr_model = j.asr_model
WHERE p.status = 'SUCCEEDED' OR p.request_id IS NOT NULL;
