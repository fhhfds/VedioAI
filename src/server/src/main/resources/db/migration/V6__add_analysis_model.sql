ALTER TABLE analysis_run
  ADD COLUMN `model` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    DEFAULT 'deepseek-ai/DeepSeek-V3.2' AFTER `goal`;