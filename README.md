# Music Web

Standalone Java 21 web music player. No Discord involved.

## What it does

- Upload local audio files.
- Search YouTube/SoundCloud through the existing Lavalink node.
- Import YouTube playlists; local files with the same title/artist are auto-linked.
- Playlists with normal queue plus "Play next" / "After".
- Remote songs are cached by `yt-dlp` **before** they play, so the audio seeker and sync work.
- The next 5 queued songs are prefetched in the background, slowly paced so YouTube is not hammered.
- A playlist can be downloaded in the background with the playlist **Download** button.
- The waiting queue can be saved as a playlist in one step (**Save as playlist**).
- Cached downloads are loudness-normalized to about -14 LUFS, so one song is not
  much louder than the next.
- If a download fails the live stream still plays, but seeking is unavailable for that song.
- `/admin.html` lists cached files, matched uploads, and failures with Delete / Unlink / Retry.

Plays are counted by the server clock (the browser `ended` event is only a fast path).
Skips and stops never count. The clock keeps running for `IDLE_FREEZE_SECONDS`
(default 120) after the last tab disconnects, then freezes.

## Player UI

- Phones use a three-tab shell (**Player / Queue / Library**) with a fixed bottom
  bar, so the queue never stretches the whole page. The queue list scrolls inside
  its own panel, shows the current song pinned at the top, and has per-row
  **Play now** / **Remove** actions plus **Save as playlist** and **Clear** buttons.
- When you browse the Queue or Library tab, a compact mini player shows the current
  title and progress; tap it to return to the Player.
- Play/pause is left to the browser's own media controls; the custom controls are
  **Skip** and **Stop** (Stop asks for confirmation because it clears the queue).
- Everyone gets a local volume slider; it is never sent to the server.
- Listeners see a collapsible **Sync offset** control (-1 s / -0.1 s / +0.1 s / +1 s /
  Reset / Resync) because device buffering varies.
- Playlists keep their tracks collapsed behind **Show N songs**; long track lists
  scroll inside a capped area instead of becoming a 100-screen page.
- Long actions (upload, search, import, playlist download/delete) disable their
  button and show progress or a busy label instead of looking frozen.
- Errors come back as short messages, not raw JSON.
- Static assets are referenced with a `?v=N` query. Bump it in `index.html` when
  changing `styles.css` or `app.js`, otherwise Cloudflare/browser caches can serve
  the old UI for up to four hours.

## Master / listening mode

New visitors are listeners: they hear the same stream but cannot change the
queue, search, upload, or seek.

- Put `MASTER_KEY=<a long random secret>` in `web.env`. A device that enters this
  key once (**Owner key** button) becomes master instantly and remembers it in
  `localStorage`. Use it on your phone/laptop to reclaim control of a forgotten tab.
- A listener can **Request control** and gets control immediately.
- The master is **not demoted automatically**. Mobile browsers throttle background
  timers and drop SSE when the screen locks; auto-demotion used to remove control
  (and the native media controls) while music was still playing. Anyone can still
  request control, and the owner key always reclaims it. Set
  `MASTER_AUTO_DEMOTE=true` to restore the old grace-based demotion.
- Listeners get a "Tap to listen" button because mobile browsers block autoplay.
- The server publishes its song position over SSE; listeners extrapolate it with a
  monotonic clock (not the device wall clock), so a phone with the wrong time still
  syncs. They correct their audio position when they drift more than ~2 seconds.
  Expect roughly 0.5–2 s of skew depending on device buffering — not sample-perfect sync.
- The server clock keeps running for `IDLE_FREEZE_SECONDS` (default 120) after the
  last tab disconnects, so a locked phone does not stop the station. After that it
  freezes and resumes from the same spot when someone reconnects.
- Listeners can use the manual Sync offset control to nudge playback.
- All control endpoints are gated server-side; hiding buttons is only cosmetic.
- The browser Media Session is populated (title/artist, play/pause/next/seek), so
  the OS media notification stays alive through track changes and background play.

`web.env` now holds:

```
LAVALINK_PASSWORD=...
YTDLP_PATH=/home/nourose/.local/bin/yt-dlp
FFMPEG_PATH=/home/nourose/tools/ffmpeg/bin
ADMIN_TOKEN=...
MASTER_KEY=...
# optional: MASTER_GRACE_SECONDS=10
# optional: MASTER_AUTO_DEMOTE=false
# optional: IDLE_FREEZE_SECONDS=120
```

Generate a key with `openssl rand -hex 32` and restart with `./restart.sh` after
adding it. If `MASTER_KEY` is empty, the owner-key button cannot promote anyone;
a listener can still gain control by request (or instantly if there is no master).

## Browser background playback

On phones, browsers suspend background tabs aggressively. If the music stops when
the screen locks:

- Brave Android: Settings → Media → enable background playback; disable battery
  optimization for Brave.
- Brave desktop: Settings → Performance → turn off Memory Saver for
  `music.nourose.com` (or add it to the exception list).
- Keep the tab open; the Wake Lock only applies while the page is visible.

## Local build

```bash
mvn clean package
java -jar target/music-web.jar
```

Open `http://localhost:8081`. Port 8080 is reserved by another app's tunnel route.

## Server build/deploy

```bash
cd ~/coding_projects/music-web
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ~/tools/apache-maven-3.9.9/bin/mvn -B -q clean package
export PM2_HOME=/home/nourose/.pm2-musicbot
pm2 restart music-web --update-env
```

Useful commands: `pm2 status`, `pm2 logs music-web`, `pm2 restart music-web`.

`web.env` holds secrets and tool paths:

```
LAVALINK_PASSWORD=...
YTDLP_PATH=/home/nourose/.local/bin/yt-dlp
FFMPEG_PATH=/home/nourose/tools/ffmpeg/bin
ADMIN_TOKEN=...
```

Keep `web.env` mode `600`.

## Cloudflare Tunnel

The app binds `127.0.0.1:8081`. Do **not** put it on 8080: `repo.nourose.com/ws`
already routes there.

`ecosystem.config.cjs` runs under `PM2_HOME=~/.pm2-musicbot`, started by
`pm2-musicbot.service`. The tunnel is its own systemd service
(`cloudflared-music.service`) using `/etc/cloudflared/music.nourose.com.yml`,
hostname `music.nourose.com` → `http://127.0.0.1:8081`. PM2 no longer manages the
tunnel process.

**Intentional:** `music.nourose.com` stays publicly reachable — do **not** put a
Cloudflare Access / Zero Trust policy in front of it. Listeners join with just the
link; only `/api/admin/*` is protected (by `X-Admin-Token`), and mutating endpoints
are gated by the master/listener role.

## Notes

- Lavalink is used for search/metadata only. It does not expose raw audio to browsers.
- `yt-dlp` streams live audio to `/api/stream/{id}` and downloads the cache.
- New cache downloads pass through `loudnorm` (`I=-14:TP=-1.5:LRA=11`).
  `tools/normalize-cache.py` re-normalizes the existing cache in place (two-pass,
  atomic replace, skips files touched in the last 30 minutes):
  `python3 tools/normalize-cache.py` (logs to `~/normalize-cache.log`).
- ffmpeg lives at `~/tools/ffmpeg/bin` on this server.
