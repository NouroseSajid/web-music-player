# music-web — AI Agent Handoff (token-efficient)

Standalone Java 21 Spring Boot web music player (no Discord). Use this file as the primary context; only open source files relevant to the task.

## Locations
- **Local workspace (this machine):** `C:\Users\Nourose\Documents\Default Project\music-web`
- **Remote server (LAN, reachable):** `nourose@192.168.1.111` (SSH port `9988`)
- **Remote project path:** `~/coding_projects/music-web` (=`/home/nourose/coding_projects/music-web`)
- **Sibling project (separate):** `C:\Users\Nourose\Documents\Default Project\music-bot`

## Remote access / deploy
SSH (Windows key path):
```bash
ssh -p 9988 -i C:\Users\Nourose\.ssh\id_ed25519_music_server nourose@192.168.1.111
```

Copy source to server (from local `music-web/`):
```bash
scp -P 9988 -i C:\Users\Nourose\.ssh\id_ed25519_music_server -r src pom.xml README.md AI_AGENT_README.md nourose@192.168.1.111:~/coding_projects/music-web/
```

Build + restart on server (prefer `./restart.sh`; it runs `pm2 startOrReload ecosystem.config.cjs --update-env`, which re-reads `web.env`):
```bash
ssh -p 9988 -i C:\Users\Nourose\.ssh\id_ed25519_music_server nourose@192.168.1.111 \
  'cd ~/coding_projects/music-web && JAVA_HOME=/usr/lib/jvm/java-21-openjdk ~/tools/apache-maven-3.9.9/bin/mvn -B -q clean package && ./restart.sh'
```
Note: plain `pm2 restart music-web --update-env` does **not** re-read `web.env`; use `./restart.sh` after editing `web.env`.

Useful remote commands:
```bash
source ~/coding_projects/music-web/pm2-env.sh   # sets PM2_HOME=~/.pm2-musicbot
pm2 status
pm2 logs music-web
~/coding_projects/music-web/restart.sh
```

## Runtime / infra
- App binds `127.0.0.1:8081` (port 8080 is reserved). Local URL: `http://localhost:8081`.
- Public host: `music.nourose.com` via Cloudflare tunnel (`cloudflared-music.service`, `/etc/cloudflared/music.nourose.com.yml`) -> `http://127.0.0.1:8081`.
- **Public by design:** no Cloudflare Access / Zero Trust (account has no Zero Trust plan and none is wanted). Do not gate the site; visitors join as listeners with the link. Only `/api/admin/*` requires `X-Admin-Token`.
- PM2 process: `music-web` under `PM2_HOME=~/.pm2-musicbot` (started by `pm2-musicbot.service`), config: `ecosystem.config.cjs`.
- Secrets/env: `web.env` (mode 600). Contains `LAVALINK_PASSWORD`, `YTDLP_PATH`, `FFMPEG_PATH`, `ADMIN_TOKEN`, `MASTER_KEY` etc. **Do not print or commit secrets.**
- Lavalink is used for search/metadata only (not browser audio). `yt-dlp` + ffmpeg handle download/live stream; ffmpeg on server: `~/tools/ffmpeg/bin`.

## Build locally
```bash
mvn clean package   # compiles and runs the JUnit 5 test suite
java -jar target/music-web.jar
```
No Java/Maven on the Windows box: build and run tests on the server (`JAVA_HOME=/usr/lib/jvm/java-21-openjdk ~/tools/apache-maven-3.9.9/bin/mvn -B clean package`). Use `node --check` on `app.js`/`admin.js` after JS edits.

## Git / GitHub
- Repo: `git@github.com:NouroseSajid/web-music-player.git` (private). The server's SSH key is already authorized as `NouroseSajid`, so commit/push from the server (there is no git/gh on the Windows box).
- **The GitHub repo uses the SHA-256 object format.** A plain `git init` (SHA-1) fails on push with `the receiving end does not support this repository's hash algorithm`. Re-create the local repo with `git init -b main --object-format=sha256`.
- Never commit `web.env`, `cloudflared.yml`, `data/`, `target/` or `*.log` — `.gitignore` covers them.
- Push: `cd ~/coding_projects/music-web && git add -A && git commit -m "..." && git push`

## Code map (read only what you need)
- `src/main/resources/static/index.html` — UI shell (Player/Queue/Library tabs, mini-player, Tap-to-listen buttons, sync/volume controls).
- `src/main/resources/static/app.js` — client state, SSE/control handling, audio playback, sync, queue/library rendering.
- `src/main/resources/static/styles.css` — responsive/mobile tabbed layout.
- `src/main/java/com/nourose/musicweb/web/ApiController.java` — REST API; mutating endpoints require master (`clientId`), admin endpoints require `X-Admin-Token`.
- `src/main/java/com/nourose/musicweb/web/StreamController.java` — `/api/stream/{trackId}` (cached/local file preferred, yt-dlp live fallback).
- `src/main/java/com/nourose/musicweb/web/RadioController.java` — `/api/radio` shared MP3 broadcast stream (public, GET/HEAD).
- `src/main/java/com/nourose/musicweb/service/RadioStreamService.java` — one station-wide producer (single ffmpeg, raw CBR MP3 frames stamped with broadcast time in a ring) + paced fan-out readers; no per-listener encoders, no reconnect on skip.
- `src/main/java/com/nourose/musicweb/model/BroadcastPoint.java` — `(Track track, long offsetMillis)` returned by `PlayerService.broadcastAt(serverMillis)`.
- `src/main/java/com/nourose/musicweb/service/MediaProbeService.java` — ffprobe duration probing for uploads/cached files (radio needs known durations).
- `src/main/java/com/nourose/musicweb/web/ApiExceptionHandler.java` — normalizes errors to `{"error":"..."}`.
- `src/main/java/com/nourose/musicweb/service/PlayerService.java` — server-authoritative playback clock/state machine, prefetch/advance.
- `src/main/java/com/nourose/musicweb/service/ControlService.java` — master/listener roles, owner-key claim, request/release.
- `src/main/java/com/nourose/musicweb/service/EventService.java` — SSE (`state`, `control`), heartbeats.
- `src/main/java/com/nourose/musicweb/service/QueueService.java` — priority/normal queue.
- `src/main/java/com/nourose/musicweb/service/CacheService.java` — yt-dlp cache/prefetch/download queue.
- `src/main/java/com/nourose/musicweb/service/LibraryService.java` — `data/library.json`, tracks/playlists/uploads/cache metadata.
- `src/main/java/com/nourose/musicweb/service/AudioStreamService.java` — byte-range file streaming.
- `src/main/java/com/nourose/musicweb/service/YtDlpAudioService.java` — yt-dlp integration.
- `src/main/java/com/nourose/musicweb/service/LavalinkSearchService.java` — search via Lavalink.
- `src/main/java/com/nourose/musicweb/model/*` — `Track`, `PlayerState`, `ControlState`, `QueueEntry`, `Playlist`, etc.
- `src/test/java/com/nourose/musicweb/**` — JUnit 5 + Mockito tests (`TrackTest`, `QueueServiceTest`, `LibraryServiceTest`, `CacheServiceTest`, `PlayerServiceTest`, `RadioStreamServiceTest`, `MediaProbeServiceTest`); `PlayerService` takes a package-private `LongSupplier` clock so tick/hold behavior is deterministic.

## Key behavior/gotchas (important)
- **Server-authoritative playback:** server owns position/state; clients command/report. Listeners extrapolate with `performance.now()` (not wall clock).
- **Master/listener:** new clients are listeners. Mutating API calls gated server-side. Owner key (`MASTER_KEY`) claims control; request grants control immediately. Master is not auto-demoted by default (`MASTER_AUTO_DEMOTE=false`).
- **Tap to listen:** prompt is derived from real state (`updateListenPrompt()` in `app.js`): shown whenever the station is playing and this device's audio is paused (autoplay blocked / fresh listener). Buttons: main player `#listen-btn` and mini-player `#mini-listen` (mobile Queue/Library). Native `<audio controls>` is master-only (`audio.controls = isMaster()`); listeners follow the station and **cannot pause it** — a listener `pause` event or media-session pause is immediately undone (`onPause`, `setupMediaSession`). Listener native seek snaps back with a toast (`onSeeked`).
- **Master is authoritative for play/pause:** master `onPlay` always posts `/api/player/play`, even when the local `state.playing` snapshot is still false. Do **not** re-add a `if (!state.playing) return;` guard there: a native play after a pause was silently dropped and the next `renderPlayer()` poll paused the audio again (~10 s auto-pause bug, fixed in `?v=26`).
- **Master clock reporting:** master posts `/api/player/report` with its real position; `PlayerService.reportPosition` ignores drift under 750 ms and clamps to duration. Server never snaps master audio to server time — master audio is the source of truth, listeners extrapolate.
- **Volume is local per device/player, not per song:** stored in `localStorage` key `musicweb-volume` (`userVolume` in `app.js`); never sent to server. UI label says "Volume (this device)"; crossfade control is master-only.
- **Search previews:** `ApiController.search` calls `LibraryService.addOrMatchRemote(found, false)`; previews live in memory (`previewTracks`, max 200) and are promoted/persisted by `ensurePersisted()` when played/queued/added to a playlist. They are not in `/api/library` or `library.json`. Search calls `LavalinkSearchService` (OkHttp timeouts 5s connect / 20s read / 25s call; malformed/non-YouTube-or-SoundCloud URLs rejected).
- **Matching:** `Track.fingerprint()` sorts tokens and strips upload noise (`Official Video`, `HD`, `feat.`) but keeps bracketed version markers (`Live`, `Remix`, `Acoustic`, `Cover`, `Remastered`, `Slowed`, `8D`, ...), so `Song (Live)` matches `Song - Live` but not the studio `Song`.
- **Restarts:** player queue/current state is in-memory only; restarting clears it. Check `/api/state` is idle (`playing=false`, `buffering=false`, `queue=0`) before `./restart.sh` unless the user explicitly authorized a restart; wait/poll up to ~40s for `/api/state` 200 after restart (startup takes a few seconds) and verify `music-web` is online.
- **Uploads:** `/api/upload` + `#upload-form` in the Library panel (master only).
- **Admin auth:** `ADMIN_TOKEN` must be set in `web.env` (no default); admin endpoints fail closed with 401 when unset. `requireAdmin` uses constant-time compare.
- **Cache:** playback-critical downloads run on a 2-thread pool (`music-cache-playback`); background prefetch is paced on one thread. `runDownload()` waits for background pacing outside the per-track lock so promoted downloads start immediately. `PlayerService.prepare()` polls the cache future in 500ms slices and aborts on generation change (skip/stop releases the preparer). `CacheService.prefetch` marks tracks `QUEUED` *before* starting downloads (a fast failure must not be overwritten to stuck `QUEUED`); local uploads are never marked `QUEUED`. Eviction is LRU by `max(file mtime, CacheService.touch(id))`; `StreamController` calls `touch()` when serving a cached remote file.
- **Queue metadata freshness:** `QueueEntry` snapshots the enqueue-time `Track`, but `PlayerService.state()`, prefetch and `moveQueue` re-resolve queued tracks from `LibraryService` by id. The client's `maybeStartCrossfade()` requires `next.sourceType === 'LOCAL' || next.cachedFileName`, so stale snapshots would silently disable preemptive crossfade for prefetched remote tracks.
- **Cache-before-play:** remote tracks are cached by yt-dlp before playable/seekable; next tracks prefetched.
- **Download progress:** `YtDlpAudioService.downloadTo(..., IntConsumer)` runs yt-dlp with `--newline` and parses `[download] N%` from stdout; `CacheService` keeps percentages in memory and exposes `GET /api/cache/progress` (public, `{trackId: pct}`). `CacheService.prefetch` marks QUEUED in one library save (`markCacheQueuedAll`); master UI polls progress every 1.5 s while something is QUEUED (`refreshDownloadProgress()` in `app.js`), updating badge `[data-progress-for]` and playlist `[data-playlist-progress]` in place. Completed/failed status appears on the next library refresh (10 s poll or triggered when a progress key disappears). Stale `QUEUED` entries without a file are reset to `NONE` on `LibraryService.load()`.
- **Playlist import:** `LibraryService.importTracksIntoPlaylist(playlistId, found)` resolves/matches all remote tracks and adds them to the playlist with a single save.
- **API:** public endpoints include `/api/state`, `/api/events`, `/api/library`, `/api/config`, `/api/cache/progress`, `/api/session`. Mutating endpoints need master `clientId`; `/api/admin/*` need `X-Admin-Token`.
- **Crossfade handoff (legacy per-track fallback only; not used in the broadcast chain):** when the master finishes a crossfade it posts `/api/player/finished` with `positionMillis` = already-played offset; `PlayerService.finished(token, positionMillis)` rejects stale tokens and starts the next track at that offset (`pendingStartPositionMillis`) so server clock and listeners stay in sync. `onEnded` posts default 0 and uses `loadedToken` (the audio actually loaded), not the latest server token. The client ignores stale-state snapshots until the handoff lands (`handoff` guard) and recovers if the crossfade stream fails (`crossfadeBlockedId`). `beginCrossfade(token, holdMillis)` holds natural advance for up to 120s.
- **SSE ordering:** `EventService.subscribe` queues the initial snapshot before the emitter becomes visible to publishers; `StreamController` live fallback is `Cache-Control: no-store` and `HEAD` does not spawn yt-dlp. The 15s `/api/state` poll is ignored when `updatedAt` is older than the last SSE snapshot (prevents slow poll responses overwriting newer state).
- **Frontend cache busting:** `index.html` references `styles.css`/`app.js` with `?v=N`. **Bump `N` on any frontend deploy** or Cloudflare/browser may serve stale UI.
- **Shared radio stream (`/api/radio`, "148IQ" design):** when the current track is radio-ready (`PlayerState.radioReady`: local/cached file + known duration), clients play one long-lived `/api/radio?n=<nonce>` stream (`app.js` `radioActive`) instead of switching `/api/stream/{id}` per track. `RadioStreamService` runs **one** station-wide producer thread (`music-radio-producer`) with **one** ffmpeg process encoding the timeline from `PlayerService.broadcastAt(serverMillis)` (hard cuts, no crossfade in the broadcast chain) into raw CBR MP3 frames (192 kbps/44.1 kHz, no ID3/Xing) stamped with their broadcast time and kept in a ring (~30s). Listener requests are paced fan-out readers: each frame is sent ~300 ms (`PREFILL_MS`) before its broadcast time; a listener >1.5 s behind skips to the live edge. The producer idles with no ffmpeg and clears the ring when there are no listeners or `broadcastAt` is null; the listener cursor never moves backwards (catch-up waits after the last sent frame, so buffered frames are not replayed).
  - **Timeline (`PlayerService`):** `timelineSeq` bumps on scheduleSwitch/activate/start/prepare-ready/play/pause/seek/stop/cancel; `timelineRevision` bumps whenever the *future* broadcast mapping changes (enqueue, schedule/cancel switch, queue move/remove/clear, crossfade handoff/expiry, master report correction, markDuration, start/stop) and makes the producer drop unsent frames (`> now + PREFILL_MS`) and regenerate. `skip`/`playNow` schedule a switch at `switchAt = clamp(now + musicweb.radio.skip-lead-ms (default 1500, env RADIO_SKIP_LEAD_MS), now, currentTrackEnd)`; natural advances anchor the next track exactly at the boundary time. The pending target stays in the queue and is promoted by entry id via `QueueService.take(entryId)`; pause/discard leaves it queued, a double-skip drops the old target and targets the next, `playNow`/remove/clearQueue cancel pending. `broadcastAt(serverMillis)` returns a `BroadcastPoint(track, offsetMillis)` derived from the same timeline as `tick()`.
  - **Cuts vs switches (`streamCutSeq`):** `streamCutSeq` bumps only when buffered audio becomes invalid for everyone — `pause`, `play` resume from pause (a no-op `play()` while already playing keeps the timeline), `seek`, `stop`, `start`. It does **not** bump on skip, queue edits, or natural advance. Clients key the stream on `streamCutSeq`: one stream stays open across skips/queue edits/natural boundaries; it is reopened (new `?n=` nonce) only when `streamCutSeq` changes or after ended/error (with backoff). Clients fall back to per-track `/api/stream/{id}` for uncached/live tracks or failures.
  - **State/SSE:** `PlayerState` and both `state` and lightweight `position` SSE events carry `radioReady`, `timelineSeq`, `trackStartAtServerMs`, `switchAtServerMs`, `switchToTrackId`, `streamCutSeq` (plus `updatedAt`/`serverNow`). Radio clients skip legacy `/player/report`, `/player/finished`, client crossfade, and audio-clock progress; UI progress/Media Session use `serverPosition()`. `/api/radio` is public; disable with `RADIO_ENABLED=false`. Keep radio gated from legacy crossfade (`startCrossfade`, `maybeStartCrossfade`, master report loop) when editing `app.js`.
- **Durations:** `MediaProbeService` (ffprobe derived from `musicweb.ffmpeg.path`, override `musicweb.ffprobe.path`) probes uploads in `LibraryService.addUpload`, cached files in `markCacheReady`, and backfills missing durations in a background daemon thread at startup. Radio requires duration > 0; if a track still lacks one, clients fall back to per-track playback (where legacy master `loadedmetadata` reports it).
- **Mobile/background & no-tab playback:** the server clock never freezes by default (`musicweb.clock.idle-freeze-seconds=${IDLE_FREEZE_SECONDS:0}`; 0 = disabled), so the station keeps advancing through the queue with zero connected tabs; reopening a tab joins the current song at its live position (if the queue ran out, the station is idle). On the client, `onPause` ignores hidden-page pauses, `scheduleHiddenResume()` retries resuming an OS/browser-induced hidden pause (capped at 4 attempts per hidden session, suppressed for 1.5s after a real user pause; Media Session `pause` sets `lastPauseAt`), and `visibilitychange` resyncs audio. The continuous radio stream is what lets playback survive screen lock/background tab suspension at track boundaries; actual audio output still requires a device with an open tab playing the audio element — a closed browser cannot emit sound; the station itself keeps progressing.
- **Data:** runtime data lives in `data/` (library JSON, cached/uploaded music). Avoid destructive changes.

## Quick task checklist for agents
1. Read this file + only the specific source files needed.
2. For UI bugs, check `index.html` + `app.js` + `styles.css` together.
3. For playback/control bugs, check `ApiController` + relevant service (`PlayerService`/`ControlService`/`EventService`).
4. After frontend edits, bump asset `?v=N` in `index.html`.
5. Build with Maven before deploy; restart PM2 with `--update-env` when env/config changed.
