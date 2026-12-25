package com.nourose.musicweb.service;

import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CacheServiceTest {

    @Mock
    LibraryService library;

    @Mock
    YtDlpAudioService ytDlp;

    @TempDir
    Path tempDir;

    private CacheService cache;

    @BeforeEach
    void setUp() {
        cache = new CacheService(library, ytDlp, 3, 0);
    }

    @AfterEach
    void tearDown() {
        cache.shutdown();
    }

    private static Track remote(String id) {
        return Track.remote(id, "Song " + id, "Artist", "YOUTUBE", "https://youtu.be/" + id, "audio/mp4", null);
    }

    @Test
    void prefetchMarksQueuedBeforeStartingDownloads() throws Exception {
        Track track = remote("t1");
        when(library.requireTrack("t1")).thenReturn(track);
        when(library.cacheTempPath("t1")).thenReturn(tempDir.resolve("t1.part"));

        cache.prefetch(List.of(track));

        InOrder order = inOrder(library, ytDlp);
        order.verify(library).markCacheQueued("t1");
        order.verify(ytDlp, timeout(3000)).downloadTo(eq(track), any(Path.class), any());
    }

    @Test
    void prefetchSkipsLocalAndCachedTracks() throws Exception {
        Track local = Track.local("l1", "Local", "l1.mp3", "audio/mpeg");
        Track cached = remote("c1").withCachedFile("c1.cache");

        cache.prefetch(List.of(local, cached));

        verify(library, never()).markCacheQueued(any());
        verify(library, never()).markCacheQueuedAll(anyCollection());
        verify(ytDlp, never()).downloadTo(any(), any(), any());
    }

    @Test
    void failedDownloadRecordsFailureAndCompletesExceptionally() throws Exception {
        Track track = remote("t2");
        when(library.requireTrack("t2")).thenReturn(track);
        when(library.cacheTempPath("t2")).thenReturn(tempDir.resolve("t2.part"));
        doThrow(new IOException("yt-dlp exploded")).when(ytDlp).downloadTo(any(), any(), any());

        CompletableFuture<Void> future = cache.ensureReady(track);

        assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
        verify(library, timeout(2000)).markCacheFailed("t2");
        assertTrue(cache.progressSnapshot().isEmpty());
    }
}
