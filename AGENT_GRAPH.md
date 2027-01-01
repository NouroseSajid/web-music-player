# music-web agent graph

Quick map for another agent. This is the standalone Spring Boot music player in `music-web/`, deployed on `nourose@192.168.1.111:~/coding_projects/music-web` and managed by PM2 home `~/.pm2-musicbot` as `music-web`.

## Runtime shape

```mermaid
flowchart LR
  sub Browser
    UI[index.html + app.js]
    Audio[HTML audio element]
    SSE[EventSource /api/events]
  end

  sub SpringBoot[music-web Spring Boot :8081]
    API[ApiController /api/*]
    SC[StreamController /api/stream/{id}]
    RC[RadioController /api/radio]
    RS[RadioStreamService]
    MP[MediaProbeService]
    EH[ApiExceptionHandler]
    PS[PlayerService]
    QS[QueueService]
    CS[ControlService]
    ES[EventService]
    LS[LibraryService]
    Cache[CacheService]
    AS[AudioStreamService]
    YTDLP[YtDlpAudioService]
    YT[LavalinkSearchService]
  end

  sub Disk[data/]
    Lib[data/library.json]
    Music[data/music/* cached/uploaded]
  end

  sub External
    Lavalink[Lavalink :2333]
    YTWeb[YouTube/SoundCloud via yt-dlp]
  end

  UI -->|REST commands| API
  UI -->|audio src: per-track fallback| SC
  UI -->|audio src: continuous stream| RC
  RC --> RS
  RS --> PS
  RS --> LS
  RS --> Cache
  RS --> Ffmpeg[ffmpeg]
  LS --> MP
  MP --> Ffprobe[ffprobe]
  SSE -->|SSE events| ES
  API --> PS
  API --> CS
  API --> LS
  API --> Cache
  API --> YT
  SC --> LS
  SC --> AS
  SC --> YTDLP
  SC --> Cache
  PS --> QS
  PS --> LS
  PS --> Cache
  PS --> ES
  CS --> ES
  Cache --> LS
  Cache --> YTDLP
  LS --> Lib
  LS --> Music
  AS --> Music
  YTDLP --> YTWeb
  YT --> Lavalink
```

## Key invariants

- **Server-authoritative playback clock**: `PlayerService` owns current track, position, buffering, playToken, seek, and natural advance. Browser sends commands and reports ended/seek/duration; server decides state. The client extrapolates position with `performance.now()` from the moment a state arrives, never the device wall clock, so clock skew cannot break sync. By default `IDLE_FREEZE_SECONDS=0`, so the clock never freezes: the station keeps advancing through the queue with zero tabs connected, and a tab opened later joins the current song at its live position. Set it to a positive number of seconds to freeze after that long without listeners.
- **Master/slave control**: `ControlService` gates mutating endpoints via `ApiController.requireMaster()`. New clients are listeners. Owner key (`MASTER_KEY`) can claim instantly; request grants control immediately (UI confirms first). The master is **not auto-demoted** by default (`MASTER_AUTO_DEMOTE=false`) because mobile background throttling drops pings/SSE and would remove control mid-playback; anyone can request control and the owner key always reclaims. `EventService.drop()` only calls `disconnect` when no other emitter for that client remains, so an SSE reconnect cannot demote a live master.
- **Cache-before-play**: `PlayerService.prepare()` calls `CacheService.ensureReady()` before making a track playable; on cache failure it falls back to live stream with `seekable=false`.
- **Background prefetch**: after a track becomes ready (and on every enqueue/move), `PlayerService` prefetches next 5 queue tracks through `CacheService.prefetch()`. `CacheService` uses two single-thread executors: playback-critical downloads never wait behind the paced background queue (background starts are ~8s apart; a background download needed by playback is promoted to the urgent executor). `prefetch()` marks tracks `QUEUED` *before* starting downloads so a fast failure cannot be overwritten back to a stuck `QUEUED`.
- **Fresh queue metadata**: queue entries store the enqueue-time `Track` snapshot, but `PlayerService.state()` (and prefetch) re-resolve queued tracks from `LibraryService` by id. Clients rely on `state.queue[i].track.cachedFileName` (e.g. to allow preemptive crossfade) and must see cache/status updates without re-enqueueing.
- **Shared radio stream (148IQ design)**: `/api/radio` is a single station-wide broadcast. `RadioStreamService` runs one producer thread with one ffmpeg at a time encoding `PlayerService.broadcastAt(serverMillis)` (hard cuts, no crossfade) into raw CBR MP3 frames stamped with broadcast time in a ring; listeners are paced fan-out readers (frames sent ~300 ms early, lagging readers skip to live). No listeners or nothing audible → no ffmpeg and an empty ring. The listener cursor only moves forward. `skip`/`playNow` schedule a switch at `switchAt = clamp(now + musicweb.radio.skip-lead-ms (default 1500), now, trackEnd)`; natural advances anchor the next track exactly at the boundary. The pending target stays in the queue (`QueueService.peekNext()`/`take(entryId)`); double-skip retargets, pause/discard leaves it queued, `playNow`/remove/clear cancel. `timelineSeq` bumps on timeline edits (schedule/activate/start/prepare-ready/play/pause/seek/stop/cancel); `timelineRevision` bumps on any future-mapping change and makes the producer drop unsent frames (`> now + PREFILL_MS`) and regenerate; `streamCutSeq` bumps only on `pause`/resume-`play`/`seek`/`stop`/`start` (buffered audio invalid) — never on skip, queue edits or natural advance. Clients keep one stream open keyed on `streamCutSeq` (reopen only when it changes or on error), fall back to `/api/stream/{id}` for uncached/live tracks, and read `radioReady`, `timelineSeq`, `trackStartAtServerMs`, `switchAtServerMs`, `switchToTrackId`, `streamCutSeq` from state and `position` SSE events. Radio clients gate off the legacy `/player/report`, `/player/finished`, client crossfade, and audio-clock progress. `PlayerState.radioReady` requires a local/cached file with a known duration; `MediaProbeService` (ffprobe) records durations on upload, cache-ready, and background backfill.
- **Crossfade handoff (legacy per-track fallback)**: master calls `POST /api/player/crossfade` (`beginCrossfade`) to hold the server's natural advance, then `POST /api/player/finished` with the already-played offset; `PlayerService.finished(token, offset)` rejects stale tokens and starts the next track at that offset. The client tracks `loadedToken`/`loadedAudioId` and ignores stale snapshots until its handoff lands.
- **Version-aware matching**: `Track.fingerprint()` keeps version markers inside brackets (`Live`, `Remix`, `Acoustic`, `Cover`, `Remastered`, `8D`, ...) and strips upload noise (`Official Video`, `HD`, `feat.`), so auto-linking does not collapse distinct recordings.
- **Library refresh**: cache work changes `data/library.json` without a player event, so the master tab polls `/api/library` every 10s while visible and re-renders only when the signature changes.
- **Mobile tab shell**: phones show one of three views at a time (`Player`, `Queue`, `Library`) with a fixed bottom bar. The queue list is the only scrolling region in the Queue tab; the current song is pinned above it. A mini player appears above the tab bar while browsing Queue/Library. On desktop all views are laid out together and the queue is a sticky, internally scrolling column.
- **Queue management**: `POST /api/queue/clear` clears waiting songs without stopping the current track (`PlayerService.clearQueue`). Rows expose Play now / Remove to the master only.
- **Collapsible long lists**: playlist tracks live inside `<details>` (`Show N songs`) and the opened list is capped/scrollable; the downloaded-songs list has a client-side filter. This keeps long playlists from turning the library into an endless page.
- **Media Session**: the client sets `navigator.mediaSession` metadata/playbackState and action handlers, and keeps the previous audio source loaded while the next track prepares, so the OS media notification survives track switches and background play.
- **SSE**: `EventService` publishes `state` and personalized `control` events to each connected client. `/api/events?clientId=...` also calls `control.ping()` on reconnect. The initial snapshot is queued before the emitter becomes visible to publishers, so a broadcast cannot overtake it. Errors are normalized to `{"error": "..."}` by `ApiExceptionHandler` (including `ResponseStatusException`).
- **Tests**: `src/test/java` has JUnit 5 + Mockito tests for `Track`, `QueueService`, `LibraryService`, `CacheService`, `PlayerService` (clock injected via package-private constructor), `RadioStreamService`, and `MediaProbeService`. Run with Maven `clean package`; no local Java needed (build on the server).

## Important files

| File | Responsibility |
|---|---|
| `src/main/resources/static/index.html` | UI shell: tabbed Player/Queue/Library, sync offset, add/search, playlists, downloaded songs, mini player, owner-key dialog. |
| `src/main/resources/static/app.js` | Client state, view switching, SSE handling, role UI, sync offset, audio element control, master event guards, forms/buttons. |
| `src/main/resources/static/styles.css` | Mobile-first tabbed layout, internal list scrolling, desktop grid. |
| `src/main/java/.../web/ApiController.java` | REST API. Mutating player/library endpoints require master; admin endpoints require `X-Admin-Token`. |
| `src/main/java/.../web/StreamController.java` | Serves `/api/stream/{trackId}`. Prefers cached/local file via `AudioStreamService`; falls back to live yt-dlp stream. |
| `src/main/java/.../web/RadioController.java` | Serves `/api/radio` (GET/HEAD), the shared MP3 broadcast; public. |
| `src/main/java/.../service/RadioStreamService.java` | Single station-wide producer (one ffmpeg, timestamped CBR MP3 frame ring) + paced fan-out listeners; idles with no listeners; destroys ffmpeg on cut/shutdown. |
| `src/main/java/.../service/MediaProbeService.java` | ffprobe duration lookup for local uploads and cached files (needed for radio readiness). |
| `src/main/java/.../service/PlayerService.java` | Playback state machine, timeline (`broadcastAt`/scheduled switches/`timelineRevision`/`cutSeq`), queue advancement, server tick, preparation, prefetch next 5. |
| `src/main/java/.../service/QueueService.java` | Priority/normal two-queue; `peek(n)` for prefetch, `peekNext()`/`take(entryId)` for pending broadcast switches. |
| `src/main/java/.../service/ControlService.java` | Master/slave registry, key claim, instant request, disconnect grace, personalized snapshots. |
| `src/main/java/.../service/EventService.java` | SSE emitters, state/control publish, heartbeat. |
| `src/main/java/.../service/CacheService.java` | Background download queue, `ensureReady`, paced `prefetch`, retry, cache threshold after natural finish, LRU eviction (last stream access via `touch()` + file mtime). |
| `src/main/java/.../service/LibraryService.java` | `data/library.json` persistence, tracks/playlists, upload/import/search result ingestion, cache file management. |
| `src/main/java/.../service/AudioStreamService.java` | Byte-range/local file streaming with correct content type/length. |
| `src/main/java/.../service/YtDlpAudioService.java` | yt-dlp download/stream integration. |
| `src/main/java/.../service/LavalinkSearchService.java` | YouTube/SoundCloud search via Lavalink. |
| `src/main/java/.../model/*` | `Track`, `PlayerState`, `BroadcastPoint`, `ControlState`, `QueueEntry`, `Playlist`, `LibrarySnapshot`, etc. |

## Main API flow

```mermaid
sequenceDiagram
  participant B as Browser (master)
  participant A as ApiController
  participant P as PlayerService
  participant C as CacheService
  participant E as EventService
  participant S as StreamController

  B->>A: POST /api/play-now {clientId, trackId}
  A->>A: requireMaster(clientId)
  A->>P: playNow(track)
  P->>E: publish(buffering state)
  P->>C: ensureReady(track)
  C-->>P: cached/fallback ready
  P->>C: prefetch(next 5 queue tracks)
  P->>E: publish(playing, playToken, seekable)
  E-->>B: SSE state
  B->>S: GET /api/stream/{id}
  S-->>B: audio bytes (seekable if cached/local)
  B->>A: POST /api/player/finished {clientId, token}
  A->>P: finished(token)
  P->>P: record play, advance queue, prepare next
```

## Config / env

Server reads `web.env` via `ecosystem.config.cjs` and Spring properties:

- `MASTER_KEY` - owner key for instant master claim.
- `ADMIN_TOKEN` - admin page/API token (`X-Admin-Token`).
- `LAVALINK_PASSWORD`, `YTDLP_PATH`, `FFMPEG_PATH`.
- `MASTER_GRACE_SECONDS` - disconnected master grace, default 3600.
- `CLOCK_TICK_MS` - player clock tick, default 500ms in properties.
- `IDLE_FREEZE_SECONDS` - freeze the clock after this long with zero listeners; default 0 (never freeze).
- `musicweb.cache-threshold` - natural-finish caching threshold.
- `RADIO_ENABLED` - enable the shared `/api/radio` stream (default true; false = per-track playback only).
- `RADIO_SKIP_LEAD_MS` - how far ahead a skip/playNow cut is scheduled in the shared stream (default 1500 ms; natural advances align to the track boundary). `musicweb.radio.crossfade-seconds`/`RADIO_CROSSFADE_SECONDS` is no longer used by the broadcast chain (hard cuts only).

## Deploy

```bash
# copy changed sources/tests to the server, then on the server:
cd ~/coding_projects/music-web
node --check src/main/resources/static/app.js && node --check src/main/resources/static/admin.js
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ~/tools/apache-maven-3.9.9/bin/mvn -B clean package
# confirm /api/state is idle (playing=false, buffering=false, queue=0), then:
./restart.sh
# commit and push from the server (repo uses SHA-256 object format)
git add -A && git commit -m "..." && git push
```

## Known gotchas

- Browser master can emit `pause` during track switches and at natural end; client ignores pause/play when switching/buffering/near-end/not-current track. This was the "only advances once" bug.
- Mobile background throttling drops SSE and pings; the master is kept (no auto-demote) and the server clock never freezes by default (`IDLE_FREEZE_SECONDS=0`), so locking the screen or closing the tab does not stop the station. The client ignores `pause` while hidden, tries to resume an OS-induced hidden pause (`scheduleHiddenResume`, capped retries), sets Media Session metadata/playbackState, and resyncs on `visibilitychange`. Actual sound still requires a device with an open tab playing audio; with no tab, the station simply keeps progressing so the next tab joins live.
- Server restarts still clear the in-memory queue/current track (no player-state persistence); only restart while idle unless the user accepts the reset.
- Prefetch is paced: smoother, but a burst of uncached tracks is not instant. Playback-critical downloads bypass the background queue.
- Cache eviction exists (`musicweb.cache-max-mb` / `CACHE_MAX_MB`, default 0 = off; `CacheService.evictIfNeeded`). Eviction is LRU: `StreamController` calls `CacheService.touch(trackId)` when serving a cached remote file, and `lastAccessMillis` uses `max(file mtime, last streamed)`, so recently played songs are evicted last. Download progress: `CacheService` keeps in-memory percentages parsed from `yt-dlp --newline` stdout, exposed at `GET /api/cache/progress`; master UI polls it every 1.5 s while tracks are `QUEUED`, updates badges in place (`data-progress-for`), and shows per-playlist "Downloading x of y" text. Playlist Download uses `LibraryService.markCacheQueuedAll` (one save). Playlist import uses `LibraryService.importTracksIntoPlaylist` (one save for the whole import).
- `LavalinkSearchService` uses explicit OkHttp timeouts (5s connect / 20s read / 25s call) so a wedged Lavalink fails with "Could not reach search service." instead of hanging request threads.
- Player queue/current state is still in-memory only: a restart clears the queue. Only restart when `/api/state` shows `playing=false`, `buffering=false`, `queue=0` (or the user accepts the reset).
- Sync is human-close; manual per-device offset exists in localStorage. `performance.now()` removes device clock skew but not audio output latency (Bluetooth).
- `/api/config` exposes `cacheThreshold`, `searchLimit`, `masterKeyConfigured`.
- Custom controls are only Skip and Stop; play/pause uses the native media controls / Media Session. Stop clears the queue after a confirm dialog.
- `styles.css` and `app.js` are linked with `?v=N` in `index.html` because Cloudflare caches them for up to four hours. Bump `N` on every frontend deploy or users can keep the old UI after a hard refresh.
- Search results are previews only (`LibraryService.previewTracks`, in-memory, capped at 200); they are persisted by `ensurePersisted()` only when played/queued/added to a playlist.
- `ecosystem.config.cjs` defines only `music-web`; the tunnel is the separate systemd service. Use `./restart.sh` (re-reads `web.env` via `pm2 startOrReload ecosystem.config.cjs --update-env`).
- `ADMIN_TOKEN` has no default; admin endpoints return 401 when it is not configured.
