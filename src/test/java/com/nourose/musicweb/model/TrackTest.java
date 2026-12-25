package com.nourose.musicweb.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackTest {

    private static Track remote(String title, String artist) {
        return Track.remote("id", title, artist, "YOUTUBE", "https://youtu.be/x", "audio/mp4", null);
    }

    @Test
    void fingerprintIgnoresOrderNoiseAndPunctuation() {
        String base = remote("Hello World (Official Video)", "Some Artist").fingerprint();
        assertEquals(base, remote("Some Artist - Hello World [HD]", "Some Artist").fingerprint());
    }

    @Test
    void fingerprintKeepsDistinctTitleWords() {
        assertNotEquals(remote("Song", "Artist").fingerprint(), remote("Different Song", "Artist").fingerprint());
        assertTrue(remote("Song 2", "Artist").fingerprint().contains("2"));
    }

    @Test
    void fingerprintDropsNoiseBrackets() {
        String plain = remote("Song", "Artist").fingerprint();
        assertEquals(plain, remote("Song (Official Audio)", "Artist").fingerprint());
        assertEquals(plain, remote("Song [HD]", "Artist").fingerprint());
        assertEquals(plain, remote("Song (feat. Guest)", "Artist").fingerprint());
    }

    @Test
    void fingerprintKeepsVersionMarkersInBrackets() {
        String studio = remote("Song", "Artist").fingerprint();
        for (String version : new String[]{"Live", "Remix", "Acoustic", "Cover", "Instrumental",
                "Karaoke", "Demo", "Remastered 2011", "Slowed + Reverb", "8D Audio", "Extended Mix"}) {
            assertNotEquals(studio, remote("Song (" + version + ")", "Artist").fingerprint(),
                    "version marker should change the fingerprint: " + version);
        }
    }

    @Test
    void fingerprintTreatsDashAndBracketVersionsAlike() {
        assertEquals(remote("Song (Live)", "Artist").fingerprint(),
                remote("Song - Live", "Artist").fingerprint());
        assertEquals(remote("Song (Live)", "Artist").fingerprint(),
                remote("Song (Official Live Video)", "Artist").fingerprint());
    }

    @Test
    void fingerprintDistinguishesDifferentVersions() {
        assertNotEquals(remote("Song (Live)", "Artist").fingerprint(),
                remote("Song (Remix)", "Artist").fingerprint());
        assertNotEquals(remote("Song (Acoustic)", "Artist").fingerprint(),
                remote("Song", "Artist").fingerprint());
    }

    @Test
    void localTrackHasReadyStatusAndPlaysItsOwnFile() {
        Track local = Track.local("l1", "Upload", "l1.mp3", "audio/mpeg");
        assertTrue(local.isLocal());
        assertFalse(local.isCacheable());
        assertEquals("READY", local.cacheStatus());
        assertEquals("l1.mp3", local.playbackFileName());
    }

    @Test
    void remoteSourceLinksToExistingLocalFile() {
        Track local = Track.local("l1", "Upload", "l1.mp3", "audio/mpeg");
        Track linked = local.withRemoteSource("YOUTUBE", "https://youtu.be/x", "YT title", "YT artist", 1000L, null);
        assertEquals("l1", linked.id());
        assertEquals("LINKED", linked.cacheStatus());
        assertTrue(linked.hasCachedFile());
        assertEquals("l1.mp3", linked.playbackFileName());
    }
}
