package com.nourose.musicweb.service;

import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.PlayerState;
import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PlayerServiceTest {

    @Mock
    LibraryService library;

    @Mock
    EventService events;

    @Mock
    CacheService cache;

    private final Map<String, Track> tracks = new ConcurrentHashMap<>();
    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private PlayerService player;

    @BeforeEach
    void setUp() throws Exception {
        lenient().when(library.requireTrack(any())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0, String.class);
            Track track = tracks.get(id);
            if (track == null) {
                throw new IllegalArgumentException("Unknown track: " + id);
            }
            return track;
        });
        lenient().when(library.recordPlay(any())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0, String.class);
            Track updated = tracks.get(id).played();
            tracks.put(id, updated);
            return updated;
        });
        lenient().when(cache.ensureReady(any())).thenReturn(CompletableFuture.completedFuture(null));
        lenient().when(events.connectedCount()).thenReturn(1);
        player = new PlayerService(library, events, cache, 120, clock::get);
    }

    @AfterEach
    void tearDown() {
        player.shutdown();
    }

    private static Track local(String id, long durationMillis) {
        return Track.local(id, "Title " + id, id + ".mp3", "audio/mpeg").withDuration(durationMillis);
    }

    private static Track remote(String id) {
        return Track.remote(id, "Title " + id, "Artist", "YOUTUBE", "https://youtu.be/" + id, "audio/mp4", null);
    }

    private PlayerState awaitReady(String expectedId) throws InterruptedException {
        return awaitReady(player, expectedId);
    }

    private static PlayerState awaitReady(PlayerService service, String expectedId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            PlayerState state = service.state();
            if (!state.buffering() && state.current() != null
                    && expectedId.equals(state.current().id())) {
                return state;
            }
            Thread.sleep(5);
        }
        fail("Track " + expectedId + " was not prepared in time");
        return null;
    }

    @Test
    void tickAdvancesToNextTrackWhenDurationElapses() throws Exception {
        Track a = local("a", 1000);
        Track b = local("b", 2000);
        tracks.put("a", a);
        tracks.put("b", b);

        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);

        clock.addAndGet(1000);
        player.tick();

        assertEquals("b", player.state().current().id());
        awaitReady("b");
        verify(library).recordPlay("a");
        verify(cache).afterNaturalFinish(any());
    }

    @Test
    void crossfadeHoldDefersNaturalAdvanceUntilHoldExpires() throws Exception {
        Track a = local("a", 1000);
        Track b = local("b", 2000);
        tracks.put("a", a);
        tracks.put("b", b);

        player.enqueue(a, InsertMode.NORMAL);
        PlayerState ready = awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.beginCrossfade(ready.playToken(), 8000);

        clock.addAndGet(2000);
        player.tick();
        assertEquals("a", player.state().current().id());
        assertEquals(1000, player.state().positionMillis());
        verify(library, never()).recordPlay("a");

        clock.addAndGet(7000);
        player.tick();
        assertEquals("b", player.state().current().id());
        awaitReady("b");
        verify(library).recordPlay("a");
    }

    @Test
    void finishedIgnoresStaleTokenAndStartsNextAtReportedOffset() throws Exception {
        Track a = local("a", 10000);
        Track b = local("b", 10000);
        tracks.put("a", a);
        tracks.put("b", b);

        player.enqueue(a, InsertMode.NORMAL);
        PlayerState ready = awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);

        player.finished("stale-token", 0);
        assertEquals("a", player.state().current().id());

        player.finished(ready.playToken(), 2500);
        assertEquals("b", player.state().current().id());
        PlayerState next = awaitReady("b");
        assertEquals(2500, next.positionMillis());
    }

    @Test
    void pauseDuringBufferingKeepsTrackPausedWhenReady() throws Exception {
        Track a = local("a", 1000);
        tracks.put("a", a);
        CompletableFuture<Void> download = new CompletableFuture<>();
        when(cache.ensureReady(any())).thenReturn(download);

        player.enqueue(a, InsertMode.NORMAL);
        assertTrue(player.state().buffering());
        player.pause();
        download.complete(null);

        PlayerState ready = awaitReady("a");
        assertFalse(ready.playing());
        player.play();
        assertTrue(player.state().playing());
    }

    @Test
    void stateRefreshesQueuedTrackMetadataFromLibrary() throws Exception {
        Track a = local("a", 1000);
        Track bStale = remote("b");
        Track bCached = bStale.withCachedFile("b.cache").withDuration(5000L);
        tracks.put("a", a);
        tracks.put("b", bStale);

        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(bStale, InsertMode.NORMAL);
        assertNull(player.state().queue().get(0).track().cachedFileName());

        tracks.put("b", bCached);
        PlayerState state = player.state();
        assertEquals(1, state.queue().size());
        assertEquals("b.cache", state.queue().get(0).track().cachedFileName());

        player.stop();
        assertTrue(player.state().queue().isEmpty());
    }

    @Test
    void springKnowsWhichConstructorToUseWhenClockOverloadExists() throws Exception {
        if (PlayerService.class.getDeclaredConstructors().length > 1) {
            var publicCtor = PlayerService.class.getConstructor(
                    LibraryService.class, EventService.class, CacheService.class, long.class);
            assertNotNull(publicCtor.getAnnotation(Autowired.class),
                    "Spring needs @Autowired when PlayerService has a second (test) constructor");
        }
    }

    @Test
    void tickFreezesWhenNoListenersConnectedPastIdleWindow() throws Exception {
        when(events.connectedCount()).thenReturn(0);
        Track a = local("a", 1000);
        tracks.put("a", a);

        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");

        clock.addAndGet(200_000);
        player.tick();

        assertEquals("a", player.state().current().id());
        assertEquals(0, player.state().positionMillis());
    }

    @Test
    void stationKeepsAdvancingWithNoListenersWhenIdleFreezeDisabled() throws Exception {
        when(events.connectedCount()).thenReturn(0);
        PlayerService alwaysOn = new PlayerService(library, events, cache, 0, clock::get);
        try {
            Track a = local("a", 1000);
            Track b = local("b", 2000);
            tracks.put("a", a);
            tracks.put("b", b);

            alwaysOn.enqueue(a, InsertMode.NORMAL);
            awaitReady(alwaysOn, "a");
            alwaysOn.enqueue(b, InsertMode.NORMAL);

            clock.addAndGet(10 * 60_000);
            alwaysOn.tick();

            assertEquals("b", alwaysOn.state().current().id());
            awaitReady(alwaysOn, "b");
            verify(library).recordPlay("a");
        } finally {
            alwaysOn.shutdown();
        }
    }
}
