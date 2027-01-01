package com.nourose.musicweb.service;

import com.nourose.musicweb.model.BroadcastPoint;
import com.nourose.musicweb.model.Track;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One shared broadcast stream for the whole station.
 *
 * <p>A single producer thread encodes the station timeline (one ffmpeg process
 * at a time, switching tracks at exact MP3 frame boundaries) into a ring of
 * MP3 frames stamped with the server time at which they should be heard.
 * Listener connections are fan-out readers of that ring: they never spawn
 * their own encoder, and a skip/seek/pause does not make them reconnect. The
 * server cuts the shared output at a scheduled frame, so every listener hears
 * the transition from the same frame at the same time.
 *
 * <p>Consumers are paced: a frame due at time {@code t} is sent roughly
 * {@link #PREFILL_MS} ahead of {@code t}, which keeps each browser's buffer
 * small and steady instead of letting clients build different buffer depths.
 */
@Service
public class RadioStreamService {

    private static final Logger LOG = LoggerFactory.getLogger(RadioStreamService.class);
    static final int SAMPLE_RATE = 44100;
    static final int BITRATE_KBPS = 192;
    static final int FRAME_SAMPLES = 1152;
    /** Nanoseconds of audio in one MPEG-1 Layer III frame (1152 samples at 44.1 kHz). */
    static final long FRAME_NANOS = Math.round(FRAME_SAMPLES * 1_000_000_000.0 / SAMPLE_RATE);
    /** Audio sent ahead of its broadcast time so browsers keep a small steady buffer. */
    static final long PREFILL_MS = 300;
    /** How far ahead of wall clock the producer generates frames. */
    static final long LEAD_MS = 900;
    /** Frames older than this are dropped from the ring. */
    static final long RING_KEEP_MS = 30_000;
    /** A listener this far behind live skips ahead instead of lagging. */
    static final long MAX_LISTENER_LAG_MS = 1_500;
    /** A listener waiting this long with no audio after the first frames gets EOF. */
    static final long STALL_CLOSE_MS = 30_000;

    private final PlayerService player;
    private final LibraryService library;
    private final CacheService cache;
    private final String ffmpegBinary;
    private final boolean enabled;
    private final LongSupplier clock;

    private final Object lock = new Object();
    private final ArrayDeque<Frame> ring = new ArrayDeque<>();
    private final AtomicInteger listeners = new AtomicInteger();
    private Thread producerThread;
    private volatile boolean running;
    private volatile Segment activeSegment;

    // Producer-thread state.
    private long nextFrameNanos;
    private long lastCutSeq = Long.MIN_VALUE;
    private String zeroTrackId;
    private int zeroOpens;

    /** Last encoder problem, surfaced in the 503 body when no audio starts. */
    private volatile String failureMessage;

    @Autowired
    public RadioStreamService(PlayerService player,
                              LibraryService library,
                              CacheService cache,
                              @Value("${musicweb.ffmpeg.path:/home/nourose/tools/ffmpeg}") String ffmpegPath,
                              @Value("${musicweb.radio.enabled:true}") boolean enabled) {
        this(player, library, cache, ffmpegPath, enabled, System::currentTimeMillis);
    }

    RadioStreamService(PlayerService player,
                       LibraryService library,
                       CacheService cache,
                       String ffmpegPath,
                       boolean enabled,
                       LongSupplier clock) {
        this.player = player;
        this.library = library;
        this.cache = cache;
        this.ffmpegBinary = resolveFfmpeg(ffmpegPath);
        this.enabled = enabled;
        this.clock = clock;
    }

    public boolean enabled() {
        return enabled;
    }

    static String resolveFfmpeg(String configured) {
        if (configured == null || configured.isBlank()) {
            return "ffmpeg";
        }
        Path path = Path.of(configured.trim());
        if (Files.isDirectory(path)) {
            Path inBin = path.resolve("bin").resolve("ffmpeg");
            if (Files.isExecutable(inBin)) {
                return inBin.toString();
            }
            Path direct = path.resolve("ffmpeg");
            if (Files.isExecutable(direct)) {
                return direct.toString();
            }
        }
        return configured.trim();
    }

    /** Sets response headers shared by GET and HEAD. */
    public void setHeaders(HttpServletResponse response) {
        response.setContentType("audio/mpeg");
        response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Accept-Ranges", "none");
    }

    /**
     * Attaches one listener to the shared broadcast. The listener starts at
     * the live edge and receives the same frames every other listener gets,
     * paced to wall clock. The connection stays open through skips, queue
     * edits and natural track changes.
     */
    public void stream(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!enabled) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND, "Radio stream is disabled.");
            return;
        }
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            setHeaders(response);
            response.setStatus(HttpServletResponse.SC_OK);
            return;
        }
        listeners.incrementAndGet();
        synchronized (lock) {
            lock.notifyAll(); // wake an idle producer immediately for the new listener
        }
        try {
            streamLoop(response);
        } finally {
            listeners.decrementAndGet();
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    private void streamLoop(HttpServletResponse response) throws IOException {
        ensureProducerStarted();
        OutputStream out = null;
        long cursorNanos = 0L;
        long firstFrameDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        long lastSentNanos = System.nanoTime();
        int framesSent = 0;
        try {
            while (running && !Thread.currentThread().isInterrupted()) {
                List<Frame> batch = new ArrayList<>(4);
                boolean giveUp = false;
                synchronized (lock) {
                    long nowNanos = clock.getAsLong() * 1_000_000L;
                    if (cursorNanos == 0L) {
                        cursorNanos = nowNanos;
                    }
                    for (int i = 0; i < 8; i++) {
                        Frame frame = frameAtOrAfterLocked(cursorNanos);
                        if (frame == null) {
                            if (batch.isEmpty()) {
                                // Nothing queued ahead: wait for the producer.
                                if (framesSent == 0 && System.nanoTime() > firstFrameDeadline) {
                                    giveUp = true;
                                    break;
                                }
                                if (framesSent > 0 && System.nanoTime() - lastSentNanos
                                        > TimeUnit.MILLISECONDS.toNanos(STALL_CLOSE_MS)) {
                                    giveUp = true;
                                    break;
                                }
                                // Keep the cursor after the last frame already sent:
                                // moving it back to "now" would replay buffered frames.
                                lock.wait(60);
                            }
                            break;
                        }
                        if (frame.timeNanos < nowNanos - MAX_LISTENER_LAG_MS * 1_000_000L) {
                            // This listener is too far behind live (slow network
                            // or a suspended tab); jump to the live edge.
                            cursorNanos = nowNanos;
                            break;
                        }
                        long dueNanos = frame.timeNanos - PREFILL_MS * 1_000_000L;
                        if (nowNanos < dueNanos) {
                            if (batch.isEmpty()) {
                                long waitMs = Math.max(1L,
                                        Math.min(60L, (dueNanos - nowNanos + 999_999L) / 1_000_000L));
                                lock.wait(waitMs);
                            }
                            break;
                        }
                        batch.add(frame);
                        cursorNanos = frame.timeNanos + 1;
                    }
                }
                if (giveUp) {
                    break;
                }
                if (batch.isEmpty()) {
                    continue;
                }
                if (out == null) {
                    // Commit only once audio exists so a failing stream can
                    // still answer with a proper error status.
                    setHeaders(response);
                    response.setStatus(HttpServletResponse.SC_OK);
                    out = response.getOutputStream();
                }
                for (Frame frame : batch) {
                    out.write(frame.bytes);
                }
                out.flush();
                framesSent += batch.size();
                lastSentNanos = System.nanoTime();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (isClientAbort(e)) {
                LOG.debug("Radio listener disconnected: {}", e.toString());
            } else {
                LOG.warn("Radio stream write failed: {}", e.toString());
            }
            return;
        }
        if (framesSent == 0 && !response.isCommitted()) {
            String message = failureMessage;
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    message == null ? "The radio stream has no audio right now." : message);
        }
    }

    private Frame frameAtOrAfterLocked(long timeNanos) {
        for (Frame frame : ring) {
            if (frame.timeNanos >= timeNanos) {
                return frame;
            }
        }
        return null;
    }

    // ---- Producer ----------------------------------------------------------

    private void ensureProducerStarted() {
        synchronized (lock) {
            if (running) {
                return;
            }
            running = true;
            producerThread = new Thread(this::produce, "music-radio-producer");
            producerThread.setDaemon(true);
            producerThread.start();
        }
    }

    private void produce() {
        Segment segment = null;
        long lastRevision = Long.MIN_VALUE;
        nextFrameNanos = 0L;
        zeroTrackId = null;
        zeroOpens = 0;
        try {
            while (running) {
                try {
                    long nowNanos = clock.getAsLong() * 1_000_000L;
                    long rev = player.timelineRevision();
                    if (rev != lastRevision) {
                        // Pending switches or queue edits changed the future
                        // mapping: drop frames the listeners have not been sent
                        // yet (they are sent PREFILL ms before their time) and
                        // regenerate from the first stale frame.
                        lastRevision = rev;
                        long firstDropped = 0L;
                        synchronized (lock) {
                            long keepUntil = nowNanos + PREFILL_MS * 1_000_000L;
                            while (!ring.isEmpty() && ring.peekLast().timeNanos > keepUntil) {
                                firstDropped = ring.pollLast().timeNanos;
                            }
                            if (firstDropped > 0L) {
                                nextFrameNanos = firstDropped;
                            }
                        }
                        if (firstDropped > 0L) {
                            closeSegment(segment, "timeline");
                            segment = null;
                        }
                    }
                    if (listeners.get() == 0) {
                        // Nobody listening: keep no encoder running.
                        if (segment != null) {
                            closeSegment(segment, "idle");
                            segment = null;
                        }
                        synchronized (lock) {
                            if (!ring.isEmpty()) {
                                ring.clear();
                            }
                            nextFrameNanos = 0L;
                            lock.wait(200);
                        }
                        continue;
                    }
                    long cut = player.cutSeq();
                    if (cut != lastCutSeq) {
                        lastCutSeq = cut;
                        closeSegment(segment, "cut");
                        segment = null;
                        synchronized (lock) {
                            ring.clear();
                            nextFrameNanos = nowNanos;
                            failureMessage = null;
                            lock.notifyAll();
                        }
                    }
                    if (nextFrameNanos == 0L || nextFrameNanos < nowNanos - 100_000_000L) {
                        // First frame, or resuming after an idle gap (pause / buffering).
                        // Drop stale future frames so the ring stays ordered by time.
                        synchronized (lock) {
                            ring.clear();
                            nextFrameNanos = nowNanos;
                        }
                    }
                    if (nextFrameNanos - nowNanos >= LEAD_MS * 1_000_000L) {
                        synchronized (lock) {
                            lock.wait(15);
                        }
                        continue;
                    }
                    long frameNanos = nextFrameNanos;
                    long frameMillis = frameNanos / 1_000_000L;
                    BroadcastPoint point = player.broadcastAt(frameMillis);
                    if (point == null) {
                        // Nothing audible (paused / buffering / out of ready tracks).
                        closeSegment(segment, "idle");
                        segment = null;
                        synchronized (lock) {
                            lock.wait(25);
                        }
                        continue;
                    }
                    boolean sameTrack = segment != null && segment.track.id().equals(point.track().id())
                            && segment.offsetNear(frameNanos, point.offsetMillis());
                    if (!sameTrack) {
                        closeSegment(segment, "switch");
                        segment = null;
                        try {
                            segment = openSegment(point.track(), point.offsetMillis(), frameNanos);
                        } catch (Exception openError) {
                            failureMessage = "Cannot play '" + point.track().title() + "': " + openError;
                            long jump = skipAheadMillis(point);
                            nextFrameNanos = frameNanos + jump * 1_000_000L;
                            Thread.sleep(Math.max(5L, Math.min(50L, jump / 10L)));
                            continue;
                        }
                    }
                    byte[] frame;
                    try {
                        frame = readMp3Frame(segment.in);
                    } catch (IOException readError) {
                        frame = null;
                    }
                    if (frame == null) {
                        closeSegment(segment, "eof");
                        segment = null;
                        if (player.timelineRevision() != rev || player.cutSeq() != lastCutSeq) {
                            continue; // retry this frame time under the new timeline
                        }
                        long jump = skipAheadMillis(point);
                        nextFrameNanos = frameNanos + jump * 1_000_000L;
                        Thread.sleep(5);
                        continue;
                    }
                    // A cut or timeline edit may have happened while blocked reading.
                    if (player.cutSeq() != lastCutSeq || player.timelineRevision() != rev) {
                        closeSegment(segment, "timeline");
                        segment = null;
                        continue;
                    }
                    zeroTrackId = null;
                    zeroOpens = 0;
                    synchronized (lock) {
                        ring.addLast(new Frame(frame, frameNanos));
                        pruneRingLocked(clock.getAsLong() * 1_000_000L);
                        nextFrameNanos = frameNanos + FRAME_NANOS;
                        failureMessage = null;
                        lock.notifyAll();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOG.warn("Radio producer error: {}", e.toString());
                    failureMessage = e.getMessage() == null ? e.toString() : e.getMessage();
                    closeSegment(segment, "error");
                    segment = null;
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            closeSegment(segment, "shutdown");
            synchronized (lock) {
                running = false;
                lock.notifyAll();
            }
        }
    }

    /**
     * When a track yields no audio frames (missing/corrupt file, or metadata
     * longer than the actual audio), step past the gap instead of reopening
     * ffmpeg for the same spot forever.
     */
    private long skipAheadMillis(BroadcastPoint point) {
        if (point.track().id().equals(zeroTrackId)) {
            zeroOpens += 1;
        } else {
            zeroTrackId = point.track().id();
            zeroOpens = 1;
        }
        if (zeroOpens >= 3) {
            Long duration = point.track().durationMillis();
            long remaining = duration == null ? 0L : Math.max(0L, duration - point.offsetMillis());
            long jump = remaining + 100L;
            LOG.warn("Radio cannot encode '{}' at {}ms; skipping {}ms ahead",
                    point.track().title(), point.offsetMillis(), jump);
            zeroOpens = 0;
            return jump;
        }
        return 50L;
    }

    private void pruneRingLocked(long nowNanos) {
        long cutoff = nowNanos - RING_KEEP_MS * 1_000_000L;
        while (!ring.isEmpty() && ring.peekFirst().timeNanos < cutoff) {
            ring.pollFirst();
        }
    }

    private Segment openSegment(Track track, long offsetMillis, long anchorNanos) throws IOException {
        Path file = library.localPath(track);
        if (!track.isLocal()) {
            cache.touch(track.id());
        }
        List<String> command = buildCommand(ffmpegBinary, file, offsetMillis);
        Process process = new ProcessBuilder(command).start();
        drainStderr(process.getErrorStream());
        Segment segment = new Segment(track, process, anchorNanos, offsetMillis);
        activeSegment = segment;
        return segment;
    }

    private void closeSegment(Segment segment, String reason) {
        if (segment == null) {
            return;
        }
        if (activeSegment == segment) {
            activeSegment = null;
        }
        try {
            segment.in.close();
        } catch (IOException ignored) {
            // Process teardown below handles the rest.
        }
        destroyTree(segment.process, 200);
    }

    private void drainStderr(InputStream err) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[4096];
            StringBuilder tail = new StringBuilder();
            try (InputStream input = err) {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    String text = new String(buffer, 0, read, StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) {
                        tail.append(text).append(' ');
                        if (tail.length() > 600) {
                            tail.delete(0, tail.length() - 600);
                        }
                        failureMessage = tail.toString().trim();
                    }
                }
            } catch (IOException ignored) {
                // Process output is best-effort.
            }
        }, "music-radio-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    // ---- ffmpeg + MP3 framing ----------------------------------------------

    /**
     * ffmpeg invocation that decodes one track from {@code offsetMillis} to raw
     * CBR MPEG-1 Layer III frames on stdout. No ID3/Xing headers so frames from
     * consecutive segments can be concatenated into one endless stream.
     */
    static List<String> buildCommand(String ffmpegBinary, Path file, long offsetMillis) {
        List<String> command = new ArrayList<>(List.of(
                ffmpegBinary, "-hide_banner", "-loglevel", "error", "-nostdin"
        ));
        if (offsetMillis > 0) {
            command.add("-ss");
            command.add(seconds(offsetMillis));
        }
        command.add("-i");
        command.add(file.toString());
        command.addAll(List.of(
                "-vn",
                "-af", "aresample=" + SAMPLE_RATE
                        + ",aformat=sample_fmts=fltp:channel_layouts=stereo,asetpts=PTS-STARTPTS",
                "-c:a", "libmp3lame",
                "-b:a", BITRATE_KBPS + "k",
                "-ar", String.valueOf(SAMPLE_RATE),
                "-ac", "2",
                "-id3v2_version", "0",
                "-write_id3v1", "0",
                "-write_xing", "0",
                "-f", "mp3",
                "pipe:1"));
        return command;
    }

    private static String seconds(long millis) {
        return String.format(Locale.ROOT, "%.3f", millis / 1000.0);
    }

    /**
     * Reads one complete raw MPEG-1 Layer III frame (as produced by
     * {@link #buildCommand}) from the stream, skipping an ID3v2 tag if one is
     * present. Returns {@code null} at end of stream.
     */
    static byte[] readMp3Frame(InputStream in) throws IOException {
        byte[] header = new byte[4];
        if (!readFully(in, header, 0, 4)) {
            return null;
        }
        int id3Skips = 0;
        while (header[0] == 'I' && header[1] == 'D' && header[2] == '3' && id3Skips++ < 4) {
            byte[] rest = new byte[6];
            if (!readFully(in, rest, 0, 6)) {
                return null;
            }
            int size = ((rest[2] & 0x7F) << 21) | ((rest[3] & 0x7F) << 14)
                    | ((rest[4] & 0x7F) << 7) | (rest[5] & 0x7F);
            skipFully(in, size);
            if (!readFully(in, header, 0, 4)) {
                return null;
            }
        }
        int frameLength;
        int resyncs = 0;
        while ((frameLength = frameLength(header)) < 0) {
            if (++resyncs > 4096) {
                return null;
            }
            header[0] = header[1];
            header[1] = header[2];
            header[2] = header[3];
            int next = in.read();
            if (next < 0) {
                return null;
            }
            header[3] = (byte) next;
        }
        byte[] frame = new byte[frameLength];
        System.arraycopy(header, 0, frame, 0, 4);
        if (!readFully(in, frame, 4, frameLength - 4)) {
            return null;
        }
        return frame;
    }

    /** Frame length in bytes for an MPEG-1 Layer III header, or -1 if it is not one. */
    static int frameLength(byte[] h) {
        int b0 = h[0] & 0xFF;
        int b1 = h[1] & 0xFF;
        int b2 = h[2] & 0xFF;
        if (b0 != 0xFF || (b1 & 0xE0) != 0xE0) {
            return -1;
        }
        int version = (b1 >> 3) & 0x03;
        int layer = (b1 >> 1) & 0x03;
        if (version != 3 || layer != 1) {
            return -1; // only MPEG-1 Layer III (44.1/48/32 kHz) is produced
        }
        int bitrateIndex = (b2 >> 4) & 0x0F;
        int sampleIndex = (b2 >> 2) & 0x03;
        int padding = (b2 >> 1) & 0x01;
        if (bitrateIndex < 1 || bitrateIndex > 14 || sampleIndex == 3) {
            return -1;
        }
        int[] bitrates = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
        int[] sampleRates = {44100, 48000, 32000};
        int bitrate = bitrates[bitrateIndex];
        int sampleRate = sampleRates[sampleIndex];
        return 144 * bitrate * 1000 / sampleRate + padding;
    }

    private static boolean readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, offset + read, length - read);
            if (n < 0) {
                return false;
            }
            read += n;
        }
        return true;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    return;
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    private static boolean isClientAbort(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String name = t.getClass().getSimpleName();
            if (name.contains("ClientAbort") || name.contains("AsyncRequestNotUsable")) {
                return true;
            }
            String message = t.getMessage();
            if (message != null && (message.contains("Broken pipe")
                    || message.contains("Connection reset") || message.contains("closed by"))) {
                return true;
            }
        }
        return false;
    }

    private static void destroyTree(Process process, long graceMillis) {
        if (process == null) {
            return;
        }
        try {
            process.descendants().forEach(ph -> {
                try {
                    ph.destroyForcibly();
                } catch (Exception ignored) {
                    // Already gone.
                }
            });
        } catch (Exception ignored) {
            // Descendant lookup unavailable.
        }
        try {
            process.destroy();
        } catch (Exception ignored) {
            // Already gone.
        }
        try {
            if (!process.waitFor(graceMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(graceMillis, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try {
                process.destroyForcibly();
            } catch (Exception ignored) {
                // Already gone.
            }
        } catch (Exception ignored) {
            try {
                process.destroyForcibly();
            } catch (Exception ignored2) {
                // Already gone.
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        Thread thread = producerThread;
        if (thread != null) {
            thread.interrupt();
        }
        Segment segment = activeSegment;
        if (segment != null) {
            destroyTree(segment.process, 200);
        }
    }

    private static final class Segment {
        final Track track;
        final Process process;
        final InputStream in;
        final long anchorNanos;
        final long anchorOffsetMillis;
        int framesRead;

        Segment(Track track, Process process, long anchorNanos, long anchorOffsetMillis) {
            this.track = track;
            this.process = process;
            this.in = process.getInputStream();
            this.anchorNanos = anchorNanos;
            this.anchorOffsetMillis = anchorOffsetMillis;
        }

        boolean offsetNear(long atNanos, long expectedOffsetMillis) {
            long expected = anchorOffsetMillis + (atNanos - anchorNanos) / 1_000_000L;
            return Math.abs(expected - expectedOffsetMillis) <= 80L;
        }
    }

    private static final class Frame {
        final byte[] bytes;
        final long timeNanos;

        Frame(byte[] bytes, long timeNanos) {
            this.bytes = bytes;
            this.timeNanos = timeNanos;
        }
    }
}
