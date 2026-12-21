# music-web TODO (agent)

Context: open shared " friends radio\ (same song at same time, anyone can queue). Prioritize sync correctness + reliability over secrecy.

## P0 - Sync correctness (do first)
- [x] IN PROGRESS: Add playToken guard to /player/report, /player/seek, /player/crossfade (server + frontend) so stale requests cannot affect the next track.
- [x] IN PROGRESS: Clamp/validate master-reported position, seek position, crossfade hold, and track duration (reject <=0 / absurd values) to prevent clock jumps/freezes.
- [ ] Add lightweight guard logs/metrics for ignored stale reports/seeks.

## P1 - Reliability / smooth playback
- [ ] Move SSE/control publishes out of synchronized sections; send async with bounded per-client queue and drop slow clients (avoid one stalled tab freezing station).
- [ ] Configure scheduler pool (spring.task.scheduling.pool.size) so tick/heartbeat/control tick don't contend on one thread.
- [x] Reduce state payload churn: publish full state on real changes; make periodic tick lightweight (position-only) or lower frequency.
- [ ] Fix AudioStreamService range handling: handle ytes=0- as 206 properly, avoid InputStream.skip() short-skip bug (use RandomAccessFile/channel), add basic cache headers/validators.
- [ ] Harden yt-dlp path: add -- before URL, kill process descendants on timeout/close, clean .part/temp files on failure/startup sweep, log live-fallback errors in StreamController.
- [ ] Pin loudnorm output sample rate (-ar 44100) in yt-dlp postprocessor args; keep transcode settings consistent.

## P2 - Library/queue quality
- [ ] Dedupe remote tracks by stable key (sourceType + canonical URL/video id) to avoid duplicate rows/split play counts/duplicate downloads.
- [ ] Tighten fingerprint matching (keep numbers/version markers; avoid overwriting local metadata unless confidently linked).
- [ ] Fix playlist concurrency/DTOs: don't expose/mutate live Playlist lists during JSON serialization; add getPlaylist(id); avoid snapshot+scan for single playlist.
- [ ] Debounce library saves / add .bak recovery on corrupt library.json.

## P3 - Low-effort hardening (nice for public tunnel)
- [ ] Upload content-type allowlist + X-Content-Type-Options: nosniff + safe Content-Disposition.
- [ ] Restrict http search identifiers to allowed hosts (YouTube/SoundCloud) / validate URL scheme.
- [x] Avoid leaking internal Lavalink/exception details to clients.
- [ ] Remove/neutralize infra secrets/details in docs/default configs where possible.

## Notes
- Frontend was not fully reviewed previously; only targeted sync/transport paths inspected.
- No automated tests exist (src/test missing). Add tests when touching player state machine.
