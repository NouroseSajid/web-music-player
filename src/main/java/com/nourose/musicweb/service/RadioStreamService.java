package com.nourose.musicweb.service;

import com.nourose.musicweb.model.RadioPlan;
import com.nourose.musicweb.model.Track;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Continuous radio stream: one MP3 response per listener, produced by ffmpeg
 * from the current song and the ready queued songs, joined with crossfades.
 * The browser plays a single audio source across song boundaries, so track
 * changes do not need JavaScript or a new {@code <audio>} load to keep music
 * playing.
 */
@Service
public class RadioStreamService {

    private static final Logger LOG = LoggerFactory.getLogger(RadioStreamService.class);
    private static final int SAMPLE_RATE = 44100;
    private static final int BITRATE_KBPS = 192;
    private static final long MIN_CROSSFADE_MILLIS = 50;

    private final PlayerService player;
    private final LibraryService library;
    private final CacheService cache;
    private final String ffmpegBinary;
    private final boolean enabled;
    private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();

    public RadioStreamService(PlayerService player,
                              LibraryService library,
                              CacheService cache,
                              @Value("${musicweb.ffmpeg.path:/home/nourose/tools/ffmpeg}") String ffmpegPath,
                              @Value("${musicweb.radio.enabled:true}") boolean enabled) {
        this.player = player;
        this.library = library;
        this.cache = cache;
        this.ffmpegBinary = resolveFfmpeg(ffmpegPath);
        this.enabled = enabled;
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
        RadioPlan plan = player.radioPlan();
        if (plan == null || plan.segments().isEmpty()) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Nothing is playing on the radio stream.");
            return;
        }

        List<Path> files = new ArrayList<>();
        for (RadioPlan.Segment segment : plan.segments()) {
            Track track = segment.track();
            try {
                files.add(library.localPath(track));
            } catch (RuntimeException e) {
                LOG.warn("Radio stream cannot read track {} ('{}'): {}", track.id(), track.title(), e.getMessage());
                if (files.isEmpty()) {
                    response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Radio audio is not available.");
                    return;
                }
                break; // stream what we have; the client rejoins at the next track
            }
            if (!track.isLocal()) {
                cache.touch(track.id());
            }
        }

        List<String> command = buildCommand(ffmpegBinary, plan, files);
        Process process;
        try {
            process = new ProcessBuilder(command).start();
        } catch (IOException e) {
            LOG.warn("Could not start radio ffmpeg ({}): {}", ffmpegBinary, e.toString());
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Could not start radio encoder.");
            return;
        }
        activeProcesses.add(process);
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread stderrThread = drainStderr(process.getErrorStream(), stderr);
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int read = in.read(buffer);
            if (read < 0) {
                waitBriefly(process);
                LOG.warn("Radio stream produced no audio (exit={}): {}", exitCode(process), brief(stderr));
                if (!response.isCommitted()) {
                    response.sendError(HttpServletResponse.SC_BAD_GATEWAY, "Radio stream failed to start.");
                }
                return;
            }
            setHeaders(response);
            response.setStatus(HttpServletResponse.SC_OK);
            OutputStream out = response.getOutputStream();
            out.write(buffer, 0, read);
            out.flush();
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException e) {
            if (isClientAbort(e)) {
                LOG.debug("Radio listener disconnected: {}", e.toString());
            } else {
                LOG.warn("Radio stream write failed: {}", e.toString());
            }
        } finally {
            activeProcesses.remove(process);
            destroyTree(process, 300);
            try {
                stderrThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Builds the ffmpeg invocation for a radio plan. Visible for tests; the
     * files list must match {@code plan.segments()} in order (possibly shorter
     * if a later file was missing).
     */
    static List<String> buildCommand(String ffmpegBinary, RadioPlan plan, List<Path> files) {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("Radio plan has no playable files");
        }
        List<String> command = new ArrayList<>(List.of(
                ffmpegBinary, "-hide_banner", "-loglevel", "error", "-nostdin"
        ));
        for (int i = 0; i < files.size(); i++) {
            RadioPlan.Segment segment = plan.segments().get(i);
            if (i == 0 && segment.startOffsetMillis() > 0) {
                command.add("-ss");
                command.add(seconds(segment.startOffsetMillis()));
            }
            command.add("-i");
            command.add(files.get(i).toString());
        }

        StringBuilder filter = new StringBuilder();
        for (int i = 0; i < files.size(); i++) {
            if (i > 0) {
                filter.append(';');
            }
            filter.append('[').append(i).append(":a]")
                    .append("aresample=").append(SAMPLE_RATE).append(',')
                    .append("aformat=sample_fmts=fltp:channel_layouts=stereo,")
                    .append("asetpts=PTS-STARTPTS[a").append(i).append(']');
        }
        String previous = "a0";
        for (int i = 1; i < files.size(); i++) {
            long fadeMillis = plan.segments().get(i - 1).fadeOutMillis();
            String nextLabel = "x" + i;
            filter.append(';').append('[').append(previous).append("][a").append(i).append(']');
            if (fadeMillis >= MIN_CROSSFADE_MILLIS) {
                filter.append("acrossfade=d=").append(seconds(fadeMillis)).append(":c1=tri:c2=tri");
            } else {
                filter.append("concat=n=2:v=0:a=1");
            }
            filter.append('[').append(nextLabel).append(']');
            previous = nextLabel;
        }

        command.add("-filter_complex");
        command.add(filter.toString());
        command.add("-map");
        command.add("[" + previous + "]");
        command.add("-vn");
        command.add("-c:a");
        command.add("libmp3lame");
        command.add("-b:a");
        command.add(BITRATE_KBPS + "k");
        command.add("-ar");
        command.add(String.valueOf(SAMPLE_RATE));
        command.add("-ac");
        command.add("2");
        command.add("-f");
        command.add("mp3");
        command.add("pipe:1");
        return command;
    }

    private static String seconds(long millis) {
        return String.format(Locale.ROOT, "%.3f", millis / 1000.0);
    }

    private static Thread drainStderr(InputStream in, ByteArrayOutputStream sink) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream input = in) {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    synchronized (sink) {
                        // Keep only the tail so a chatty failure cannot grow memory.
                        if (sink.size() + read > 8192) {
                            byte[] existing = sink.toByteArray();
                            int keep = Math.max(0, 4096 - read);
                            sink.reset();
                            sink.write(existing, Math.max(0, existing.length - keep),
                                    Math.min(existing.length, keep));
                        }
                        sink.write(buffer, 0, read);
                    }
                }
            } catch (IOException ignored) {
                // Process output is best-effort.
            }
        }, "music-radio-stderr");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String brief(ByteArrayOutputStream stderr) {
        String text;
        synchronized (stderr) {
            text = stderr.toString(StandardCharsets.UTF_8).trim();
        }
        return text.length() > 400 ? text.substring(text.length() - 400) : text;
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

    private static void waitBriefly(Process process) {
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String exitCode(Process process) {
        try {
            return String.valueOf(process.exitValue());
        } catch (IllegalThreadStateException stillRunning) {
            return "?";
        }
    }

    private static void destroyTree(Process process, long graceMillis) {
        if (process == null) return;
        try {
            process.descendants().forEach(ph -> {
                try { ph.destroyForcibly(); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        try { process.destroy(); } catch (Exception ignored) {}
        try {
            if (!process.waitFor(graceMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(graceMillis, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { process.destroyForcibly(); } catch (Exception ignored) {}
        } catch (Exception ignored) {
            try { process.destroyForcibly(); } catch (Exception ignored2) {}
        }
    }

    @PreDestroy
    public void shutdown() {
        for (Process process : activeProcesses) {
            destroyTree(process, 200);
        }
        activeProcesses.clear();
    }
}
