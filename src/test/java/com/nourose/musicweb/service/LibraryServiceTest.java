package com.nourose.musicweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LibraryServiceTest {

    @TempDir
    Path dataDir;

    private final ObjectMapper mapper = new ObjectMapper();

    private LibraryService newService() throws Exception {
        LibraryService service = new LibraryService(dataDir.toString(), mapper);
        service.init();
        return service;
    }

    private static Track remote(String id) {
        return Track.remote(id, "Song " + id, "Artist", "YOUTUBE", "https://youtu.be/" + id, "audio/mp4", null);
    }

    @Test
    void cacheStatusLifecycle() throws Exception {
        LibraryService library = newService();
        Track track = remote("r1");
        library.addOrMatchRemote(track);

        assertTrue(library.markCacheQueued("r1"));
        assertEquals("QUEUED", library.requireTrack("r1").cacheStatus());
        assertFalse(library.markCacheQueued("r1"), "already queued");

        Path part = library.cacheTempPath("r1");
        Files.writeString(part, "not really audio");
        library.markCacheReady("r1", part);

        Track ready = library.requireTrack("r1");
        assertEquals("READY", ready.cacheStatus());
        assertTrue(ready.hasCachedFile());
        assertFalse(library.markCacheQueued("r1"), "ready tracks must not be moved back to QUEUED");

        library.markCacheQueuedAll(List.of("r1"));
        assertEquals("READY", library.requireTrack("r1").cacheStatus());
    }

    @Test
    void localUploadsAreNeverQueuedForDownload() throws Exception {
        LibraryService library = newService();
        MockMultipartFile upload = new MockMultipartFile(
                "file", "My Song.mp3", "audio/mpeg", new byte[]{1, 2, 3, 4});
        Track local = library.addUpload(upload);

        assertTrue(local.isLocal());
        assertFalse(library.markCacheQueued(local.id()));
        library.markCacheQueuedAll(List.of(local.id()));

        Track after = library.requireTrack(local.id());
        assertTrue(after.isLocal());
        assertEquals("READY", after.cacheStatus());
    }

    @Test
    void staleQueuedEntriesResetWhenReloaded() throws Exception {
        LibraryService first = newService();
        first.addOrMatchRemote(remote("r2"));
        assertTrue(first.markCacheQueued("r2"));

        // Simulates a restart while the download was still queued in memory.
        LibraryService reloaded = newService();
        Track loaded = reloaded.requireTrack("r2");
        assertEquals("NONE", loaded.cacheStatus());
        assertFalse(loaded.hasCachedFile());
    }

    @Test
    void batchQueueSkipsUnknownAndLocalIds() throws Exception {
        LibraryService library = newService();
        library.addOrMatchRemote(remote("r3"));
        MockMultipartFile upload = new MockMultipartFile(
                "file", "local.wav", "audio/wav", new byte[]{1, 2});
        Track local = library.addUpload(upload);

        library.markCacheQueuedAll(List.of("r3", "missing", local.id()));

        assertEquals("QUEUED", library.requireTrack("r3").cacheStatus());
        assertEquals("READY", library.requireTrack(local.id()).cacheStatus());
    }
}
