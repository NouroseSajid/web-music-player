package com.nourose.musicweb.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Reads audio duration with ffprobe. Local uploads and freshly cached files
 * need a duration before the continuous radio stream can mix them and the
 * server clock can advance through them.
 */
@Service
public class MediaProbeService {

    private static final Logger LOG = LoggerFactory.getLogger(MediaProbeService.class);
    private static final long MAX_DURATION_MILLIS = 24L * 60 * 60 * 1000;

    private final String ffprobeBinary;
    private final long timeoutMillis;

    @Autowired
    public MediaProbeService(@Value("${musicweb.ffprobe.path:}") String ffprobePath,
                             @Value("${musicweb.ffmpeg.path:/home/nourose/tools/ffmpeg}") String ffmpegPath,
                             @Value("${musicweb.probe.timeout-seconds:5}") long timeoutSeconds) {
        this(resolveFfprobe(ffprobePath, ffmpegPath), Math.max(1, timeoutSeconds) * 1000L);
    }

    MediaProbeService(String ffprobeBinary, long timeoutMillis) {
        this.ffprobeBinary = ffprobeBinary;
        this.timeoutMillis = Math.max(100, timeoutMillis);
    }

    static String resolveFfprobe(String ffprobePath, String ffmpegPath) {
        if (ffprobePath != null && !ffprobePath.isBlank()) {
            return resolveTool(ffprobePath.trim(), "ffprobe");
        }
        String ffmpeg = RadioStreamService.resolveFfmpeg(ffmpegPath);
        Path ffmpegFile = Path.of(ffmpeg).getFileName();
        if (ffmpegFile != null && !ffmpeg.contains("/") && !ffmpeg.contains("\\")) {
            return "ffprobe";
        }
        try {
            Path sibling = Path.of(ffmpeg).resolveSibling("ffprobe");
            if (sibling != null) {
                return sibling.toString();
            }
        } catch (RuntimeException ignored) {
            // Fall through to PATH lookup.
        }
        return "ffprobe";
    }

    private static String resolveTool(String configured, String name) {
        Path path = Path.of(configured);
        if (Files.isDirectory(path)) {
            Path inBin = path.resolve("bin").resolve(name);
            if (Files.isExecutable(inBin)) {
                return inBin.toString();
            }
            Path direct = path.resolve(name);
            if (Files.isExecutable(direct)) {
                return direct.toString();
            }
        }
        return configured;
    }

    /** Returns duration in milliseconds, or null when the file cannot be probed. */
    public Long probeDurationMillis(Path file) {
        if (file == null) {
            return null;
        }
        Process process = null;
        try {
            process = new ProcessBuilder(
                    ffprobeBinary,
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    file.toString())
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                LOG.debug("ffprobe timed out for {}", file.getFileName());
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                return null;
            }
            String first = output.lines().findFirst().orElse("").trim();
            double seconds = Double.parseDouble(first);
            long millis = Math.round(seconds * 1000.0);
            if (!Double.isFinite(seconds) || millis <= 0 || millis > MAX_DURATION_MILLIS) {
                return null;
            }
            return millis;
        } catch (IOException | RuntimeException e) {
            LOG.debug("Could not probe duration for {}: {}", file.getFileName(), e.toString());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** Visible for tests. */
    String ffprobeBinary() {
        return ffprobeBinary;
    }
}
