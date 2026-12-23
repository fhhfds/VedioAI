package com.vedioai.server.media.service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class MediaPlaybackService {

    public static final String DELIVERY_TICKET_PROXY = "TICKET_PROXY";
    public static final String DELIVERY_PRESIGNED_DIRECT = "PRESIGNED_DIRECT";

    private static final Logger log = LoggerFactory.getLogger(MediaPlaybackService.class);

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
            SessionGuardRecord guard) {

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

        Instant now = Instant.now();
        if (!guard.absoluteExpiresAt().isAfter(now)) {
            throw new MediaApiException(
                    HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "登录已失效");
        }

        if (shouldUsePresignedDirect()) {
            Instant presignedExpiresAt = capExpiry(
                    now.plus(properties.getPresignedPlaybackTtl()),
                    guard.absoluteExpiresAt());
            Duration effectiveTtl = Duration.between(now, presignedExpiresAt);
            if (!effectiveTtl.isZero() && !effectiveTtl.isNegative()) {
                try {
                    Optional<String> presigned = fileStore.presignedPlaybackUrl(
                            status.objectKey(), effectiveTtl);
                    if (presigned.isPresent()) {
                        return new PlaybackTicketView(
                                mediaId,
                                DELIVERY_PRESIGNED_DIRECT,
                                presigned.get(),
                                presignedExpiresAt.toString(),
                                true);
                    }
                } catch (IOException exception) {
                    log.warn("presigned_playback_fallback mediaId={} type={}",
                            mediaId, exception.getClass().getSimpleName());
                }
            }
        }

        Instant expiresAt = capExpiry(
                now.plus(properties.getPlaybackTicketTtl()),
                guard.absoluteExpiresAt());
        if (!expiresAt.isAfter(now)) {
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
                DELIVERY_TICKET_PROXY,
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

    private boolean shouldUsePresignedDirect() {
        String mode = properties.getPlaybackMode();
        if ("proxy".equalsIgnoreCase(mode)) {
            return false;
        }
        if ("presigned".equalsIgnoreCase(mode)) {
            return true;
        }
        return !"local".equalsIgnoreCase(fileStore.storageProfile());
    }

    private static Instant capExpiry(Instant candidate, Instant sessionAbsoluteExpiresAt) {
        return candidate.isAfter(sessionAbsoluteExpiresAt) ? sessionAbsoluteExpiresAt : candidate;
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在");
    }
}