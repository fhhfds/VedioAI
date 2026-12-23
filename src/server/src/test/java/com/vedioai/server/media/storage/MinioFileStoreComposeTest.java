package com.vedioai.server.media.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import io.minio.ComposeObjectArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MinioFileStoreComposeTest {

    @Test
    void usesServerSideComposeObjectWhenNonFinalPartsAreAtLeast5MiB() throws Exception {
        MinioClient client = mock(MinioClient.class);
        MinioFileStore store = new MinioFileStore(client, "vedioai-media");

        long part0Size = MinioFileStore.MIN_COMPOSE_PART_BYTES;
        long part1Size = 1024 * 1024;
        long totalSize = part0Size + part1Size;

        StatObjectResponse statPart0 = mock(StatObjectResponse.class);
        when(statPart0.size()).thenReturn(part0Size);
        when(statPart0.etag()).thenReturn("etag-0");

        StatObjectResponse statPart1 = mock(StatObjectResponse.class);
        when(statPart1.size()).thenReturn(part1Size);
        when(statPart1.etag()).thenReturn("etag-1");

        StatObjectResponse statOriginal = mock(StatObjectResponse.class);
        when(statOriginal.size()).thenReturn(totalSize);

        when(client.statObject(any(StatObjectArgs.class))).thenAnswer(invocation -> {
            StatObjectArgs args = invocation.getArgument(0);
            if ("uploads/u1/part-0".equals(args.object())) {
                return statPart0;
            }
            if ("uploads/u1/part-1".equals(args.object())) {
                return statPart1;
            }
            return statOriginal;
        });
        when(client.composeObject(any(ComposeObjectArgs.class)))
                .thenReturn(mock(ObjectWriteResponse.class));

        String hash0 = "a".repeat(64);
        String hash1 = "b".repeat(64);
        FileStore.StoredObject result = store.storeOriginal(
                "u1",
                List.of("uploads/u1/part-0", "uploads/u1/part-1"),
                List.of(hash0, hash1),
                totalSize);

        assertEquals(totalSize, result.sizeBytes());
        assertEquals(64, result.sha256().length());

        ArgumentCaptor<ComposeObjectArgs> composeCaptor = ArgumentCaptor.forClass(ComposeObjectArgs.class);
        verify(client).composeObject(composeCaptor.capture());
        assertEquals(2, composeCaptor.getValue().sources().size());
        assertEquals(
                "video/mp4",
                composeCaptor.getValue().headers().get("Content-Type").iterator().next());
        verify(client, never()).getObject(any(GetObjectArgs.class));
        verify(client, never()).putObject(any(PutObjectArgs.class));
    }

    @Test
    void fallsBackToStreamingMergeWhenNonFinalPartIsSmallerThan5MiB() throws Exception {
        MinioClient client = mock(MinioClient.class);
        MinioFileStore store = new MinioFileStore(client, "vedioai-media");

        byte[] p0 = "hello-".getBytes(StandardCharsets.UTF_8);
        byte[] p1 = "world".getBytes(StandardCharsets.UTF_8);
        long total = p0.length + p1.length;

        StatObjectResponse statPart0 = mock(StatObjectResponse.class);
        when(statPart0.size()).thenReturn((long) p0.length);
        StatObjectResponse statPart1 = mock(StatObjectResponse.class);
        when(statPart1.size()).thenReturn((long) p1.length);
        StatObjectResponse statOriginal = mock(StatObjectResponse.class);
        when(statOriginal.size()).thenReturn(total);

        when(client.statObject(any(StatObjectArgs.class))).thenAnswer(invocation -> {
            StatObjectArgs args = invocation.getArgument(0);
            if ("uploads/u2/part-0".equals(args.object())) {
                return statPart0;
            }
            if ("uploads/u2/part-1".equals(args.object())) {
                return statPart1;
            }
            return statOriginal;
        });

        when(client.getObject(any(GetObjectArgs.class))).thenAnswer(invocation -> {
            GetObjectArgs args = invocation.getArgument(0);
            byte[] data = "uploads/u2/part-0".equals(args.object()) ? p0 : p1;
            return new GetObjectResponse(null, "vedioai-media", null, args.object(),
                    new ByteArrayInputStream(data));
        });
        when(client.putObject(any(PutObjectArgs.class))).thenAnswer(invocation -> {
            PutObjectArgs args = invocation.getArgument(0);
            // Drain stream so DigestInputStream computes the full SHA-256.
            args.stream().readAllBytes();
            return mock(ObjectWriteResponse.class);
        });

        FileStore.StoredObject result = store.storeOriginal(
                "u2",
                List.of("uploads/u2/part-0", "uploads/u2/part-1"),
                total);

        assertEquals(total, result.sizeBytes());
        assertEquals(64, result.sha256().length());
        verify(client, never()).composeObject(any(ComposeObjectArgs.class));
        verify(client).putObject(any(PutObjectArgs.class));
    }

    @Test
    void createsShortTtlPresignedPlaybackUrl() throws Exception {
        MinioClient client = mock(MinioClient.class);
        MinioFileStore store = new MinioFileStore(client, "vedioai-media");
        when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("http://127.0.0.1:9000/vedioai-media/uploads/u1/orig.mp4?X-Amz-Expires=180");

        Optional<String> url = store.presignedPlaybackUrl("uploads/u1/orig.mp4", Duration.ofMinutes(3));
        assertTrue(url.isPresent());
        assertTrue(url.get().contains("X-Amz-Expires=180"));

        ArgumentCaptor<GetPresignedObjectUrlArgs> captor =
                ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
        verify(client).getPresignedObjectUrl(captor.capture());
        assertEquals(180, captor.getValue().expiry());
        assertEquals(
                "video/mp4",
                captor.getValue().extraQueryParams().get("response-content-type").iterator().next());
    }
}
