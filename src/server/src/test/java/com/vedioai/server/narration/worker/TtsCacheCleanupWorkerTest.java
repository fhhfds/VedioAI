package com.vedioai.server.narration.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.repository.TtsCacheRepository.TtsCacheEntry;

import org.junit.jupiter.api.Test;

class TtsCacheCleanupWorkerTest {

    @Test
    void removesExpiredAndOverflowEntriesOnceEach() {
        TtsCacheRepository repository = mock(TtsCacheRepository.class);
        FileStore fileStore = mock(FileStore.class);
        NarrationProperties properties = new NarrationProperties();
        properties.setTtsCacheMaxEntries(2);

        TtsCacheEntry expired = new TtsCacheEntry("a".repeat(64), "cache/tts/a.mp3", 100, 0);
        TtsCacheEntry overflow = new TtsCacheEntry("b".repeat(64), "cache/tts/b.mp3", 100, 0);
        when(repository.findOlderThan(anyLong(), anyInt())).thenReturn(List.of(expired));
        when(repository.countEntries()).thenReturn(3L);
        when(repository.findOldest(1)).thenReturn(List.of(overflow));
        when(fileStore.delete(expired.objectKey())).thenReturn(true);
        when(fileStore.delete(overflow.objectKey())).thenReturn(true);

        TtsCacheCleanupWorker worker =
                new TtsCacheCleanupWorker(repository, fileStore, properties, mock(WorkerRunner.class));

        assertTrue(worker.runOnce());
        verify(repository).deleteByHashAndObjectKey(expired.contentSha256(), expired.objectKey());
        verify(repository).deleteByHashAndObjectKey(overflow.contentSha256(), overflow.objectKey());
    }

    @Test
    void keepsRowWhenObjectDeletionFails() {
        TtsCacheRepository repository = mock(TtsCacheRepository.class);
        FileStore fileStore = mock(FileStore.class);
        NarrationProperties properties = new NarrationProperties();

        TtsCacheEntry expired = new TtsCacheEntry("c".repeat(64), "cache/tts/c.mp3", 100, 0);
        when(repository.findOlderThan(anyLong(), anyInt())).thenReturn(List.of(expired));
        when(repository.countEntries()).thenReturn(1L);
        when(fileStore.delete(expired.objectKey())).thenReturn(false);

        TtsCacheCleanupWorker worker =
                new TtsCacheCleanupWorker(repository, fileStore, properties, mock(WorkerRunner.class));

        assertFalse(worker.runOnce());
        verify(repository, never()).deleteByHashAndObjectKey(expired.contentSha256(), expired.objectKey());
    }
}