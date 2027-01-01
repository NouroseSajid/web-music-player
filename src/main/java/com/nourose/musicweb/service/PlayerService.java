package com.nourose.musicweb.service;

import com.nourose.musicweb.model.BroadcastPoint;
import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.PlayerState;
import com.nourose.musicweb.model.QueueEntry;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Server-authoritative player. Browsers send commands; this class owns the
 * clock, the current song, and when the queue advances.
 *
 * <p>The single broadcast encoder ({@link RadioStreamService}) asks this class
 * what is audible at any server time via {@link #broadcastAt(long)}. Manual
 * timeline moves (skip, play-now) are scheduled a short lead time in the
 * future so the shared stream cuts at an exact frame boundary for every
 * listener at once, instead of anyone reconnecting.
 */
@Service
public class PlayerService {

    private static final Logger LOG = LoggerFactory.getLogger(PlayerService.class);
    /** Upper bound on songs followed when answering {@link #broadcastAt(long)}. */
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
    /** Offset at which the next prepared track should start (master crossfade handoff). */
    private long pendingStartPositionMillis;
    private volatile long lastTick;
    private int tickCount;
    private final long idleFreezeMillis;
    /** Monotonic timeline version, bumped whenever the timeline is redefined. */
    private long timelineSeq;
    /** Bumped whenever future broadcast audio may differ (schedule/queue changes). */
    private volatile long timelineRevision;
    /** Bumped when the live shared stream must drop what it has buffered. */
    private volatile long cutSeq;
    private final long radioSkipLeadMillis;
    private long lastConnectedAt;
    /** Epoch millis until which the natural end-of-track advance is held for an in-progress crossfade. */
    private volatile long crossfadeHoldUntil;

    /** Scheduled manual transition (skip / play-now); takes over at {@link #pendingSwitchAt}. */
    private QueueEntry pendingEntry;
    private Track pendingTrack;
    private long pendingSwitchAt;

    private final ScheduledExecutorService switcher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "music-switch");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public PlayerService(LibraryService library, EventService events, CacheService cache,
                         @Value("${musicweb.clock.idle-freeze-seconds:120}") long idleFreezeSeconds,
                         @Value("${musicweb.radio.skip-lead-ms:1500}") long radioSkipLeadMillis) {
        this(library, events, cache, idleFreezeSeconds, radioSkipLeadMillis, System::currentTimeMillis);
    }

    PlayerService(LibraryService library, EventService events, CacheService cache,
                  long idleFreezeSeconds, LongSupplier clock) {
        this(library, events, cache, idleFreezeSeconds, 1500, clock);
    }

    PlayerService(LibraryService library, EventService events, CacheService cache,
                  long idleFreezeSeconds, long radioSkipLeadMillis, LongSupplier clock) {
        this.library = library;
        this.events = events;
        this.cache = cache;
        this.idleFreezeMillis = Math.max(0, idleFreezeSeconds * 1000);
        this.radioSkipLeadMillis = Math.max(0, radioSkipLeadMillis);
        this.clock = clock;
        this.lastTick = clock.getAsLong();
        this.lastConnectedAt = lastTick;
    }

    /** Monotonic counter bumped whenever the shared broadcast must drop what it buffered. */
    public long cutSeq() {
        return cutSeq;
    }

    /** Changes whenever the mapping from server time to audio may have changed. */
    public long timelineRevision() {
        return timelineRevision;
    }

    private void bumpTimelineRevision() {
        timelineRevision += 1;
    }

    private void bumpTimelineSeq() {
        timelineSeq += 1;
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
        long nowMillis = now();
        long duration = current != null && current.durationMillis() != null
                ? current.durationMillis() : 0L;
        long livePosition = current == null ? 0L : positionAt(nowMillis, duration);
        long trackStartAt = current == null ? 0L : nowMillis - livePosition;
        List<QueueEntry> queueView = new ArrayList<>();
        for (QueueEntry entry : queue.snapshot()) {
            Track currentVersion = fresh(entry.track());
            queueView.add(currentVersion == entry.track()
                    ? entry : new QueueEntry(entry.entryId(), currentVersion));
        }
        return new PlayerState(current, playing, playToken, List.copyOf(queueView),
                livePosition, duration, nowMillis, buffering, seekable,
                isRadioReady(current), timelineSeq, trackStartAt,
                pendingEntry == null ? 0L : pendingSwitchAt,
                pendingEntry == null ? null : pendingEntry.track().id(),
                cutSeq);
    }

    /** A track can be mixed into the continuous broadcast once its file and duration are known. */
    static boolean isRadioReady(Track track) {
        if (track == null || !(track.isLocal() || track.hasCachedFile())) {
            return false;
        }
        Long duration = track.durationMillis();
        return duration != null && duration > 0;
    }

    /** Position inside the current track at {@code atMillis} on the server clock. */
    private long positionAt(long atMillis, long durationMillis) {
        long position = positionMillis;
        if (playing && lastTick > 0) {
            position += Math.max(0L, atMillis - lastTick);
        }
        if (durationMillis > 0) {
            position = Math.min(position, durationMillis);
        }
        return Math.max(0L, position);
    }

    private long livePositionMillis(long durationMillis) {
        return positionAt(now(), durationMillis);
    }

    /**
     * What the single shared broadcast should play at {@code atMillis} (server
     * clock). Returns {@code null} when nothing is audible (paused, buffering,
     * idle or ran out of ready tracks). The broadcast producer and the server
     * clock derive from the same timeline, so natural boundaries and scheduled
     * skips line up with the state clients receive.
     */
    public synchronized BroadcastPoint broadcastAt(long atMillis) {
        if (!playing || buffering) {
            return null;
        }
        Track base;
        long basePosition;
        long baseTime;
        boolean includeQueue = true;
        if (pendingEntry != null && atMillis >= pendingSwitchAt) {
            base = pendingTrack;
            basePosition = 0L;
            baseTime = pendingSwitchAt;
        } else {
            base = current;
            basePosition = positionMillis;
            baseTime = lastTick;
            if (pendingEntry != null) {
                // A scheduled switch ends this track's chain; nothing else plays before it.
                includeQueue = false;
            }
        }
        if (base == null || !isRadioReady(base)) {
            return null;
        }
        long duration = base.durationMillis();
        long position = basePosition + (atMillis - baseTime);
        if (position < 0L) {
            position = 0L;
        }
        if (position < duration) {
            return new BroadcastPoint(base, position);
        }
        return broadcastInChain(base, position, includeQueue);
    }

    /**
     * Follows consecutive radio-ready queued tracks with gapless cuts at each
     * track's exact duration. The timing matches {@link #tick()} advancing at
     * the same boundary, so audio and state never disagree about which track or
     * offset is live.
     */
    private BroadcastPoint broadcastInChain(Track first, long positionFromFirstStart, boolean includeQueue) {
        List<Track> chain = new ArrayList<>();
        chain.add(first);
        if (includeQueue) {
            for (Track queued : queue.peek(RADIO_LOOKAHEAD_LIMIT)) {
                Track next = fresh(queued);
                if (!isRadioReady(next)) {
                    break; // keep queue order: never skip an unready track
                }
                chain.add(next);
            }
        }
        long elapsed = positionFromFirstStart;
        for (Track track : chain) {
            long duration = track.durationMillis();
            if (elapsed < duration) {
                return new BroadcastPoint(track, elapsed);
            }
            elapsed -= duration;
            if (!includeQueue) {
                return null;
            }
        }
        return null;
    }

    public synchronized void enqueue(Track track, InsertMode mode) {
        queue.enqueue(track, mode);
        bumpTimelineRevision(); // the upcoming chain changed
        if (current == null && !buffering) {
            start(queue.next());
            return;
        }
        publish();
        cache.prefetch(freshQueue(5));
    }

    public synchronized void enqueueAll(Collection<Track> tracks, InsertMode mode) {
        queue.enqueueAll(tracks, mode);
        bumpTimelineRevision();
        if (current == null && !buffering) {
            start(queue.next());
            return;
        }
        publish();
        cache.prefetch(freshQueue(5));
    }

    public synchronized void playNow(Track track) {
        boolean canSchedule = playing && !buffering && current != null && isRadioReady(current);
        discardPending();
        queue.enqueue(track, InsertMode.NEXT);
        QueueEntry target = queue.peekNext();
        Track targetTrack = target == null ? null : fresh(target.track());
        if (canSchedule && target != null && targetTrack != null && isRadioReady(targetTrack)) {
            scheduleSwitch(target, targetTrack, nextSwitchAt());
            return;
        }
        start(queue.next());
    }

    public synchronized void play() {
        play(null);
    }

    /** {@code clientId} is the device that issued the command, or null for server-initiated. */
    public synchronized void play(String clientId) {
        if (current == null) {
            start(queue.next());
            return;
        }
        if (playing && !buffering) {
            return; // already playing; keep the timeline and any scheduled switch
        }
        discardPending();
        pendingPause = false;
        playing = true;
        if (!buffering) {
            lastTick = now(); // resume from the paused position
        }
        bumpTimelineSeq();
        if (!buffering) {
            cutSeq += 1; // resume from the server's live position, not stale buffered audio
        }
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
        if (current != null && playing && !buffering) {
            Long duration = current.durationMillis();
            positionMillis = livePositionMillis(duration == null ? 0L : duration);
        }
        discardPending();
        playing = false;
        lastTick = now();
        bumpTimelineSeq();
        cutSeq += 1;
        publish();
    }

    public synchronized void setPlaying(boolean value) {
        if (value) {
            play(null);
        } else {
            pause(null);
        }
    }

    /**
     * Skips the current track. On a playing broadcast the next track is
     * scheduled a short lead time ahead on the shared timeline: the server
     * keeps playing the old track until then and cuts every listener to the
     * new track at the same frame, so no client has to reconnect.
     */
    public synchronized void skip() {
        if (current != null) {
            LOG.info("Skip requested for track id={} title='{}'", current.id(), current.title());
        }
        if (pendingEntry != null && now() >= pendingSwitchAt) {
            promotePendingIfDue();
        }
        if (pendingEntry != null) {
            // A second skip while a transition is pending: drop the already
            // skipped target and aim at the track after it.
            queue.remove(pendingEntry.entryId());
            discardPending();
        }
        boolean canSchedule = playing && !buffering && current != null && isRadioReady(current);
        QueueEntry target = queue.peekNext();
        if (target == null) {
            start(null);
            return;
        }
        Track targetTrack = fresh(target.track());
        if (canSchedule && targetTrack != null && isRadioReady(targetTrack)) {
            scheduleSwitch(target, targetTrack, nextSwitchAt());
            return;
        }
        QueueEntry taken = queue.take(target.entryId());
        start(taken != null ? taken : target);
    }

    /** Server time of the next scheduled manual switch: a short lead, or track end if sooner. */
    private long nextSwitchAt() {
        long nowMillis = now();
        long switchAt = nowMillis + radioSkipLeadMillis;
        if (current != null && playing && !buffering) {
            Long duration = current.durationMillis();
            if (duration != null && duration > 0) {
                long remaining = Math.max(0L, duration - livePositionMillis(duration));
                long endAt = nowMillis + remaining;
                if (endAt < switchAt) {
                    switchAt = Math.max(nowMillis, endAt);
                }
            }
        }
        return switchAt;
    }

    /** Cancels a scheduled switch; the target (if still queued) stays queued. */
    private boolean discardPending() {
        if (pendingEntry == null) {
            return false;
        }
        pendingEntry = null;
        pendingTrack = null;
        pendingSwitchAt = 0L;
        bumpTimelineRevision();
        return true;
    }

    private void scheduleSwitch(QueueEntry entry, Track track, long switchAt) {
        pendingEntry = entry;
        pendingTrack = track;
        pendingSwitchAt = switchAt;
        bumpTimelineSeq();
        bumpTimelineRevision();
        LOG.info("Scheduled switch to track id={} title='{}' at {} (in {} ms)",
                track.id(), track.title(), switchAt, switchAt - now());
        publish();
        schedulePromotion(switchAt);
    }

    private void schedulePromotion(long switchAt) {
        long delay = Math.max(0L, switchAt - now());
        try {
            switcher.schedule(() -> {
                promotePendingIfDue();
                synchronized (this) {
                    if (pendingEntry != null && pendingSwitchAt == switchAt && now() < pendingSwitchAt) {
                        schedulePromotion(switchAt); // timer fired early
                    }
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // Shutting down; tick() still promotes.
        }
    }

    /** Promotes a scheduled skip/play-now once the server clock reaches it. */
    public synchronized void promotePendingIfDue() {
        if (pendingEntry == null || now() < pendingSwitchAt) {
            return;
        }
        QueueEntry entry = pendingEntry;
        long switchAt = pendingSwitchAt;
        pendingEntry = null;
        pendingTrack = null;
        pendingSwitchAt = 0L;
        bumpTimelineRevision();
        QueueEntry taken = queue.take(entry.entryId());
        Track track = fresh(taken != null ? taken.track() : entry.track());
        if (track != null && isRadioReady(track)) {
            LOG.info("Switching to scheduled track id={} title='{}'", track.id(), track.title());
            activate(track, 0L, switchAt);
            cache.prefetch(freshQueue(5));
            cache.evictIfNeeded(protectCacheIds());
        } else {
            start(taken != null ? taken : entry, 0L);
        }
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
        discardPending();
        this.positionMillis = Math.max(0L, Math.min(safePosition, max));
        lastTick = now();
        crossfadeHoldUntil = 0L;
        bumpTimelineSeq();
        cutSeq += 1;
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
        discardPending();
        crossfadeHoldUntil = 0L;
        long offset = Math.max(0L, startPositionMillis);
        LOG.info("Natural finish track id={} title='{}' startOffsetMs={}", current.id(), current.title(), offset);
        // The handoff anchor differs from the pure chain prediction, so the
        // broadcast producer must regenerate frames after this point.
        bumpTimelineRevision();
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
        long drift = clamped - livePositionMillis(duration);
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
        bumpTimelineRevision(); // future broadcast frames must follow the corrected clock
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
        discardPending();
        bumpTimelineRevision();
        bumpTimelineSeq();
        cutSeq += 1;
        publish();
    }

    public synchronized void remove(String entryId) {
        boolean removed = queue.remove(entryId);
        if (pendingEntry != null && pendingEntry.entryId().equals(entryId)) {
            discardPending();
            bumpTimelineSeq(); // cancels the scheduled switch
        } else if (removed) {
            bumpTimelineRevision();
        }
        publish();
    }

    /** Clears songs waiting in the queue without stopping the current track. */
    public synchronized void clearQueue() {
        boolean hadPending = pendingEntry != null;
        queue.clear();
        discardPending();
        if (hadPending) {
            bumpTimelineSeq();
        }
        bumpTimelineRevision();
        publish();
    }

    public synchronized void moveQueue(int from, int to) {
        if (queue.move(from, to)) {
            bumpTimelineRevision();
            cache.prefetch(freshQueue(5));
            publish();
        }
    }

    public synchronized Track markDuration(String trackId, long durationMillis) {
        Track updated = library.updateDuration(trackId, durationMillis);
        if (current != null && current.id().equals(trackId)) {
            current = updated;
            bumpTimelineRevision(); // the end-of-track boundary (and chain timing) moved
            publish();
        }
        return updated;
    }

    /** Advances the queue from the server clock, not from a browser tab. */
    @Scheduled(fixedDelayString = "${musicweb.clock.tick-ms:500}")
    public void tick() {
        promotePendingIfDue();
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
            long prevPosition = positionMillis;
            // Wall time at which the current track reaches its end; the next
            // track's timeline is anchored there so state and shared audio agree.
            long boundaryAt = lastTick + Math.max(0L, duration - prevPosition);
            positionMillis = prevPosition + Math.max(0, nowMillis - lastTick);
            lastTick = nowMillis;
            if (positionMillis >= duration) {
                long anchor = boundaryAt;
                if (crossfadeHoldUntil > 0L) {
                    if (crossfadeHoldUntil > nowMillis) {
                        // A crossfade is in flight; let the master's finished(offset)
                        // handoff advance the queue so the outgoing track is not cut.
                        positionMillis = duration;
                        return;
                    }
                    // The hold expired without a master handoff: start the next
                    // track now at offset 0 and re-anchor the broadcast.
                    anchor = nowMillis;
                    crossfadeHoldUntil = 0L;
                    bumpTimelineRevision();
                }
                // A pending target, if any, is the queue head; consuming it here
                // keeps the timeline and the audio chain consistent.
                discardPending();
                advanceNatural(0L, anchor); // publishes internally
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
        cutSeq += 1; // the shared stream must drop its buffered audio while we prepare
        bumpTimelineRevision();
        bumpTimelineSeq();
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
            bumpTimelineSeq();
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

    private void advanceNatural(long startPositionMillis) {
        advanceNatural(startPositionMillis, now());
    }

    /**
     * Advances past the finished track. {@code clockBaseMillis} is the wall
     * time at which the next track's offset {@code startPositionMillis} is
     * audible (the exact previous end time on a natural advance, {@code now}
     * for a crossfade handoff from the master).
     */
    private void advanceNatural(long startPositionMillis, long clockBaseMillis) {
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
        QueueEntry entry = queue.next();
        Track next = entry == null ? null : fresh(entry.track());
        if (next != null && isRadioReady(next)) {
            // Radio-ready: switch state synchronously at the exact timeline
            // anchor so no buffering flicker interrupts the shared stream.
            activate(next, startPositionMillis, clockBaseMillis);
            cache.prefetch(freshQueue(5));
        } else {
            start(entry, startPositionMillis);
        }
        cache.evictIfNeeded(protectCacheIds());
    }

    /**
     * Makes an already radio-ready track current at a known timeline anchor
     * without going through the async prepare step. {@code lastTick} is set to
     * {@code clockBaseMillis} (possibly a little in the past) so live position
     * math includes any elapsed time since the anchor.
     */
    private void activate(Track next, long startPositionMillis, long clockBaseMillis) {
        generation.incrementAndGet(); // cancel any in-flight prepare
        bumpTimelineSeq();
        current = next;
        seekable = true;
        buffering = false;
        pendingPause = false;
        crossfadeHoldUntil = 0L;
        playToken = UUID.randomUUID().toString();
        long startAt = Math.max(0L, startPositionMillis);
        Long duration = next.durationMillis();
        if (duration != null && duration > 0) {
            startAt = Math.min(startAt, duration);
        }
        positionMillis = startAt;
        pendingStartPositionMillis = 0L;
        lastTick = clockBaseMillis;
        LOG.info("Ready track id={} title='{}' seekable=true playing={}", next.id(), next.title(), playing);
        publish();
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
        events.publish(snapshot);
    }

    @PreDestroy
    public void shutdown() {
        preparation.shutdownNow();
        switcher.shutdownNow();
    }
}
