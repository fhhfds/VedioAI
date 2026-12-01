package com.vedioai.server.media.service;

import java.time.Instant;

import com.vedioai.server.auth.security.SessionGuardRecord;
import com.vedioai.server.auth.security.SessionGuardService;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.domain.PlaybackAsset;
import com.vedioai.server.media.dto.PlaybackTicketView;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.MediaPlaybackRepository;
import com.vedioai.server.media.repository.MediaPlaybackRepository.PlaybackStatus;
import com.vedioai.server.media.storage.FileStore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class MediaPlaybackService {

    private final MediaPlaybackRepository playbackRepository;
    private final PlaybackTicketService ticketService;
    private final SessionGuardService sessionGuardService;
    private final MediaProperties properties;
    private final FileStore fileStore;

    public MediaPlaybackService(
            MediaPlaybackRepository playbackRepository,
            PlaybackTicketService ticketService,
            SessionGuardService sessionGuardService,
            MediaProperties properties,
            FileStore fileStore) {

        this.playbackRepository = playbackRepository;
        this.ticketService = ticketService;
        this.sessionGuardService = sessionGuardService;
        this.properties = properties;
        this.fileStore = fileStore;
    }

    public PlaybackTicketView issue(
            CurrentActor actor,
            String mediaId,
            String frameworkSessionId) {

        PlaybackStatus status = playbackRepository.findStatus(actor.ownerId(), mediaId);
        if (status == null) {
            throw notFound();
        }
        if (!"READY".equals(status.status())
                || status.fileAssetId() == null
                || status.objectKey() == null
                || status.sizeBytes() == null) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "MEDIA_NOT_READY", "素材尚未就绪");
        }

        SessionGuardRecord guard = sessionGuardService.requireActive(
                actor.userId(), actor.sessionUid(), frameworkSessionId);
        Instant expiresAt = Instant.now().plus(properties.getPlaybackTicketTtl());
        if (expiresAt.isAfter(guard.absoluteExpiresAt())) {
            expiresAt = guard.absoluteExpiresAt();
        }
        if (!expiresAt.isAfter(Instant.now())) {
            throw new MediaApiException(
                    HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "登录已失效");
        }

        String ticket = ticketService.issue(
                mediaId,
                actor.ownerId(),
                actor.authVersion(),
                actor.sessionUid(),
                status.fileAssetId(),
                expiresAt);

        return new PlaybackTicketView(
                mediaId,
                "TICKET_PROXY",
                "/api/media/" + mediaId + "/content?ticket=" + ticket,
                expiresAt.toString(),
                true);
    }

    public PlaybackAsset resolve(String mediaId, String token) {
        PlaybackTicketService.Claims claims = ticketService.parse(token);
        if (!mediaId.equals(claims.mediaId())) {
            throw new MediaApiException(
                    HttpStatus.FORBIDDEN, "PLAYBACK_TICKET_INVALID", "播放票据无效");
        }
        try {
            sessionGuardService.requireTicketSession(
                    claims.ownerId(), claims.sessionUid(), claims.authVersion());
        } catch (RuntimeException exception) {
            throw new MediaApiException(
                    HttpStatus.FORBIDDEN, "PLAYBACK_TICKET_INVALID", "播放会话已失效");
        }
        PlaybackAsset asset = playbackRepository.findTicketAsset(
                claims.ownerId(), mediaId, claims.fileAssetId());
        if (asset == null) {
            throw notFound();
        }
        return asset;
    }

    public FileStore fileStore() {
        return fileStore;
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在");
    }
}