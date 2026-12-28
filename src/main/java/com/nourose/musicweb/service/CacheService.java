package com.nourose.musicweb.service;

import com.nourose.musicweb.model.Track;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Owns remote downloads. Playback now asks for a cached copy up front, so all
 * songs are local files by the time they play and byte-range seeking works.
 *
 * <p>Playback-critical downloads run on their own single thread so they never
 * wait behind the deliberately slow background prefetch. Background work is
 * spaced out to stay polite to YouTube.
 */
@Service
public class CacheService {

    private static final Logger LOG = LoggerFactory.getLogger(CacheService.class);
    private static final long BACKGROUND_GAP_MILLIS = 8000;

    private final LibraryService library;
    private final YtDlpAudioService ytDlp;
    private final int threshold;
    private final long maxBytes;
    private final ExecutorService urgentExecutor;
    private final ExecutorService backgroundExecutor;
    private final ConcurrentMap<String, Download> downloads = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> trackLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> progress = new ConcurrentHashMap<>();
    /** Last time a cached file was actually streamed, for LRU eviction. */
    private final ConcurrentMap<String, Long> lastAccess = new ConcurrentHashMap<>();
    private final Object paceLock = new Object();
    private long nextBackgroundStartAt;

    public CacheService(LibraryService library,
                        YtDlpAudioService ytDlp,
                        @Value("${musicweb.cache-threshold:3}") int threshold,
                        @Value("${musicweb.cache-max-mb:0}") long maxMb) {
        this.library = library;
        this.ytDlp = ytDlp;
        this.threshold = threshold;
        this.maxBytes = Math.max(0, maxMb) * 1024L * 1024L;
        // Two playback slots so skipping away from a slow download does not block
        // the new track behind the stale one.
        this.urgentExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "music-cache-playback");
            thread.setDaemon(true);
            return thread;
        });
        this.backgroundExecutor = newExecutor("music-cache-background");
    }

    private static ExecutorService newExecutor(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public int threshold() {
        return threshold;
    }

    /** Playback-critical: resolves when the track is ready (or the download failed). */
    public CompletableFuture<Void> ensureReady(Track track) {
        if (track.isLocal() || track.hasCachedFile()) {
            return CompletableFuture.completedFuture(null);
        }
        markQueued(List.of(track.id()));
        return queueDownload(track.id(), false);
    }

    /** Background prefetch: best-effort, paced, never fails playback. */
    public void prefetch(Collection<Track> tracks) {
        if (tracks == null) return;
        List<String> queuedIds = new ArrayList<>();
        for (Track track : tracks) {
            if (track == null || track.isLocal() || track.hasCachedFile()) continue;
            queuedIds.add(track.id());
        }
        if (queuedIds.isEmpty()) return;
        // Mark QUEUED (one library save for the whole batch) before starting any
        // download. Otherwise a download that fails immediately records FAILED
        // and this later write would overwrite it back to a stuck QUEUED.
        markQueued(queuedIds);
        for (String id : queuedIds) {
            queueDownload(id, true).exceptionally(e -> null);
        }
    }

    public long maxBytes() { return maxBytes; }

    /** Record that a cached file is being streamed so eviction prefers truly unused files. */
    public void touch(String trackId) {
        if (trackId != null) {
            lastAccess.put(trackId, System.currentTimeMillis());
        }
    }

    /** Track id → current download percentage (0..100) for active downloads. */
    public Map<String, Integer> progressSnapshot() {
        return Map.copyOf(progress);
    }

    private void markQueued(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        try {
            if (ids.size() == 1) {
                library.markCacheQueued(ids.iterator().next());
            } else {
                library.markCacheQueuedAll(ids);
            }
        } catch (Exception e) {
            LOG.warn("Could not mark tracks as queued: {}", e.getMessage());
        }
    }

    public void afterNaturalFinish(Track track) {
        if (!library.shouldCache(track, threshold)
                && !"FAILED".equalsIgnoreCase(track.cacheStatus())) {
            return;
        }
        markQueued(List.of(track.id()));
        queueDownload(track.id(), true).exceptionally(e -> null);
    }

    public void retry(String trackId) {
        library.resetForRetry(trackId);
        markQueued(List.of(trackId));
        queueDownload(trackId, false);
    }

    /**
     * One download per track. A background download that playback suddenly
     * needs is promoted: it stops waiting for the pacing delay and gets its own
     * slot on the playback thread.
     */
    private CompletableFuture<Void> queueDownload(String trackId, boolean background) {
        Download existing = downloads.get(trackId);
        if (existing != null) {
            if (!background) promote(existing);
            return existing.future;
        }

        Download download = new Download(trackId, background);
        Download raced = downloads.putIfAbsent(trackId, download);
        if (raced != null) {
            if (!background) promote(raced);
            return raced.future;
        }

        ExecutorService executor = background ? backgroundExecutor : urgentExecutor;
        executor.submit(() -> runDownload(download));
        return download.future;
    }

    private void promote(Download download) {
        if (!download.background) return;
        download.background = false;
        // The task may still be queued behind other background work, so give it
        // a second, immediate slot. The per-track lock makes the duplicate safe.
        urgentExecutor.submit(() -> runDownload(download));
    }

    private void runDownload(Download download) {
        String trackId = download.trackId;
        try {
            // Wait for the background pacing slot *outside* the per-track lock so a
            // promoted (playback-critical) duplicate can start immediately.
            if (download.background) paceBackground();
            Object lock = trackLocks.computeIfAbsent(trackId, id -> new Object());
            synchronized (lock) {
                if (download.future.isDone()) {
                    return; // the promoted duplicate already finished this track
                }
                try {
                    download(trackId);
                    download.future.complete(null);
                } catch (Exception e) {
                    download.future.completeExceptionally(e);
                }
            }
        } catch (Exception e) {
            download.future.completeExceptionally(e);
        } finally {
            downloads.remove(trackId, download);
        }
    }

    /** Evicts old remote cache files to stay under {@code musicweb.cache-max-mb}. */
    public void evictIfNeeded(Collection<String> protectIds) {
        if (maxBytes <= 0) return;
        Set<String> protect = protectIds == null ? Set.of() : new HashSet<>(protectIds);
        protect.addAll(downloads.keySet());
        try {
            List<Track> candidates = library.evictableCachedTracks().stream()
                    .filter(t -> !protect.contains(t.id()))
                    .sorted(Comparator.comparingLong(this::lastAccessMillis))
                    .toList();
            long total = cacheBytes(library.evictableCachedTracks());
            for (Track track : candidates) {
                if (total <= maxBytes) break;
                long size = fileBytes(track);
                if (library.evictCache(track.id())) {
                    total -= size;
                    lastAccess.remove(track.id());
                    LOG.info("Evicted cached audio '{}' ({} bytes) to stay under cache limit.", track.title(), size);
                }
            }
        } catch (Exception e) {
            LOG.warn("Cache eviction skipped: {}", e.getMessage());
        }
    }

    private long cacheBytes(Collection<Track> tracks) {
        long total = 0;
        for (Track track : tracks) total += fileBytes(track);
        return total;
    }

    private long fileBytes(Track track) {
        try { return Files.size(library.localPath(track)); }
        catch (Exception ignored) { return 0; }
    }

    private long lastAccessMillis(Track track) {
        long modified;
        try {
            modified = Files.getLastModifiedTime(library.localPath(track)).toMillis();
        } catch (Exception ignored) {
            modified = 0;
        }
        Long streamed = lastAccess.get(track.id());
        return streamed == null ? modified : Math.max(modified, streamed);
    }

    /** Starts background downloads at least {@link #BACKGROUND_GAP_MILLIS} apart. */
    private void paceBackground() {
        long wait;
        synchronized (paceLock) {
            long now = System.currentTimeMillis();
            if (nextBackgroundStartAt < now) nextBackgroundStartAt = now;
            wait = nextBackgroundStartAt - now;
            nextBackgroundStartAt += BACKGROUND_GAP_MILLIS;
        }
        if (wait <= 0) return;
        try {
            TimeUnit.MILLISECONDS.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void download(String trackId) {
        try {
            Track track = library.requireTrack(trackId);
            if (track.isLocal() || track.hasCachedFile()) {
                return;
            }
            Path temp = library.cacheTempPath(trackId);
            progress.remove(trackId);
            ytDlp.downloadTo(track, temp, pct -> progress.put(trackId, pct));
            library.markCacheReady(trackId, temp);
            touch(trackId);
            LOG.info("Cached '{}' locally.", track.title());
            evictIfNeeded(Set.of(trackId));
        } catch (Exception e) {
            LOG.error("Cache failed for {}: {}", trackId, e.getMessage());
            try {
                library.markCacheFailed(trackId);
            } catch (IOException ignored) {
                // Nothing else we can do here.
            }
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new RuntimeException(e);
        } finally {
            progress.remove(trackId);
        }
    }

    @PreDestroy
    public void shutdown() {
        urgentExecutor.shutdownNow();
        backgroundExecutor.shutdownNow();
    }

    private static final class Download {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        final String trackId;
        volatile boolean background;

        Download(String trackId, boolean background) {
            this.trackId = trackId;
            this.background = background;
        }
    }
}
