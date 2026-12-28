package com.nourose.musicweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nourose.musicweb.model.LibrarySnapshot;
import com.nourose.musicweb.model.Playlist;
import com.nourose.musicweb.model.Track;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Owns uploaded files, remote playlist entries, playlists and the local cache. */
@Service
public class LibraryService {

    private final Path dataDir;
    private final Path musicDir;
    private final Path libraryFile;
    private final ObjectMapper mapper;
    /** Optional: probes missing durations for local/cached files (null in old tests). */
    private final MediaProbeService probe;

    private static final int MAX_PREVIEW_TRACKS = 200;

    private final Map<String, Track> tracks = new LinkedHashMap<>();
    private final Map<String, Playlist> playlists = new LinkedHashMap<>();
    private final Map<String, String> fingerprintIndex = new LinkedHashMap<>();
    /** Ad-hoc search results not yet used (played/queued/added). Bounded and never saved. */
    private final Map<String, Track> previewTracks = new LinkedHashMap<>();

    private volatile boolean dirty;
    private volatile long lastSaveAt;

    public LibraryService(String dataDir, ObjectMapper mapper) {
        this(dataDir, mapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LibraryService(@Value("${musicweb.data-dir:./data}") String dataDir, ObjectMapper mapper,
                          MediaProbeService probe) {
        this.dataDir = Path.of(dataDir).toAbsolutePath().normalize();
        this.musicDir = this.dataDir.resolve("music").normalize();
        this.libraryFile = this.dataDir.resolve("library.json").normalize();
        this.mapper = mapper;
        this.probe = probe;
    }

    @PostConstruct
    public void init() throws IOException {
        Files.createDirectories(musicDir);
        load();
        if (probe != null) {
            Thread backfill = new Thread(this::backfillMissingDurations, "music-duration-backfill");
            backfill.setDaemon(true);
            backfill.start();
        }
    }

    private Long probeDuration(Path file) {
        return probe == null ? null : probe.probeDurationMillis(file);
    }

    /**
     * Fills in durations for files that predate probing. Runs in the
     * background so startup stays fast and one unreadable file cannot block
     * the rest of the library.
     */
    private void backfillMissingDurations() {
        List<String> ids;
        synchronized (this) {
            ids = new ArrayList<>();
            for (Track track : tracks.values()) {
                if (track.playbackFileName() != null
                        && (track.durationMillis() == null || track.durationMillis() <= 0)) {
                    ids.add(track.id());
                }
            }
        }
        boolean changed = false;
        for (String id : ids) {
            try {
                Path path;
                synchronized (this) {
                    Track current = tracks.get(id);
                    if (current == null || current.playbackFileName() == null
                            || (current.durationMillis() != null && current.durationMillis() > 0)) {
                        continue;
                    }
                    path = localPath(current);
                }
                Long millis = probe.probeDurationMillis(path);
                if (millis == null) {
                    continue;
                }
                synchronized (this) {
                    Track latest = tracks.get(id);
                    if (latest == null
                            || (latest.durationMillis() != null && latest.durationMillis() > 0)) {
                        continue;
                    }
                    tracks.put(id, latest.withDuration(millis));
                    changed = true;
                }
            } catch (Exception ignored) {
                // Best effort: a later play/probe can retry.
            }
        }
        if (changed) {
            synchronized (this) {
                try {
                    save();
                } catch (IOException e) {
                    dirty = true;
                }
            }
        }
    }

    private record LibraryFile(List<Track> tracks, List<Playlist> playlists) {
    }

    private void load() throws IOException {
        Path source = Files.exists(libraryFile)
                ? libraryFile
                : libraryFile.resolveSibling(libraryFile.getFileName().toString() + ".bak");
        if (!Files.exists(source)) {
            return;
        }
        LibraryFile saved;
        try {
            saved = mapper.readValue(source.toFile(), LibraryFile.class);
        } catch (Exception e) {
            if (!source.equals(libraryFile)) {
                throw e instanceof IOException io ? io : new IOException("Could not read backup library.", e);
            }
            Path bak = libraryFile.resolveSibling(libraryFile.getFileName().toString() + ".bak");
            if (Files.exists(bak)) {
                saved = mapper.readValue(bak.toFile(), LibraryFile.class);
            } else {
                throw e instanceof IOException io ? io : new IOException("Could not read library.", e);
            }
        }
        boolean resetStaleQueued = false;
        if (saved.tracks() != null) {
            for (Track track : saved.tracks()) {
                Track loaded = track;
                if (!track.hasCachedFile() && "QUEUED".equalsIgnoreCase(track.cacheStatus())) {
                    // No download survives a restart; un-stick tracks that were mid-queue.
                    loaded = track.withoutCache();
                    resetStaleQueued = true;
                }
                tracks.put(loaded.id(), loaded);
                indexTrack(loaded);
            }
        }
        if (saved.playlists() != null) {
            for (Playlist playlist : saved.playlists()) {
                playlists.put(playlist.getId(), playlist);
            }
        }
        if (resetStaleQueued) {
            save();
        }
    }

    public synchronized void save() throws IOException {
        LibraryFile data = new LibraryFile(new ArrayList<>(tracks.values()),
                playlists.values().stream().map(Playlist::copy).toList());
        Path tmp = libraryFile.resolveSibling(libraryFile.getFileName().toString() + ".tmp");
        Path bak = libraryFile.resolveSibling(libraryFile.getFileName().toString() + ".bak");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), data);
        if (Files.exists(libraryFile)) {
            try {
                Files.copy(libraryFile, bak, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // Best-effort backup.
            }
        }
        try {
            Files.move(tmp, libraryFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, libraryFile, StandardCopyOption.REPLACE_EXISTING);
        }
        dirty = false;
        lastSaveAt = System.currentTimeMillis();
    }

    /** Debounced save for hot-path updates (duration/play counts). */
    private void saveSoon() {
        dirty = true;
        long now = System.currentTimeMillis();
        if (now - lastSaveAt >= 15000) {
            saveUnchecked();
        }
    }

    @jakarta.annotation.PreDestroy
    public synchronized void flushOnShutdown() {
        if (dirty) {
            saveUnchecked();
        }
    }

    private void indexTrack(Track track) {
        if (track.playbackFileName() == null) {
            return;
        }
        String fingerprint = track.fingerprint();
        if (!fingerprint.isBlank()) {
            fingerprintIndex.putIfAbsent(fingerprint, track.id());
        }
    }

    private void reindex(Track old, Track updated) {
        String oldFingerprint = old.fingerprint();
        if (fingerprintIndex.get(oldFingerprint) != null
                && fingerprintIndex.get(oldFingerprint).equals(old.id())) {
            fingerprintIndex.remove(oldFingerprint);
        }
        indexTrack(updated);
    }

    public synchronized Track addUpload(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose a file first.");
        }

        // Browsers normally send only the base name, but some clients send a
        // full Windows/POSIX path; strip either separator before using it.
        String original = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        int slash = Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\'));
        if (slash >= 0) {
            original = original.substring(slash + 1);
        }
        original = original.trim();
        if (original.isBlank()) {
            original = "song";
        }

        String extension = original.contains(".")
                ? original.substring(original.lastIndexOf('.')).toLowerCase(Locale.ROOT)
                : "";

        String id = UUID.randomUUID().toString();
        String storedName = id + extension;
        Path target = safeMusicPath(storedName);
        file.transferTo(target.toFile());

        String contentType = file.getContentType();
        if (contentType == null || contentType.isBlank()) {
            contentType = Files.probeContentType(target);
        }
        if (contentType == null || contentType.isBlank()) {
            contentType = "application/octet-stream";
        }
        contentType = contentType.toLowerCase(Locale.ROOT).trim();
        if (!isAllowedAudioContentType(contentType, extension)) {
            try { Files.deleteIfExists(target); } catch (IOException ignored) {}
            throw new IllegalArgumentException("Only audio uploads are allowed.");
        }

        String title = original.contains(".")
                ? original.substring(0, original.lastIndexOf('.'))
                : original;

        Track track = Track.local(id, title, storedName, contentType);
        Long duration = probeDuration(target);
        if (duration != null) {
            track = track.withDuration(duration);
        }
        tracks.put(id, track);
        indexTrack(track);
        save();
        return track;
    }

    /** Token overlap score; tolerant of uploader names and "official video" noise. */
    private static Set<String> tokens(Track track) {
        String fingerprint = track.fingerprint();
        if (fingerprint.isBlank()) {
            return Set.of();
        }
        return new HashSet<>(List.of(fingerprint.split(" ")));
    }

    private String findMatchId(Track remote) {
        Set<String> remoteTokens = tokens(remote);
        if (remoteTokens.isEmpty()) {
            return null;
        }

        String bestId = null;
        double bestScore = 0;
        for (Track candidate : tracks.values()) {
            if (candidate.playbackFileName() == null) {
                continue;
            }
            Set<String> candidateTokens = tokens(candidate);
            if (candidateTokens.isEmpty()) {
                continue;
            }
            Set<String> intersection = new HashSet<>(candidateTokens);
            intersection.retainAll(remoteTokens);
            Set<String> union = new HashSet<>(candidateTokens);
            union.addAll(remoteTokens);
            double score = (double) intersection.size() / union.size();

            boolean better = score > bestScore + 0.001;
            if (!better && bestId != null && Math.abs(score - bestScore) <= 0.001) {
                better = candidate.isLocal() && !tracks.get(bestId).isLocal();
            }
            if (better) {
                bestId = candidate.id();
                bestScore = score;
            }
        }
        return bestScore >= 0.6 ? bestId : null;
    }

    /**
     * Adds a resolved YouTube/SoundCloud track. If it looks like an existing
     * local file, we reuse that Track instead of making a duplicate.
     */
    public synchronized Track addOrMatchRemote(Track remote) throws IOException {
        return addOrMatchRemote(remote, true);
    }

    public synchronized Track addOrMatchRemote(Track remote, boolean persist) throws IOException {
        if (persist) {
            Track stored = addOrMatchRemoteLocked(remote);
            save();
            return stored;
        }
        String remoteKey = remoteKey(remote);
        if (remoteKey != null) {
            for (Track existing : tracks.values()) {
                if (remoteKey.equals(remoteKey(existing))) {
                    return existing;
                }
            }
            for (Track existing : previewTracks.values()) {
                if (remoteKey.equals(remoteKey(existing))) {
                    return existing;
                }
            }
        }
        String matchId = findMatchId(remote);
        if (matchId != null) {
            Track local = tracks.get(matchId);
            if (local != null && local.playbackFileName() != null) {
                // Search preview: returning the linked view must not mutate the library.
                return local.withRemoteSource(remote.sourceType(), remote.location(),
                        remote.title(), remote.artist(), remote.durationMillis(), remote.artworkUrl());
            }
        }
        // Search preview: keep it in memory only. ensurePersisted() promotes it
        // into the library the first time the user actually uses it.
        previewTracks.put(remote.id(), remote);
        while (previewTracks.size() > MAX_PREVIEW_TRACKS) {
            String oldest = previewTracks.keySet().iterator().next();
            previewTracks.remove(oldest);
        }
        return remote;
    }

    /** Adds or matches a remote track in memory; the caller is responsible for save(). */
    private Track addOrMatchRemoteLocked(Track remote) {
        // 1) Exact same remote URL/id already known: reuse it (prevents duplicates/split play counts).
        String remoteKey = remoteKey(remote);
        if (remoteKey != null) {
            for (Track existing : tracks.values()) {
                if (remoteKey.equals(remoteKey(existing))) {
                    Track merged = existing.withRemoteSource(remote.sourceType(), remote.location(),
                            remote.title(), remote.artist(), remote.durationMillis(), remote.artworkUrl());
                    if (merged != existing) {
                        reindex(existing, merged);
                        tracks.put(existing.id(), merged);
                    }
                    return tracks.get(existing.id());
                }
            }
        }

        // 2) Match to an existing local/cached file by conservative title/artist fingerprint.
        String matchId = findMatchId(remote);
        if (matchId != null) {
            Track local = tracks.get(matchId);
            if (local != null && local.playbackFileName() != null) {
                Track merged = local.withRemoteSource(remote.sourceType(), remote.location(),
                        remote.title(), remote.artist(), remote.durationMillis(), remote.artworkUrl());
                reindex(local, merged);
                tracks.put(matchId, merged);
                return merged;
            }
        }
        tracks.put(remote.id(), remote);
        return remote;
    }

    private static String remoteKey(Track track) {
        if (track == null || track.location() == null || track.location().isBlank()) return null;
        String loc = track.location().trim();
        String source = track.sourceType() == null ? "" : track.sourceType().trim().toUpperCase(Locale.ROOT);
        // Normalize common YouTube URL shapes to stable video id key.
        try {
            java.net.URI uri = java.net.URI.create(loc);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (host.contains("youtu.be")) {
                String p = uri.getPath();
                if (p != null && p.length() > 1) return "YOUTUBE:" + p.substring(1);
            }
            if (host.contains("youtube.com")) {
                String q = uri.getQuery();
                if (q != null) {
                    for (String part : q.split("&")) {
                        int eq = part.indexOf('=');
                        if (eq > 0 && "v".equals(part.substring(0, eq))) {
                            return "YOUTUBE:" + java.net.URLDecoder.decode(part.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
                        }
                    }
                }
                String p = uri.getPath();
                if (p != null && p.startsWith("/shorts/")) return "YOUTUBE:" + p.substring("/shorts/".length());
            }
        } catch (Exception ignored) {}
        return source + ":" + loc;
    }

    private Path safeMusicPath(String fileName) {
        Path path = musicDir.resolve(fileName).normalize();
        if (!path.startsWith(musicDir)) {
            throw new SecurityException("Invalid music path.");
        }
        return path;
    }

    public Path localPath(Track track) {
        String fileName = track.playbackFileName();
        if (fileName == null) {
            throw new IllegalArgumentException("No local file for this track yet.");
        }
        Path path = safeMusicPath(fileName);
        if (!Files.exists(path)) {
            throw new IllegalStateException("Cached file is missing.");
        }
        return path;
    }

    private static boolean isAllowedAudioContentType(String contentType, String extension) {
        String ext = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        java.util.Set<String> allowedExt = java.util.Set.of(
                ".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg", ".opus", ".webm", ".mp4");
        java.util.Set<String> allowedTypes = java.util.Set.of(
                "audio/mpeg", "audio/mp3", "audio/mp4", "audio/m4a", "audio/aac", "audio/x-m4a",
                "audio/wav", "audio/x-wav", "audio/flac", "audio/ogg", "audio/opus",
                "audio/webm", "video/mp4", "video/webm", "application/ogg");
        if (allowedTypes.contains(contentType)) return true;
        // Some browsers send generic types; allow only when extension is clearly audio.
        return ("application/octet-stream".equals(contentType) || contentType.isBlank()) && allowedExt.contains(ext);
    }

    public Path cacheTempPath(String trackId) {
        return safeMusicPath(trackId + ".part");
    }

    public synchronized Track requireTrack(String id) {
        Track track = tracks.get(id);
        if (track == null) {
            track = previewTracks.get(id);
        }
        if (track == null) {
            throw new IllegalArgumentException("Unknown track: " + id);
        }
        return track;
    }

    /** Persist a track that may have been added as a non-persisted search preview. */
    public synchronized void ensurePersisted(String id) throws IOException {
        Track existing = tracks.get(id);
        if (existing != null) {
            return;
        }
        Track preview = previewTracks.remove(id);
        if (preview == null) {
            throw new IllegalArgumentException("Unknown track: " + id);
        }
        // Dedupe by remote key at promotion time (same URL from different preview IDs).
        String key = remoteKey(preview);
        if (key != null) {
            for (Track t : tracks.values()) {
                if (key.equals(remoteKey(t))) {
                    // Existing canonical track already present; keep preview id as alias by
                    // not persisting a duplicate. Callers that then require this exact id
                    // would fail, so only dedupe when we can safely return.
                    // (Search now returns existing IDs via remoteKey lookup.)
                    previewTracks.put(id, preview); // restore
                    return;
                }
            }
        }
        tracks.put(id, preview);
        save(); // Only a promoted preview changes library.json; skip redundant writes.
    }

    public synchronized Track updateDuration(String id, Long durationMillis) {
        Track old = requireTrack(id);
        if (durationMillis == null || durationMillis <= 0 || durationMillis > 24L * 60 * 60 * 1000) {
            return old;
        }
        Track updated = old.withDuration(durationMillis);
        reindex(old, updated);
        tracks.put(id, updated);
        saveSoon();
        return updated;
    }

    /** Only called by /player/finished, never by skip/stop. */
    public synchronized Track recordPlay(String id) throws IOException {
        Track old = requireTrack(id);
        Track updated = old.played();
        tracks.put(id, updated);
        save();
        return updated;
    }

    public synchronized boolean shouldCache(Track track, int threshold) {
        return track.isCacheable()
                && !track.hasCachedFile()
                && (track.cacheStatus() == null || "NONE".equalsIgnoreCase(track.cacheStatus()))
                && track.playCount() >= threshold;
    }

    public synchronized boolean markCacheQueued(String id) throws IOException {
        Track old = requireTrack(id);
        if (old.isLocal() || old.hasCachedFile() || "QUEUED".equalsIgnoreCase(old.cacheStatus())) {
            return false;
        }
        Track updated = old.withCacheStatus("QUEUED");
        tracks.put(id, updated);
        save();
        return true;
    }

    /** Marks several remote tracks QUEUED in one save (batch prefetch/playlist download). */
    public synchronized void markCacheQueuedAll(Collection<String> ids) throws IOException {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (String id : ids) {
            Track old = tracks.get(id);
            if (old == null || old.isLocal() || old.hasCachedFile() || "QUEUED".equalsIgnoreCase(old.cacheStatus())) {
                continue;
            }
            tracks.put(id, old.withCacheStatus("QUEUED"));
            changed = true;
        }
        if (changed) {
            save();
        }
    }

    /** A failed cache is no longer playable locally: drop the filename too. */
    public synchronized void markCacheFailed(String id) throws IOException {
        Track old = requireTrack(id);
        Track updated = old.withoutCache().withCacheStatus("FAILED");
        reindex(old, updated);
        tracks.put(id, updated);
        save();
    }

    /** Admin Retry button: allow a failed cache to be queued again. */
    public synchronized void resetForRetry(String id) {
        Track old = requireTrack(id);
        if (old.hasCachedFile() && !"FAILED".equalsIgnoreCase(old.cacheStatus())) {
            return;
        }
        Track updated = old.withoutCache();
        reindex(old, updated);
        tracks.put(id, updated);
        saveUnchecked();
    }

    private void saveUnchecked() {
        try {
            save();
        } catch (IOException e) {
            throw new IllegalStateException("Could not save library.", e);
        }
    }

    public synchronized void markCacheReady(String id, Path tempFile) throws IOException {
        Track old = requireTrack(id);
        String fileName = id + ".cache";
        Path target = safeMusicPath(fileName);
        Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        Track updated = old.withCachedFile(fileName);
        Long duration = probeDuration(target);
        if (duration != null) {
            updated = updated.withDuration(duration);
        }
        reindex(old, updated);
        tracks.put(id, updated);
        save();
    }

    /** Cache files eligible for automatic eviction (remote, READY, not linked/local). */
    public synchronized List<Track> evictableCachedTracks() {
        List<Track> result = new ArrayList<>();
        for (Track track : tracks.values()) {
            if (track.isLocal() || !track.hasCachedFile()) continue;
            if ("LINKED".equalsIgnoreCase(track.cacheStatus())) continue;
            result.add(track);
        }
        return result;
    }

    /** Drop a cached file to stay under cache limit; keeps remote identity/play count. */
    public synchronized boolean evictCache(String id) throws IOException {
        Track old = tracks.get(id);
        if (old == null || old.isLocal() || !old.hasCachedFile()) return false;
        if ("LINKED".equalsIgnoreCase(old.cacheStatus())) return false;
        Path path = safeMusicPath(old.cachedFileName());
        Files.deleteIfExists(path);
        Track updated = old.withoutCache();
        reindex(old, updated);
        tracks.put(id, updated);
        save();
        return true;
    }

    public synchronized void deleteCachedFile(String id) throws IOException {
        Track old = requireTrack(id);
        if (old.isLocal() || !old.hasCachedFile()) {
            return;
        }
        if ("LINKED".equalsIgnoreCase(old.cacheStatus())) {
            throw new IllegalStateException("This file is a linked upload. Unlink it instead of deleting it.");
        }
        Path path = safeMusicPath(old.cachedFileName());
        Files.deleteIfExists(path);
        Track updated = old.withoutCache();
        reindex(old, updated);
        tracks.put(id, updated);
        save();
    }

    /** Removes the YouTube identity from a matched upload without touching the file. */
    public synchronized void unlinkLocal(String id) throws IOException {
        Track old = requireTrack(id);
        if (!"LINKED".equalsIgnoreCase(old.cacheStatus())) {
            return;
        }
        Track updated = old.asLocal();
        reindex(old, updated);
        tracks.put(id, updated);
        save();
    }

    public synchronized Playlist createPlaylist(String name) throws IOException {
        return createPlaylistWithTracks(name, List.of());
    }

    /** Creates a playlist and adds existing tracks in one save. */
    public synchronized Playlist createPlaylistWithTracks(String name, List<String> trackIds) throws IOException {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Playlist name is required.");
        }
        Playlist playlist = new Playlist(UUID.randomUUID().toString(), name.trim());
        for (String trackId : trackIds) {
            if (tracks.containsKey(trackId)) {
                playlist.addTrack(trackId);
            }
        }
        playlists.put(playlist.getId(), playlist);
        save();
        return playlist;
    }

    public synchronized void addTrackToPlaylist(String playlistId, String trackId) throws IOException {
        requirePlaylist(playlistId);
        requireTrack(trackId);
        playlists.get(playlistId).addTrack(trackId);
        save();
    }

    /** Adds several tracks in one save (bulk "add queue to playlist"). */
    public synchronized void addTracksToPlaylist(String playlistId, List<String> trackIds) throws IOException {
        requirePlaylist(playlistId);
        Playlist playlist = playlists.get(playlistId);
        for (String trackId : trackIds) {
            if (tracks.containsKey(trackId)) {
                playlist.addTrack(trackId);
            }
        }
        save();
    }

    /** Resolves and adds several imported remote tracks to a playlist with one save. */
    public synchronized List<Track> importTracksIntoPlaylist(String playlistId, List<Track> remotes) throws IOException {
        requirePlaylist(playlistId);
        if (remotes == null || remotes.isEmpty()) {
            return List.of();
        }
        Playlist playlist = playlists.get(playlistId);
        for (Track remote : remotes) {
            Track stored = addOrMatchRemoteLocked(remote);
            playlist.addTrack(stored.id());
        }
        save();
        return tracksInPlaylist(playlistId);
    }

    public synchronized void removeTrackFromPlaylist(String playlistId, String trackId) throws IOException {
        requirePlaylist(playlistId);
        playlists.get(playlistId).removeTrack(trackId);
        save();
    }

    /** Reorders a track within a playlist (0-based indices). */
    public synchronized void moveTrackInPlaylist(String playlistId, int fromIndex, int toIndex) throws IOException {
        Playlist playlist = requirePlaylist(playlistId);
        int size = playlist.getTrackIds().size();
        if (fromIndex < 0 || fromIndex >= size || toIndex < 0 || toIndex >= size) {
            throw new IllegalArgumentException("That position no longer exists; refresh and try again.");
        }
        if (fromIndex == toIndex) {
            return;
        }
        playlist.moveTrack(fromIndex, toIndex);
        save();
    }

    public synchronized void deletePlaylist(String playlistId) throws IOException {
        requirePlaylist(playlistId);
        playlists.remove(playlistId);
        save();
    }

    public synchronized List<Track> tracksInPlaylist(String playlistId) {
        Playlist playlist = requirePlaylist(playlistId);
        List<Track> result = new ArrayList<>();
        for (String trackId : playlist.getTrackIds()) {
            Track track = tracks.get(trackId);
            if (track != null) {
                result.add(track);
            }
        }
        return List.copyOf(result);
    }

    /** Everything the admin cache page needs: ready caches, links, and failures. */
    public synchronized List<Track> cachedTracks() {
        List<Track> result = new ArrayList<>();
        for (Track track : tracks.values()) {
            if (track.isLocal()) {
                continue;
            }
            String status = track.cacheStatus();
            boolean visible = track.hasCachedFile()
                    || "FAILED".equalsIgnoreCase(status)
                    || "QUEUED".equalsIgnoreCase(status);
            if (visible) {
                result.add(track);
            }
        }
        return List.copyOf(result);
    }

    public synchronized LibrarySnapshot snapshot() {
        List<Playlist> playlistCopies = new ArrayList<>(playlists.size());
        for (Playlist p : playlists.values()) {
            playlistCopies.add(p.copy());
        }
        return new LibrarySnapshot(List.copyOf(tracks.values()), List.copyOf(playlistCopies));
    }

    public synchronized Playlist getPlaylist(String id) {
        return requirePlaylist(id).copy();
    }

    public synchronized Playlist requirePlaylist(String id) {
        Playlist playlist = playlists.get(id);
        if (playlist == null) {
            throw new IllegalArgumentException("Unknown playlist: " + id);
        }
        return playlist;
    }
}
