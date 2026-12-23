-- Media folders for grouping a series of videos; media.folder_id is nullable (unfiled).

CREATE TABLE `media_folder` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `folder_uid` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'API folderId',
  `owner_id` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'auth_user.user_uid',
  `name` VARCHAR(80) NOT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_media_folder_uid` (`folder_uid`),
  UNIQUE KEY `uk_media_folder_owner_name` (`owner_id`, `name`),
  KEY `ix_media_folder_owner` (`owner_id`, `created_at`, `id`),
  CONSTRAINT `fk_media_folder_guard` FOREIGN KEY (`owner_id`) REFERENCES `owner_media_guard` (`owner_id`)
    ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户素材文件夹';

ALTER TABLE `media`
  ADD COLUMN `folder_id` BIGINT UNSIGNED NULL DEFAULT NULL AFTER `source_upload_session_id`,
  ADD KEY `ix_media_folder` (`folder_id`),
  ADD KEY `ix_media_owner_folder` (`owner_id`, `folder_id`, `deleted_at`, `created_at` DESC, `media_uid` DESC),
  ADD CONSTRAINT `fk_media_folder` FOREIGN KEY (`folder_id`) REFERENCES `media_folder` (`id`)
    ON DELETE SET NULL ON UPDATE RESTRICT;