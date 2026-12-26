-- One-time local setup for integration tests.
-- Run as MySQL root against the local container; the application/migration
-- users are expected to exist already.

CREATE DATABASE IF NOT EXISTS vedioai_test
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

GRANT ALL PRIVILEGES ON vedioai_test.* TO 'vedioai'@'%';
GRANT ALL PRIVILEGES ON vedioai_test.* TO 'vedioai_migrator'@'%';
FLUSH PRIVILEGES;