package com.nourose.musicweb.service;

import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.PlayerState;
import com.nourose.musicweb.model.QueueEntry;
import com.nourose.musicweb.model.RadioPlan;
import com.nourose.musicweb.model.Track;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Server-authoritative player. Browsers send commands; this class owns the
 * clock, the current song, and when the queue advances.
 */
@Service
public class PlayerService {

    private static final Logger LOG = LoggerFactory.getLogger(PlayerService.class);
    /** Upper bound on songs mixed into one /api/radio connection. */
    private static final int RADIO_LOOKAHEAD_LIMIT = 50;

    private final LibraryService library;
    private final EventService events;
    private final CacheService cache;
    private final QueueService queue = new QueueService();
    private final ExecutorService preparation = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "music-play-preparer");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong generation = new AtomicLong();
    private final LongSupplier clock;

    private volatile Track current;
    private volatile boolean playing;
    private volatile boolean buffering;
    private volatile boolean pendingPause;
    private volatile boolean seekable;
    private volatile String playToken;
    private volatile long positionMillis;
    /** Offset at which the next prepared track should start (crossfade handoff). */
    private long pendingStartPositionMillis;
    private volatile long lastTick;
    private int tickCount;
    private final long idleFreezeMillis;
    /** Server-side crossfade used by the continuous radio stream; 0 = hard cuts. */
    private final long radioCrossfadeMillis;
    /** Bumped when a manual action moves the live timeline; natural advances keep it. */
    private long radioEpoch;
    private long lastConnectedAt;
    /** Epoch millis until which the natural end-of-track advance is held for an in-progress crossfade. */
    private volatile long crossfadeHoldUntil;

    @Autowired
    public PlayerService(LibraryService library, EventService events, CacheService cache,
                         @Value("${musicweb.clock.idle-freeze-seconds:120}") long idleFreezeSeconds,
                         @Value("${musicweb.radio.crossfade-seconds:6}") long radioCrossfadeSeconds) {
        this(library, events, cache, idleFreezeSeconds, radioCrossfadeSeconds, System::currentTimeMillis);
    }

    PlayerService(LibraryService library, EventService events, CacheService cache,
                  long idleFreezeSeconds, LongSupplier clock) {
        this(library, events, cache, idleFreezeSeconds, 6, clock);
    }

    PlayerService(LibraryService library, EventService events, CacheService cache,
                  long idleFreezeSeconds, long radioCrossfadeSeconds, LongSupplier clock) {
        this.library = library;
        this.events = events;
        this.cache = cache;
        this.idleFreezeMillis = Math.max(0, idleFreezeSeconds * 1000);
        this.radioCrossfadeMillis = Math.max(0, Math.min(radioCrossfadeSeconds, 30)) * 1000;
        this.clock = clock;
        this.lastTick = clock.getAsLong();
        this.lastConnectedAt = lastTick;
    }

    public long radioCrossfadeMillis() {
        return radioCrossfadeMillis;
    }

    private long now() {
        return clock.getAsLong();
    }

    /**
     * Look up the current library version of a track. Queue entries hold the
     * snapshot from enqueue time, which goes stale as soon as prefetch caches
     * the file or the play count/duration changes; clients use the state
     * snapshot (e.g. {@code cachedFileName}) to decide on preemptive crossfade.
     */
    private Track fresh(Track track) {
        if (track == null) {
            return null;
        }
        try {
            Track currentVersion = library.requireTrack(track.id());
            return currentVersion == null ? track : currentVersion;
        } catch (RuntimeException e) {
            return track;
        }
    }

    private List<Track> freshQueue(int limit) {
        List<Track> result = new ArrayList<>();
        for (Track track : queue.peek(limit)) {
            result.add(fresh(track));
        }
        return result;
    }

    public synchronized PlayerState state() {
        long duration = current != null && current.durationMillis() != null
                ? current.durationMillis() : 0L;
        List<QueueEntry> queueView = new ArrayList<>();
        for (QueueEntry entry : queue.snapshot()) {
            Track currentVersion = fresh(entry.track());
            queueView.add(currentVersion == entry.track()
                    ? entry : new QueueEntry(entry.entryId(), currentVersion));
        }
        return new PlayerState(current, playing, playToken, List.copyOf(queueView),
                positionMillis, duration, now(), buffering, seekable,
                isRadioReady(current), radioEpoch);
    }

    /** A track can be mixed into the continuous radio stream once its file and duration are known. */
    static boolean isRadioReady(Track track) {
        if (track == null || !(track.isLocal() || track.hasCachedFile())) {
            return false;
        }
        Long duration = track.durationMillis();
        return duration != null && duration > 0;
    }

    /**
     * Length of the crossfade between two ready tracks, clamped so short clips
     * (or tests) still leave most of each track audible. 0 disables the fade.
     */
    static long effectiveFadeMillis(long configuredMillis, long previousMillis, long nextMillis) {
        if (configuredMillis <= 0 || previousMillis <= 0 || nextMillis <= 0) {
            return 0;
        }
        return Math.min(configuredMillis, Math.min(previousMillis, nextMillis) / 3);
    }

    private long radioHandoffOffset() {
        if (radioCrossfadeMillis <= 0 || !playing || current == null || !isRadioReady(current)) {
            return 0;
        }
        List<Track> peek = queue.peek(1);
        if (peek.isEmpty()) {
            return 0;
        }
        Track next = fresh(peek.get(0));
        if (!isRadioReady(next)) {
            return 0;
        }
        return effectiveFadeMillis(radioCrossfadeMillis, current.durationMillis(), next.durationMillis());
    }

    /** Adds elapsed time since the last tick so radio joins are not up to 500 ms behind. */
    private long livePositionMillis(long durationMillis) {
        long position = positionMillis;
        if (playing && lastTick > 0) {
            position += Math.max(0L, now() - lastTick);
        }
        return Math.max(0L, Math.min(position, durationMillis));
    }

    /**
     * Snapshot for a new /api/radio connection: the live position in the
     * current track plus every consecutive ready queued track, with the same
     * crossfade lengths the clock assumes when it advances naturally.
     */
    public synchronized RadioPlan radioPlan() {
        if (!playing || buffering || current == null || !isRadioReady(current)) {
            return null;
        }
        long currentDuration = current.durationMillis();
        long live = livePositionMillis(currentDuration);
        long remaining = Math.max(0L, currentDuration - live);

        List<Track> chain = new ArrayList<>();
        chain.add(current);
        for (Track queued : queue.peek(RADIO_LOOKAHEAD_LIMIT)) {
            Track next = fresh(queued);
            if (!isRadioReady(next)) {
                break; // keep queue order: never skip an unready track
            }
            chain.add(next);
        }
        List<Long> fades = new ArrayList<>();
        for (int i = 0; i + 1 < chain.size(); i++) {
            fades.add(effectiveFadeMillis(radioCrossfadeMillis,
                    chain.get(i).durationMillis(), chain.get(i + 1).durationMillis()));
        }

        int startIndex = 0;
        long startOffset = live;
        if (chain.size() > 1) {
            long firstFade = fades.get(0);
            if (remaining <= firstFade) {
                // The crossfade into the next song is already underway; join it
                // at the offset that matches the server clock a moment later.
                startIndex = 1;
                startOffset = Math.max(0L, firstFade - remaining);
                fades.remove(0);
            }
        }
        if (startIndex == 0) {
            // Avoid -ss exactly at EOF: leave a tiny tail so ffmpeg produces audio.
            startOffset = Math.min(startOffset, Math.max(0L, currentDuration - 50L));
        }
        List<RadioPlan.Segment> segments = new ArrayList<>();
        for (int i = startIndex; i < chain.size(); i++) {
            long fadeOut = (i - startIndex) < fades.size() ? fades.get(i - startIndex) : 0L;
            segments.add(new RadioPlan.Segment(chain.get(i), i == startIndex ? startOffset : 0L, fadeOut));
        }
        return new RadioPlan(List.copyOf(segments));
    }

    private void bumpRadioEpoch() {
        radioEpoch += 1;
    }

    public synchronized void enqueue(Track track, InsertMode mode) {
        queue.enqueue(track, mode);
        bumpRadioEpoch(); // the radio stream's upcoming queue changed
        if (current == null && !buffering) {
            start(queue.next());
            return;
        }
        publish();
        cache.prefetch(freshQueue(5));
    }

    public synchronized void enqueueAll(Collection<Track> tracks, InsertMode mode) {
        queue.enqueueAll(tracks, mode);
        bumpRadioEpoch();
        if (current == null && !buffering) {
            start(queue.next());
            return;
        }
        publish();
        cache.prefetch(freshQueue(5));
    }

    public synchronized void playNow(Track track) {
        queue.enqueue(track, InsertMode.NEXT);
        bumpRadioEpoch();
        start(queue.next());
    }

    public synchronized void play() {
        play(null);
    }

    /** {@code clientId} is the device that issued the command, or null for server-initiated. */
    public synchronized void play(String clientId) {
        bumpRadioEpoch(); // resume from the current live position, not buffered audio
        if (current == null) {
            start(queue.next());
            return;
        }
        pendingPause = false;
        playing = true;
        lastTick = now();
        LOG.info("Play track id={} title='{}' by={} buffering={}", current.id(), current.title(),
                clientId == null ? "server" : clientId, buffering);
        publish();
    }

    public synchronized void pause() {
        pause(null);
    }

    /** {@code clientId} is the device that issued the command, or null for server-initiated. */
    public synchronized void pause(String clientId) {
        if (current != null) {
            LOG.info("Pause track id={} title='{}' by={} buffering={} playing={} pendingPause={}",
                    current.id(), current.title(), clientId == null ? "server" : clientId,
                    buffering, playing, pendingPause);
        }
        if (buffering) {
            pendingPause = true;
        }
        playing = false;
        bumpRadioEpoch();
        publish();
    }

    public synchronized void setPlaying(boolean value) {
        if (value) {
            play(null);
        } else {
            pause(null);
        }
    }

    public synchronized void skip() {
        if (current != null) {
            LOG.info("Skip requested for track id={} title='{}'", current.id(), current.title());
        }
        bumpRadioEpoch();
        start(queue.next());
    }

    public synchronized void seek(long positionMillis) {
        seek(null, positionMillis);
    }

    public synchronized void seek(String token, long positionMillis) {
        if (current == null || buffering || !seekable) {
            return;
        }
        if (token != null && (playToken == null || !token.equals(playToken))) {
            LOG.debug("Ignoring stale seek for token {}", token);
            return;
        }
        long duration = current.durationMillis() == null ? 0L : current.durationMillis();
        long safePosition = Math.max(0L, positionMillis);
        long max = duration > 0 ? duration : safePosition;
        if (duration > 0) {
            max = duration;
        }
        this.positionMillis = Math.max(0L, Math.min(safePosition, max));
        lastTick = now();
        crossfadeHoldUntil = 0L;
        bumpRadioEpoch();
        publish();
    }

    /** Browser "ended" is only a fast path; the server clock is authoritative. */
    public synchronized void finished(String token) {
        finished(token, 0L);
    }

    /**
     * Natural finish / crossfade handoff. {@code startPositionMillis} lets a
     * master that already crossfaded into the next track start the server clock
     * at the offset that has actually been heard, keeping listeners in sync.
     */
    public synchronized void finished(String token, long startPositionMillis) {
        if (token == null || !token.equals(playToken) || current == null || buffering) {
            return;
        }
        crossfadeHoldUntil = 0L;
        long offset = Math.max(0L, startPositionMillis);
        LOG.info("Natural finish track id={} title='{}' startOffsetMs={}", current.id(), current.title(), offset);
        advanceNatural(offset);
    }

    /**
     * The master has begun a crossfade into the next track. Hold the server's
     * natural end-of-track advance for {@code holdMillis} so the master's
     * {@link #finished(String, long)} handoff (with the already-played offset)
     * wins instead of the server clock cutting the outgoing track short.
     */
    public synchronized void beginCrossfade(long holdMillis) {
        beginCrossfade(null, holdMillis);
    }

    public synchronized void beginCrossfade(String token, long holdMillis) {
        if (current == null || buffering || !playing) {
            return;
        }
        if (token != null && (playToken == null || !token.equals(playToken))) {
            LOG.debug("Ignoring stale crossfade hold for token {}", token);
            return;
        }
        long safeHold = Math.max(0L, Math.min(holdMillis, 120_000L));
        crossfadeHoldUntil = now() + safeHold;
        LOG.info("Crossfade hold {}ms track id={} title='{}'", safeHold, current.id(), current.title());
    }

    /**
     * The master reports its actual audio-clock position. Nudge the server clock
     * toward it so the two do not drift apart (the master is the source of truth
     * for playback). Only apply a meaningful correction, and clamp to the track
     * bounds, so a stale or noisy report cannot yank listeners around.
     */
    public synchronized void reportPosition(long reportedMillis) {
        reportPosition(null, reportedMillis);
    }

    public synchronized void reportPosition(String token, long reportedMillis) {
        if (current == null || buffering || !playing || !seekable) {
            return;
        }
        if (token != null && (playToken == null || !token.equals(playToken))) {
            LOG.debug("Ignoring stale position report for token {}", token);
            return;
        }
        Long duration = current.durationMillis();
        if (duration == null || duration <= 0) {
            return;
        }
        long clamped = Math.max(0L, Math.min(reportedMillis, duration));
        long drift = clamped - positionMillis;
        // Ignore tiny jitter; correct a real divergence.
        if (Math.abs(drift) < 750) {
            return;
        }
        // Ignore absurd jumps from stale/malformed clients; normal drift is small.
        if (Math.abs(drift) > 30_000L) {
            LOG.warn("Ignoring implausible master position report track id={} title='{}' driftMs={} reportedMs={}",
                    current.id(), current.title(), drift, reportedMillis);
            return;
        }
        positionMillis = clamped;
        lastTick = now();
        LOG.info("Master position report track id={} title='{}' driftMs={}", current.id(), current.title(), drift);
    }

    public synchronized void stop() {
        LOG.info("Stop requested; clearing queue and current track.");
        generation.incrementAndGet();
        current = null;
        playing = false;
        buffering = false;
        pendingPause = false;
        crossfadeHoldUntil = 0L;
        seekable = false;
        playToken = null;
        positionMillis = 0;
        lastTick = now();
        queue.clear();
        bumpRadioEpoch();
        publish();
    }

    public synchronized void remove(String entryId) {
        queue.remove(entryId);
        bumpRadioEpoch();
        publish();
    }

    /** Clears songs waiting in the queue without stopping the current track. */
    public synchronized void clearQueue() {
        queue.clear();
        bumpRadioEpoch();
        publish();
    }

    public synchronized void moveQueue(int from, int to) {
        if (queue.move(from, to)) {
            cache.prefetch(freshQueue(5));
            bumpRadioEpoch();
            publish();
        }
    }

    public synchronized Track markDuration(String trackId, long durationMillis) {
        Track updated = library.updateDuration(trackId, durationMillis);
        if (current != null && current.id().equals(trackId)) {
            current = updated;
            publish();
        }
        return updated;
    }

    /** Advances the queue from the server clock, not from a browser tab. */
    @Scheduled(fixedDelayString = "${musicweb.clock.tick-ms:500}")
    public void tick() {
        long nowMillis = now();
        PlayerState snapshot = null;
        synchronized (this) {
            int connected = events.connectedCount();
            if (connected > 0) {
                lastConnectedAt = nowMillis;
            }
            // Mobile browsers drop SSE for a while when the screen locks. Keep
            // the station running through that gap; only freeze after a real
            // idle period so returning listeners do not jump into a song that
            // has been silently advancing for hours.
            boolean idle = idleFreezeMillis > 0 && connected == 0
                    && nowMillis - lastConnectedAt >= idleFreezeMillis;
            // Paused / still preparing / nobody listening: freeze the clock.
            if (!playing || buffering || current == null || idle) {
                lastTick = nowMillis;
                return;
            }
            Long duration = current.durationMillis();
            if (duration == null || duration <= 0) {
                lastTick = nowMillis; // waiting for loadedmetadata from the master
                return;
            }
            positionMillis += Math.max(0, nowMillis - lastTick);
            lastTick = nowMillis;
            if (positionMillis >= duration) {
                if (crossfadeHoldUntil > nowMillis) {
                    // A crossfade is in flight; let the master's finished(offset)
                    // handoff advance the queue so the outgoing track is not cut.
                    positionMillis = duration;
                    return;
                }
                // Radio already faded into the next track; start its clock at the
                // offset listeners have heard so new joins line up with them.
                advanceNatural(radioHandoffOffset()); // publishes internally
                return;
            }
            if (++tickCount % 2 == 0) {
                snapshot = state();
            }
        }
        if (snapshot != null) {
            events.publishPosition(snapshot); // lightweight 1/sec sync outside lock
        }
    }

    private void start(QueueEntry entry) {
        start(entry, 0L);
    }

    private void start(QueueEntry entry, long startPositionMillis) {
        long gen = generation.incrementAndGet();
        Track next = entry == null ? null : library.requireTrack(entry.track().id());
        current = next;
        playing = false;
        buffering = next != null;
        pendingPause = false;
        crossfadeHoldUntil = 0L;
        seekable = next != null && (next.isLocal() || next.hasCachedFile());
        playToken = null;
        positionMillis = 0;
        pendingStartPositionMillis = next == null ? 0L : Math.max(0L, startPositionMillis);
        lastTick = now();
        if (next == null) {
            LOG.info("Playback idle: queue empty.");
        } else {
            LOG.info("Preparing track id={} title='{}'", next.id(), next.title());
        }
        publish();
        if (next != null) {
            preparation.submit(() -> prepare(gen, next));
        }
    }

    private void prepare(long gen, Track track) {
        boolean timedOut = false;
        CompletableFuture<Void> readyFuture = cache.ensureReady(track);
        long deadline = now() + TimeUnit.MINUTES.toMillis(5);
        try {
            // Poll in short slices so a skip/stop can release the single preparation
            // thread immediately instead of waiting behind a stale download.
            while (true) {
                if (gen != generation.get()) {
                    return;
                }
                long remaining = deadline - now();
                if (remaining <= 0) {
                    timedOut = true;
                    LOG.warn("Timed out preparing '{}' after 5 minutes; falling back to live stream.", track.title());
                    break;
                }
                try {
                    readyFuture.get(Math.min(remaining, 500), TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException stillWaiting) {
                    // Still current; check the generation again shortly.
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Preparation interrupted for '{}'.", track.title());
        } catch (Exception e) {
            // Live stream is still a fallback; it just cannot be seeked.
            LOG.warn("Could not cache '{}' before playback: {}", track.title(), e.getMessage());
        }
        List<Track> upcoming;
        synchronized (this) {
            if (gen != generation.get()) {
                return; // a newer song or stop won while this one was preparing
            }
            Track ready;
            try {
                ready = library.requireTrack(track.id());
            } catch (RuntimeException e) {
                ready = track;
            }
            current = ready;
            seekable = ready.isLocal() || ready.hasCachedFile();
            buffering = false;
            playing = !pendingPause;
            pendingPause = false;
            playToken = UUID.randomUUID().toString();
            long startAt = seekable ? pendingStartPositionMillis : 0L;
            Long duration = ready.durationMillis();
            if (duration != null && duration > 0) {
                startAt = Math.min(startAt, duration);
            }
            positionMillis = Math.max(0L, startAt);
            pendingStartPositionMillis = 0L;
            lastTick = now();
            upcoming = freshQueue(5);
            if (timedOut && !seekable) {
                LOG.info("Playing '{}' via live fallback after prepare timeout; seeking disabled.", ready.title());
            }
            LOG.info("Ready track id={} title='{}' seekable={} playing={}", ready.id(), ready.title(), seekable, playing);
            publish();
        }
        cache.prefetch(upcoming);
        cache.evictIfNeeded(protectCacheIds());
    }

    private void advanceNatural() {
        advanceNatural(0L);
    }

    private void advanceNatural(long startPositionMillis) {
        Track finished = current;
        if (finished != null) {
            Track updated;
            try {
                updated = library.recordPlay(finished.id());
            } catch (IOException e) {
                updated = finished;
            }
            cache.afterNaturalFinish(updated);
        }
        start(queue.next(), startPositionMillis);
        cache.evictIfNeeded(protectCacheIds());
    }

    private java.util.Collection<String> protectCacheIds() {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        if (current != null) ids.add(current.id());
        for (Track t : queue.peek(5)) ids.add(t.id());
        return ids;
    }

    /**
     * Capture state under caller lock, then publish outside to avoid blocking
     * player/control commands on slow SSE clients.
     */
    private void publish() {
        PlayerState snapshot = state();
        // If caller holds this monitor, release it for the network send by deferring.
        // (Java monitors are reentrant but we can't "unlock for callback" here; callers
        // that need true out-of-lock publish use publishSnapshot.)
        events.publish(snapshot);
    }

    @PreDestroy
    public void shutdown() {
        preparation.shutdownNow();
    }
}
