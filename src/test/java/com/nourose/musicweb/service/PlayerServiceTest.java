package com.nourose.musicweb.service;

import com.nourose.musicweb.model.BroadcastPoint;
import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.PlayerState;
import com.nourose.musicweb.model.QueueEntry;
import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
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

    private static String offsetTrack(BroadcastPoint point) {
        return point == null ? "null" : point.track().id() + "@" + point.offsetMillis();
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

        PlayerState state = player.state();
        assertEquals("b", state.current().id());
        assertEquals(0, state.positionMillis());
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
    void springUsesTheSingleAnnotatedPublicConstructor() {
        Constructor<?>[] ctors = PlayerService.class.getDeclaredConstructors();
        Constructor<?> annotated = null;
        int annotatedCount = 0;
        for (Constructor<?> ctor : ctors) {
            if (ctor.isAnnotationPresent(Autowired.class)) {
                annotated = ctor;
                annotatedCount += 1;
            }
        }
        assertEquals(1, annotatedCount, "Spring needs exactly one @Autowired constructor");
        assertNotNull(annotated);
        assertTrue(Modifier.isPublic(annotated.getModifiers()),
                "Spring's @Autowired constructor must be public");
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
    void statePublishesContiguousTimelineAnchorsAcrossNaturalBoundary() throws Exception {
        Track a = local("a", 1000);
        Track b = local("b", 2000);
        tracks.put("a", a);
        tracks.put("b", b);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        PlayerState ready = awaitReady("a");
        assertEquals(t0, ready.updatedAt());
        assertTrue(ready.radioReady());
        assertEquals(0, ready.positionMillis());
        assertEquals(t0, ready.trackStartAtServerMs());
        assertEquals(0, ready.switchAtServerMs());
        assertNull(ready.switchToTrackId());
        long seq = ready.timelineSeq();
        long cut = ready.streamCutSeq();
        assertTrue(seq > 0 && cut > 0);

        player.enqueue(b, InsertMode.NORMAL);
        PlayerState queued = player.state();
        assertEquals(seq, queued.timelineSeq(), "queue edits must not redefine the timeline");
        assertEquals(cut, queued.streamCutSeq(), "queue edits must not cut the broadcast");

        // The audio chain and the server clock agree at every instant.
        assertEquals("a@500", offsetTrack(player.broadcastAt(t0 + 500)));
        assertEquals("b@0", offsetTrack(player.broadcastAt(t0 + 1000)));
        assertEquals("b@1500", offsetTrack(player.broadcastAt(t0 + 2500)));
        assertNull(player.broadcastAt(t0 + 3000));

        clock.set(t0 + 1500);
        player.tick();
        PlayerState next = player.state();
        assertEquals("b", next.current().id());
        assertEquals(500, next.positionMillis());
        assertEquals(t0 + 1000, next.trackStartAtServerMs());
        assertEquals(t0 + 1500, next.updatedAt());
        assertEquals(cut, next.streamCutSeq(), "natural advances keep the shared stream");
        assertTrue(next.timelineSeq() > seq);
        assertEquals("b@500", offsetTrack(player.broadcastAt(t0 + 1500)));
        verify(library).recordPlay("a");
    }

    @Test
    void skipSchedulesServerTimedSwitchWithoutCuttingStream() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        long seq = player.state().timelineSeq();
        long cut = player.state().streamCutSeq();

        player.skip();
        PlayerState pending = player.state();
        assertEquals("a", pending.current().id());
        assertEquals(t0 + 1500, pending.switchAtServerMs());
        assertEquals("b", pending.switchToTrackId());
        assertEquals(1, pending.queue().size(), "target stays visible until it takes over");
        assertTrue(pending.timelineSeq() > seq);
        assertEquals(cut, pending.streamCutSeq(), "a scheduled skip must not reconnect listeners");

        assertEquals("a@1490", offsetTrack(player.broadcastAt(t0 + 1490)));
        assertEquals("b@0", offsetTrack(player.broadcastAt(t0 + 1500)));
        assertEquals("b@400", offsetTrack(player.broadcastAt(t0 + 1900)));

        clock.set(t0 + 1000);
        player.tick();
        PlayerState beforeSwitch = player.state();
        assertEquals("a", beforeSwitch.current().id());
        assertEquals(1000, beforeSwitch.positionMillis());
        assertEquals(t0 + 1500, beforeSwitch.switchAtServerMs());

        clock.set(t0 + 1500);
        player.tick();
        PlayerState switched = player.state();
        assertEquals("b", switched.current().id());
        assertEquals(0, switched.positionMillis());
        assertEquals(t0 + 1500, switched.trackStartAtServerMs());
        assertEquals(0, switched.switchAtServerMs());
        assertNull(switched.switchToTrackId());
        assertTrue(switched.queue().isEmpty());
        assertEquals(cut, switched.streamCutSeq(), "promotion happens inside the same stream");
        assertTrue(switched.timelineSeq() > pending.timelineSeq());
        verify(library, never()).recordPlay(any());
    }

    @Test
    void skipTwiceBeforeSwitchDropsIntermediateTrack() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        Track c = local("c", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);
        tracks.put("c", c);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.enqueue(c, InsertMode.NORMAL);

        player.skip();
        assertEquals("b", player.state().switchToTrackId());

        clock.set(t0 + 300);
        player.skip();
        PlayerState pending = player.state();
        assertEquals("c", pending.switchToTrackId());
        assertEquals(t0 + 1800, pending.switchAtServerMs());
        assertEquals(1, pending.queue().size());
        assertEquals("c", pending.queue().get(0).track().id(), "the skipped target is dropped");
        assertEquals("a@1700", offsetTrack(player.broadcastAt(t0 + 1700)));
        assertEquals("c@0", offsetTrack(player.broadcastAt(t0 + 1800)));

        clock.set(t0 + 1800);
        player.tick();
        PlayerState switched = player.state();
        assertEquals("c", switched.current().id());
        assertEquals(0, switched.positionMillis());
        assertTrue(switched.queue().isEmpty());
    }

    @Test
    void pauseCancelsScheduledSwitchAndResumeKeepsTargetQueued() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.skip();
        long cutWithPending = player.state().streamCutSeq();

        clock.set(t0 + 500);
        player.pause();
        PlayerState paused = player.state();
        assertFalse(paused.playing());
        assertEquals(500, paused.positionMillis());
        assertEquals(0, paused.switchAtServerMs());
        assertNull(paused.switchToTrackId());
        assertEquals(1, paused.queue().size(), "the pending target returns to plain queue duty");
        assertEquals("b", paused.queue().get(0).track().id());
        assertTrue(paused.streamCutSeq() > cutWithPending, "pause resets the live buffer");
        assertNull(player.broadcastAt(t0 + 600));

        player.play();
        assertTrue(player.state().playing());
        assertEquals("a@700", offsetTrack(player.broadcastAt(t0 + 700)));

        clock.set(t0 + 2500);
        player.tick();
        PlayerState resumed = player.state();
        assertEquals("a", resumed.current().id());
        assertEquals(2500, resumed.positionMillis());
        assertEquals("b", resumed.queue().get(0).track().id());
    }

    @Test
    void queueEditsDoNotRedefineTimelineOrCutBroadcast() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        Track c = local("c", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);
        tracks.put("c", c);

        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.enqueue(c, InsertMode.NORMAL);
        long seq = player.state().timelineSeq();
        long cut = player.state().streamCutSeq();

        player.moveQueue(0, 1);
        assertEquals(seq, player.state().timelineSeq());
        assertEquals(cut, player.state().streamCutSeq());

        QueueEntry first = player.state().queue().get(0);
        player.remove(first.entryId());
        assertEquals(seq, player.state().timelineSeq());
        assertEquals(cut, player.state().streamCutSeq());

        player.clearQueue();
        assertEquals(seq, player.state().timelineSeq());
        assertEquals(cut, player.state().streamCutSeq());

        // Manual timeline moves are the things that bump/cut.
        player.seek(1000);
        PlayerState sought = player.state();
        assertTrue(sought.timelineSeq() > seq);
        assertTrue(sought.streamCutSeq() > cut);
        assertEquals(1000, sought.positionMillis());
        assertEquals(clock.get() - 1000, sought.trackStartAtServerMs());
    }

    @Test
    void playNowSchedulesAheadAndKeepsExistingQueue() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        Track c = local("c", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);
        tracks.put("c", c);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        long cut = player.state().streamCutSeq();

        player.playNow(c);
        PlayerState pending = player.state();
        assertEquals("a", pending.current().id());
        assertEquals("c", pending.switchToTrackId());
        assertEquals(t0 + 1500, pending.switchAtServerMs());
        assertEquals(2, pending.queue().size());
        assertEquals("c", pending.queue().get(0).track().id());
        assertEquals("b", pending.queue().get(1).track().id());
        assertEquals(cut, pending.streamCutSeq());
        assertEquals("c@0", offsetTrack(player.broadcastAt(t0 + 1500)));

        clock.set(t0 + 1500);
        player.tick();
        PlayerState switched = player.state();
        assertEquals("c", switched.current().id());
        assertEquals(0, switched.positionMillis());
        assertEquals(1, switched.queue().size());
        assertEquals("b", switched.queue().get(0).track().id());
    }

    @Test
    void removingPendingTargetCancelsScheduledSwitch() throws Exception {
        Track a = local("a", 10_000);
        Track b = local("b", 10_000);
        tracks.put("a", a);
        tracks.put("b", b);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.skip();
        long seqWithPending = player.state().timelineSeq();
        long cut = player.state().streamCutSeq();
        String targetId = player.state().queue().get(0).entryId();

        player.remove(targetId);
        PlayerState state = player.state();
        assertEquals("a", state.current().id());
        assertEquals(0, state.switchAtServerMs());
        assertNull(state.switchToTrackId());
        assertTrue(state.queue().isEmpty());
        assertTrue(state.timelineSeq() > seqWithPending);
        assertEquals(cut, state.streamCutSeq());
        assertEquals("a@2000", offsetTrack(player.broadcastAt(t0 + 2000)));
    }

    @Test
    void skipToUnreadyTrackStartsImmediatelyAndCutsStream() throws Exception {
        Track a = local("a", 10_000);
        Track r = remote("r");
        tracks.put("a", a);
        tracks.put("r", r);

        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(r, InsertMode.NORMAL);
        long cut = player.state().streamCutSeq();

        player.skip();
        PlayerState started = player.state();
        assertTrue(started.streamCutSeq() > cut, "fallback switch must drop buffered audio");
        assertEquals("r", started.current().id());
        assertTrue(started.buffering());
        PlayerState ready = awaitReady("r");
        assertFalse(ready.radioReady());
        assertNull(player.broadcastAt(clock.get()));
    }

    @Test
    void broadcastChainStopsAtUnreadyQueuedTrack() throws Exception {
        Track a = local("a", 1000);
        Track b = local("b", 2000);
        Track r = remote("r");
        tracks.put("a", a);
        tracks.put("b", b);
        tracks.put("r", r);

        long t0 = clock.get();
        player.enqueue(a, InsertMode.NORMAL);
        awaitReady("a");
        player.enqueue(b, InsertMode.NORMAL);
        player.enqueue(r, InsertMode.NORMAL);

        assertEquals("a@500", offsetTrack(player.broadcastAt(t0 + 500)));
        assertEquals("b@0", offsetTrack(player.broadcastAt(t0 + 1000)));
        assertEquals("b@1500", offsetTrack(player.broadcastAt(t0 + 2500)));
        assertNull(player.broadcastAt(t0 + 3000), "never skip an unready track in the chain");
    }

    @Test
    void radioIsNotReadyForUncachedRemoteTrack() throws Exception {
        Track remote = remote("r1");
        tracks.put("r1", remote);

        player.enqueue(remote, InsertMode.NORMAL);
        PlayerState ready = awaitReady("r1");
        assertFalse(ready.radioReady());
        assertNull(player.broadcastAt(clock.get()));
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
