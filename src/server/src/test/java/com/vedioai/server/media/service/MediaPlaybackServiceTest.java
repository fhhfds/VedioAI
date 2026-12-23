package com.vedioai.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import com.vedioai.server.auth.security.SessionGuardRecord;
import com.vedioai.server.auth.security.SessionGuardService;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.dto.PlaybackTicketView;
import com.vedioai.server.media.repository.MediaPlaybackRepository;
import com.vedioai.server.media.repository.MediaPlaybackRepository.PlaybackStatus;
import com.vedioai.server.media.storage.FileStore;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MediaPlaybackServiceTest {

    @Test
    void issuesPresignedDirectUrlInAutoModeOnMinioAndCapsTtlToSessionExpiry() throws Exception {
        MediaPlaybackRepository repo = mock(MediaPlaybackRepository.class);
        PlaybackTicketService ticketService = mock(PlaybackTicketService.class);
        SessionGuardService guardService = mock(SessionGuardService.class);
        FileStore fileStore = mock(FileStore.class);

        MediaProperties properties = new MediaProperties();
        properties.setPlaybackMode("auto");
        properties.setPresignedPlaybackTtl(Duration.ofMinutes(3));

        when(repo.findStatus("usr_1", "med_1")).thenReturn(
                new PlaybackStatus("READY", 10L, "uploads/u1/orig.mp4", 1024L));
        when(fileStore.storageProfile()).thenReturn("minio");
        when(fileStore.presignedPlaybackUrl(eq("uploads/u1/orig.mp4"), any(Duration.class)))
                .thenReturn(Optional.of("https://minio.local/vedioai/uploads/u1/orig.mp4?sig=1"));

        MediaPlaybackService service = new MediaPlaybackService(
                repo, ticketService, guardService, properties, fileStore);

        CurrentActor actor = new CurrentActor(1L, "usr_1", Set.of("USER"), "sess_1", 1L);
        Instant now = Instant.now();
        Instant sessionExpiresAt = now.plusSeconds(45);
        SessionGuardRecord guard = new SessionGuardRecord(
                1L, "sess_1", 1L, 1L, "ACTIVE", now, now, sessionExpiresAt, now, "test", "127.0.0.1");

        PlaybackTicketView view = service.issue(actor, "med_1", guard);

        assertEquals(MediaPlaybackService.DELIVERY_PRESIGNED_DIRECT, view.delivery());
        assertEquals("https://minio.local/vedioai/uploads/u1/orig.mp4?sig=1", view.url());
        assertEquals(sessionExpiresAt.toString(), view.expiresAt());
        verify(ticketService, never()).issue(anyString(), anyString(), anyLong(), anyString(), anyLong(), any());

        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(fileStore).presignedPlaybackUrl(eq("uploads/u1/orig.mp4"), ttlCaptor.capture());
        assertTrue(ttlCaptor.getValue().toSeconds() <= 45);
    }

    @Test
    void issuesTicketProxyInAutoModeOnLocalStorage() throws Exception {
        MediaPlaybackRepository repo = mock(MediaPlaybackRepository.class);
        PlaybackTicketService ticketService = mock(PlaybackTicketService.class);
        SessionGuardService guardService = mock(SessionGuardService.class);
        FileStore fileStore = mock(FileStore.class);

        MediaProperties properties = new MediaProperties();
        properties.setPlaybackMode("auto");

        when(repo.findStatus("usr_1", "med_1")).thenReturn(
                new PlaybackStatus("READY", 10L, "uploads/u1/orig.mp4", 1024L));
        when(fileStore.storageProfile()).thenReturn("local");
        when(ticketService.issue(eq("med_1"), eq("usr_1"), eq(1L), eq("sess_1"), eq(10L), any()))
                .thenReturn("signed-ticket");

        MediaPlaybackService service = new MediaPlaybackService(
                repo, ticketService, guardService, properties, fileStore);

        CurrentActor actor = new CurrentActor(1L, "usr_1", Set.of("USER"), "sess_1", 1L);
        Instant now = Instant.now();
        SessionGuardRecord guard = new SessionGuardRecord(
                1L, "sess_1", 1L, 1L, "ACTIVE", now, now, now.plusSeconds(3600), now, "test", "127.0.0.1");

        PlaybackTicketView view = service.issue(actor, "med_1", guard);

        assertEquals(MediaPlaybackService.DELIVERY_TICKET_PROXY, view.delivery());
        assertEquals("/api/media/med_1/content?ticket=signed-ticket", view.url());
        verify(fileStore, never()).presignedPlaybackUrl(anyString(), any());
    }

    @Test
    void fallsBackToTicketProxyWhenPresigningFails() throws Exception {
        MediaPlaybackRepository repo = mock(MediaPlaybackRepository.class);
        PlaybackTicketService ticketService = mock(PlaybackTicketService.class);
        SessionGuardService guardService = mock(SessionGuardService.class);
        FileStore fileStore = mock(FileStore.class);

        MediaProperties properties = new MediaProperties();
        properties.setPlaybackMode("presigned");

        when(repo.findStatus("usr_1", "med_1")).thenReturn(
                new PlaybackStatus("READY", 10L, "uploads/u1/orig.mp4", 1024L));
        when(fileStore.storageProfile()).thenReturn("minio");
        when(fileStore.presignedPlaybackUrl(anyString(), any())).thenThrow(new IOException("minio down"));
        when(ticketService.issue(eq("med_1"), eq("usr_1"), eq(1L), eq("sess_1"), eq(10L), any()))
                .thenReturn("fallback-ticket");

        MediaPlaybackService service = new MediaPlaybackService(
                repo, ticketService, guardService, properties, fileStore);

        CurrentActor actor = new CurrentActor(1L, "usr_1", Set.of("USER"), "sess_1", 1L);
        Instant now = Instant.now();
        SessionGuardRecord guard = new SessionGuardRecord(
                1L, "sess_1", 1L, 1L, "ACTIVE", now, now, now.plusSeconds(3600), now, "test", "127.0.0.1");

        PlaybackTicketView view = service.issue(actor, "med_1", guard);

        assertEquals(MediaPlaybackService.DELIVERY_TICKET_PROXY, view.delivery());
        assertEquals("/api/media/med_1/content?ticket=fallback-ticket", view.url());
    }
}
