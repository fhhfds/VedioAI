package com.vedioai.server.media.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

class MediaFolderIT extends IdentityIntegrationTestBase {

    @Test
    void foldersCrudAssignFilterAndOwnerIsolation() throws Exception {
        RegisteredUser owner = registerUser("文件夹所有者");
        RegisteredUser other = registerUser("文件夹其他用户");
        TestAccountClient ownerClient = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        TestAccountClient anonymous = new TestAccountClient(port);
        assertEquals(401, anonymous.get("/api/media/folders").status());

        TestAccountClient.Response createdFolder = ownerClient.post(
                "/api/media/folders", "{\"name\":\"  考研数学  \"}");
        assertEquals(201, createdFolder.status(), createdFolder.body());
        String folderId = TestAccountClient.jsonString(createdFolder.body(), "folderId");
        assertNotNull(folderId);
        assertTrue(folderId.startsWith("fld_"));
        assertTrue(createdFolder.body().contains("\"name\":\"考研数学\""));
        assertTrue(createdFolder.body().contains("\"mediaCount\":0"));

        TestAccountClient.Response duplicate = ownerClient.post(
                "/api/media/folders", "{\"name\":\"考研数学\"}");
        assertEquals(409, duplicate.status(), duplicate.body());
        assertTrue(duplicate.body().contains("FOLDER_NAME_CONFLICT"));

        assertEquals(400, ownerClient.post(
                "/api/media/folders", "{\"name\":\"   \"}").status());
        assertEquals(400, ownerClient.post(
                "/api/media/folders", "{\"name\":\"" + "a".repeat(81) + "\"}").status());

        TestAccountClient.Response otherFolder = otherClient.post(
                "/api/media/folders", "{\"name\":\"考研数学\"}");
        assertEquals(201, otherFolder.status(), otherFolder.body());
        String otherFolderId = TestAccountClient.jsonString(otherFolder.body(), "folderId");

        String mediaA = createReadyMedia(owner.userId(), "第一讲.mp4");
        String mediaB = createReadyMedia(owner.userId(), "第二讲.mp4");
        String mediaC = createReadyMedia(owner.userId(), "第三讲.mp4");

        TestAccountClient.Response initialFolders = ownerClient.get("/api/media/folders");
        assertEquals(200, initialFolders.status(), initialFolders.body());
        assertTrue(initialFolders.body().contains("\"unfiledCount\":3"));
        assertTrue(initialFolders.body().contains("\"totalCount\":3"));
        assertTrue(initialFolders.body().contains("\"mediaCount\":0"));

        TestAccountClient.Response assigned = ownerClient.put(
                "/api/media/" + mediaA + "/folder",
                "{\"folderId\":\"" + folderId + "\"}");
        assertEquals(200, assigned.status(), assigned.body());
        assertEquals(folderId, TestAccountClient.jsonString(assigned.body(), "folderId"));
        assertTrue(assigned.body().contains("\"folderName\":\"考研数学\""));

        assertEquals(404, ownerClient.put(
                "/api/media/" + mediaB + "/folder",
                "{\"folderId\":\"" + otherFolderId + "\"}").status());
        assertEquals(404, ownerClient.put(
                "/api/media/" + mediaB + "/folder",
                "{\"folderId\":\"fld_missing\"}").status());
        assertEquals(404, otherClient.put(
                "/api/media/" + mediaB + "/folder",
                "{\"folderId\":\"" + otherFolderId + "\"}").status());

        TestAccountClient.Response foldersAfterAssign = ownerClient.get("/api/media/folders");
        assertEquals(200, foldersAfterAssign.status(), foldersAfterAssign.body());
        assertTrue(foldersAfterAssign.body().contains("\"mediaCount\":1"));
        assertTrue(foldersAfterAssign.body().contains("\"unfiledCount\":2"));

        TestAccountClient.Response inFolder = ownerClient.get(
                "/api/media?folderId=" + folderId + "&page=1&pageSize=20");
        assertEquals(200, inFolder.status(), inFolder.body());
        assertTrue(inFolder.body().contains(mediaA));
        assertFalse(inFolder.body().contains(mediaB));
        assertTrue(inFolder.body().contains("\"total\":1"));
        assertTrue(inFolder.body().contains("\"folderName\":\"考研数学\""));

        TestAccountClient.Response unfiled = ownerClient.get(
                "/api/media?folderId=UNFILED&page=1&pageSize=20");
        assertEquals(200, unfiled.status(), unfiled.body());
        assertTrue(unfiled.body().contains(mediaB));
        assertTrue(unfiled.body().contains(mediaC));
        assertFalse(unfiled.body().contains(mediaA));
        assertTrue(unfiled.body().contains("\"total\":2"));

        TestAccountClient.Response unknownFolder = ownerClient.get(
                "/api/media?folderId=fld_missing&page=1&pageSize=20");
        assertEquals(200, unknownFolder.status(), unknownFolder.body());
        assertTrue(unknownFolder.body().contains("\"total\":0"));

        TestAccountClient.Response detail = ownerClient.get("/api/media/" + mediaA);
        assertEquals(200, detail.status(), detail.body());
        assertTrue(detail.body().contains("\"folderId\":\"" + folderId + "\""));
        assertTrue(detail.body().contains("\"folderName\":\"考研数学\""));

        TestAccountClient.Response renamed = ownerClient.patch(
                "/api/media/folders/" + folderId, "{\"name\":\"考研数学强化\"}");
        assertEquals(200, renamed.status(), renamed.body());
        assertTrue(renamed.body().contains("\"name\":\"考研数学强化\""));

        TestAccountClient.Response detailAfterRename = ownerClient.get("/api/media/" + mediaA);
        assertTrue(detailAfterRename.body().contains("\"folderName\":\"考研数学强化\""));

        assertEquals(404, otherClient.patch(
                "/api/media/folders/" + folderId, "{\"name\":\"越权修改\"}").status());
        assertEquals(404, otherClient.delete("/api/media/folders/" + folderId).status());

        TestAccountClient.Response cleared = ownerClient.put(
                "/api/media/" + mediaA + "/folder", "{\"folderId\":null}");
        assertEquals(200, cleared.status(), cleared.body());
        assertTrue(cleared.body().contains("\"folderId\":null"));

        assertEquals(200, ownerClient.put(
                "/api/media/" + mediaA + "/folder",
                "{\"folderId\":\"" + folderId + "\"}").status());
        assertEquals(204, ownerClient.delete("/api/media/folders/" + folderId).status());
        assertEquals(404, ownerClient.delete("/api/media/folders/" + folderId).status());

        TestAccountClient.Response detailAfterDelete = ownerClient.get("/api/media/" + mediaA);
        assertEquals(200, detailAfterDelete.status(), detailAfterDelete.body());
        assertTrue(detailAfterDelete.body().contains("\"folderId\":null"));
        assertTrue(detailAfterDelete.body().contains("\"folderName\":null"));

        TestAccountClient.Response allAfterDelete = ownerClient.get(
                "/api/media?page=1&pageSize=20");
        assertTrue(allAfterDelete.body().contains("\"total\":3"));
        assertTrue(allAfterDelete.body().contains(mediaA));
    }

    private String createReadyMedia(String ownerId, String displayName) {
        jdbcTemplate.update(
                """
                INSERT INTO owner_media_guard (owner_id) VALUES (?)
                ON DUPLICATE KEY UPDATE owner_id = owner_id
                """,
                ownerId);

        String uploadUid = "upl_folder_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES
                        (?, ?, ?, 'video/mp4', 100, 100, 1,
                         'media-policy-v1', JSON_OBJECT('fixture', true), 'COMPLETED',
                         DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            statement.setString(3, displayName);
            return statement;
        }, uploadKey);
        Number uploadId = uploadKey.getKey();
        assertNotNull(uploadId);

        String mediaUid = "med_folder_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder mediaKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO media
                        (media_uid, owner_id, source_upload_session_id, display_name,
                         original_name, size_bytes, duration_ms, container_format,
                         video_codec, width, height, status, version)
                    VALUES (?, ?, ?, ?, ?, 100, 3000, 'mp4', 'h264', 640, 360, 'READY', 1)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, mediaUid);
            statement.setString(2, ownerId);
            statement.setLong(3, uploadId.longValue());
            statement.setString(4, displayName);
            statement.setString(5, displayName);
            return statement;
        }, mediaKey);
        Number mediaId = mediaKey.getKey();
        assertNotNull(mediaId);
        return mediaUid;
    }
}