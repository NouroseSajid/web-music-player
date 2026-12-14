package com.nourose.musicweb.web;

import com.nourose.musicweb.model.ControlState;
import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.LibrarySnapshot;
import com.nourose.musicweb.model.Playlist;
import com.nourose.musicweb.model.PlayerState;
import com.nourose.musicweb.model.Track;
import com.nourose.musicweb.service.CacheService;
import com.nourose.musicweb.service.ControlService;
import com.nourose.musicweb.service.EventService;
import com.nourose.musicweb.service.LavalinkSearchService;
import com.nourose.musicweb.service.LibraryService;
import com.nourose.musicweb.service.PlayerService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {

    private static final Logger LOG = LoggerFactory.getLogger(ApiController.class);

    private static final int SEARCH_LIMIT = 15;

    private final LibraryService library;
    private final PlayerService player;
    private final EventService events;
    private final ControlService control;
    private final LavalinkSearchService search;
    private final CacheService cache;
    private final String adminToken;

    public ApiController(LibraryService library,
                         PlayerService player,
                         EventService events,
                         ControlService control,
                         LavalinkSearchService search,
                         CacheService cache,
                         @Value("${musicweb.admin.token:}") String adminToken) {
        this.library = library;
        this.player = player;
        this.events = events;
        this.control = control;
        this.search = search;
        this.cache = cache;
        this.adminToken = adminToken == null ? "" : adminToken.trim();
    }

    // ---- Public: listeners need these to follow the station ----------------

    @GetMapping("/state")
    public PlayerState state() {
        return player.state();
    }

    @GetMapping("/events")
    public SseEmitter eventStream(@RequestParam String clientId) {
        String id = control.normalizeId(clientId);
        // Reconnects must clear the master grace timer; otherwise a brief SSE
        // hiccup demotes the master after grace-seconds even though the tab is alive.
        control.ping(id);
        return events.subscribe(player.state(), id, () -> control.disconnect(id));
    }

    @GetMapping("/library")
    public LibrarySnapshot library() {
        return library.snapshot();
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        return Map.of(
                "cacheThreshold", cache.threshold(),
                "searchLimit", SEARCH_LIMIT,
                "masterKeyConfigured", control.keyConfigured());
    }

    /** Lightweight polling endpoint: track id → active download percentage. */
    @GetMapping("/cache/progress")
    public Map<String, Integer> cacheProgress() {
        return cache.progressSnapshot();
    }

    // ---- Control / role endpoints ------------------------------------------

    @GetMapping("/session")
    public ControlState session(@RequestParam String clientId) {
        return control.snapshot(clientId);
    }

    @PostMapping("/session/register")
    public ControlState register(@RequestParam String clientId,
                                 @RequestParam(required = false) String label,
                                 @RequestParam(required = false) String key) {
        return control.register(clientId, label, key);
    }

    @PostMapping("/session/ping")
    public void ping(@RequestParam String clientId) {
        control.ping(clientId);
    }

    @PostMapping("/session/claim")
    public ControlState claim(@RequestParam String clientId, @RequestParam String key) {
        return control.claim(clientId, key);
    }

    @PostMapping("/session/release")
    public ControlState release(@RequestParam String clientId) {
        requireMaster(clientId);
        return control.release(clientId);
    }

    @PostMapping("/session/request")
    public ControlState requestControl(@RequestParam String clientId) {
        return control.request(clientId);
    }



    // ---- Master-only: library + playlists ----------------------------------

    @PostMapping("/upload")
    public Track upload(@RequestParam String clientId,
                        @RequestParam("file") MultipartFile file) throws IOException {
        requireMaster(clientId);
        return library.addUpload(file);
    }

    @PostMapping("/search")
    public List<Track> search(@RequestParam String clientId,
                              @RequestParam String query,
                              @RequestParam(defaultValue = "YOUTUBE") String sourceType) throws IOException {
        requireMaster(clientId);
        List<Track> result = new ArrayList<>();
        for (Track found : search.load(sourceType, query, SEARCH_LIMIT)) {
            // Preview only: do not persist ad-hoc search results into library.json.
            // They become permanent when the user actually uses them (queue/play/playlist).
            result.add(library.addOrMatchRemote(found, false));
        }
        return List.copyOf(result);
    }

    @PostMapping("/playlists")
    public Playlist createPlaylist(@RequestParam String clientId, @RequestParam String name) throws IOException {
        requireMaster(clientId);
        return library.createPlaylist(name);
    }

    @PostMapping("/playlists/{id}/tracks")
    public Playlist addTrackToPlaylist(@PathVariable String id,
                                       @RequestParam String clientId,
                                       @RequestParam String trackId) throws IOException {
        requireMaster(clientId);
        library.ensurePersisted(trackId);
        library.addTrackToPlaylist(id, trackId);
        return library.snapshot().playlists().stream()
                .filter(p -> p.getId().equals(id))
                .findFirst()
                .orElseThrow();
    }

    @PostMapping("/playlists/{id}/tracks/bulk")
    public Playlist addTracksToPlaylist(@PathVariable String id,
                                        @RequestParam String clientId,
                                        @RequestParam List<String> trackIds) throws IOException {
        requireMaster(clientId);
        for (String trackId : trackIds) {
            library.ensurePersisted(trackId);
        }
        library.addTracksToPlaylist(id, trackIds);
        return library.snapshot().playlists().stream()
                .filter(p -> p.getId().equals(id))
                .findFirst()
                .orElseThrow();
    }

    @DeleteMapping("/playlists/{id}/tracks/{trackId}")
    public void removeTrackFromPlaylist(@PathVariable String id,
                                        @PathVariable String trackId,
                                        @RequestParam String clientId) throws IOException {
        requireMaster(clientId);
        library.removeTrackFromPlaylist(id, trackId);
    }

    @PostMapping("/playlists/{id}/move")
    public Playlist moveTrackInPlaylist(@PathVariable String id,
                                        @RequestParam String clientId,
                                        @RequestParam int fromIndex,
                                        @RequestParam int toIndex) throws IOException {
        requireMaster(clientId);
        library.moveTrackInPlaylist(id, fromIndex, toIndex);
        return library.snapshot().playlists().stream()
                .filter(p -> p.getId().equals(id))
                .findFirst()
                .orElseThrow();
    }

    @DeleteMapping("/playlists/{id}")
    public void deletePlaylist(@PathVariable String id, @RequestParam String clientId) throws IOException {
        requireMaster(clientId);
        library.deletePlaylist(id);
    }

    @PostMapping("/playlists/{id}/import")
    public List<Track> importPlaylist(@PathVariable String id,
                                      @RequestParam String clientId,
                                      @RequestParam String query,
                                      @RequestParam(defaultValue = "YOUTUBE") String sourceType) throws IOException {
        requireMaster(clientId);
        library.requirePlaylist(id);
        List<Track> found = search.load(sourceType, query);
        return library.importTracksIntoPlaylist(id, found);
    }

    // ---- Master-only: player ------------------------------------------------

    @PostMapping("/queue")
    public void enqueue(@RequestParam String clientId,
                        @RequestParam String trackId,
                        @RequestParam(defaultValue = "NORMAL") InsertMode mode) throws IOException {
        requireMaster(clientId);
        library.ensurePersisted(trackId);
        player.enqueue(library.requireTrack(trackId), mode);
    }

    @PostMapping("/playlists/{id}/queue")
    public void enqueuePlaylist(@PathVariable String id,
                                @RequestParam String clientId,
                                @RequestParam(defaultValue = "NORMAL") InsertMode mode) {
        requireMaster(clientId);
        player.enqueueAll(library.tracksInPlaylist(id), mode);
    }

    @PostMapping("/playlists/{id}/download")
    public void downloadPlaylist(@PathVariable String id, @RequestParam String clientId) {
        requireMaster(clientId);
        cache.prefetch(library.tracksInPlaylist(id));
    }

    @PostMapping("/play-now")
    public void playNow(@RequestParam String clientId, @RequestParam String trackId) throws IOException {
        requireMaster(clientId);
        library.ensurePersisted(trackId);
        player.playNow(library.requireTrack(trackId));
    }

    @DeleteMapping("/queue/{entryId}")
    public void removeFromQueue(@PathVariable String entryId, @RequestParam String clientId) {
        requireMaster(clientId);
        player.remove(entryId);
    }

    @PostMapping("/queue/clear")
    public void clearQueue(@RequestParam String clientId) {
        requireMaster(clientId);
        player.clearQueue();
    }

    /** Saves the current waiting queue as a new playlist, in order. */
    @PostMapping("/queue/save-playlist")
    public Playlist saveQueueAsPlaylist(@RequestParam String clientId,
                                        @RequestParam String name) throws IOException {
        requireMaster(clientId);
        List<String> trackIds = player.state().queue().stream()
                .map(entry -> entry.track().id())
                .toList();
        return library.createPlaylistWithTracks(name, trackIds);
    }

    @PostMapping("/queue/move")
    public void moveQueue(@RequestParam String clientId,
                          @RequestParam int from,
                          @RequestParam int to) {
        requireMaster(clientId);
        player.moveQueue(from, to);
    }

    @PostMapping("/player/play")
    public void play(@RequestParam String clientId) {
        requireMaster(clientId);
        LOG.info("API /player/play clientId={}", clientId);
        player.play(clientId);
    }

    @PostMapping("/player/pause")
    public void pause(@RequestParam String clientId) {
        requireMaster(clientId);
        LOG.info("API /player/pause clientId={}", clientId);
        player.pause(clientId);
    }

    @PostMapping("/player/skip")
    public void skip(@RequestParam String clientId) {
        requireMaster(clientId);
        LOG.info("API /player/skip clientId={}", clientId);
        player.skip();
    }

    @PostMapping("/player/stop")
    public void stop(@RequestParam String clientId) {
        requireMaster(clientId);
        LOG.info("API /player/stop clientId={}", clientId);
        player.stop();
    }

    @PostMapping("/player/seek")
    public void seek(@RequestParam String clientId, @RequestParam long positionMillis) {
        requireMaster(clientId);
        LOG.info("API /player/seek clientId={} positionMillis={}", clientId, positionMillis);
        player.seek(positionMillis);
    }

    @PostMapping("/player/playing")
    public void setPlaying(@RequestParam String clientId, @RequestParam boolean playing) {
        requireMaster(clientId);
        LOG.info("API /player/playing clientId={} playing={}", clientId, playing);
        player.setPlaying(playing);
    }

    @PostMapping("/player/finished")
    public void finished(@RequestParam String clientId,
                         @RequestParam String token,
                         @RequestParam(defaultValue = "0") long positionMillis) {
        requireMaster(clientId);
        player.finished(token, positionMillis);
    }

    @PostMapping("/player/crossfade")
    public void crossfade(@RequestParam String clientId,
                          @RequestParam long holdMillis) {
        requireMaster(clientId);
        LOG.info("API /player/crossfade clientId={} holdMillis={}", clientId, holdMillis);
        player.beginCrossfade(holdMillis);
    }

    @PostMapping("/player/report")
    public void report(@RequestParam String clientId,
                       @RequestParam long positionMillis) {
        requireMaster(clientId);
        player.reportPosition(positionMillis);
    }

    @PostMapping("/tracks/{id}/duration")
    public Track updateDuration(@PathVariable String id,
                                @RequestParam String clientId,
                                @RequestParam long durationMillis) {
        requireMaster(clientId);
        return player.markDuration(id, durationMillis);
    }

    // ---- Admin: token-gated, independent of master/slave -------------------

    @GetMapping("/admin/cache")
    public List<Track> cachedTracks(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        requireAdmin(token);
        return library.cachedTracks();
    }

    @DeleteMapping("/admin/cache/{id}")
    public void deleteCachedTrack(@PathVariable String id,
                                  @RequestHeader(value = "X-Admin-Token", required = false) String token) throws IOException {
        requireAdmin(token);
        library.deleteCachedFile(id);
    }

    @PostMapping("/admin/cache/{id}/retry")
    public void retryCache(@PathVariable String id,
                           @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        requireAdmin(token);
        cache.retry(id);
    }

    @PostMapping("/admin/cache/{id}/unlink")
    public void unlinkCachedTrack(@PathVariable String id,
                                  @RequestHeader(value = "X-Admin-Token", required = false) String token) throws IOException {
        requireAdmin(token);
        library.unlinkLocal(id);
    }

    private void requireMaster(String clientId) {
        if (!control.isMaster(clientId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Master control required.");
        }
    }

    private void requireAdmin(String token) {
        if (adminToken.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Admin token is not configured.");
        }
        if (token == null || !MessageDigest.isEqual(
                adminToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Admin token required.");
        }
    }
}
