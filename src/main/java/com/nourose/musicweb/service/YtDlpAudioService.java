package com.nourose.musicweb.service;

import com.nourose.musicweb.model.Track;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Gets real audio bytes with yt-dlp: stream to Brave, or download to cache. */
@Service
public class YtDlpAudioService {

    private static final Pattern PROGRESS_PATTERN =
            Pattern.compile("\\[download]\\s+(\\d+(?:\\.\\d+)?)%");

    private final String ytDlpPath;
    private final String ffmpegPath;

    public YtDlpAudioService(
            @Value("${musicweb.ytdlp.path:yt-dlp}") String ytDlpPath,
            @Value("${musicweb.ffmpeg.path:/home/nourose/tools/ffmpeg}") String ffmpegPath) {
        this.ytDlpPath = ytDlpPath;
        this.ffmpegPath = ffmpegPath;
    }

    /** Live stream. Closing the returned stream kills the yt-dlp process. */
    public InputStream openStream(Track track) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                ytDlpPath,
                "-f", "bestaudio[ext=m4a]/bestaudio/best",
                "--no-playlist",
                "--no-warnings",
                "-o", "-",
                "--",
                track.location()
        ));
        Process process = new ProcessBuilder(command).start();
        drainAsync(process.getErrorStream());
        return new ProcessStream(process, process.getInputStream());
    }

    /** Downloads and converts to one stable mp3 file at {@code output}. */
    public void downloadTo(Track track, Path output) throws IOException {
        downloadTo(track, output, null);
    }

    /**
     * Downloads and converts to mp3. {@code progress} receives 0..100 download
     * percentages parsed from yt-dlp's stdout when non-null.
     */
    public void downloadTo(Track track, Path output, IntConsumer progress) throws IOException {
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path mp3 = Path.of(output.toAbsolutePath() + ".mp3");
        Files.deleteIfExists(mp3);

        List<String> command = new ArrayList<>(List.of(
                ytDlpPath,
                "-x",
                "--audio-format", "mp3",
                "--audio-quality", "192K",
                "--no-playlist",
                "--no-warnings",
                "--newline",
                "--force-overwrites",
                "--ffmpeg-location", ffmpegPath,
                "--postprocessor-args", "ffmpeg:-af loudnorm=I=-14:TP=-1.5:LRA=11 -ar 44100",
                "-o", mp3.toString(),
                "--",
                track.location()
        ));

        Process process = new ProcessBuilder(command).start();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread stderrThread = drainAsync(process.getErrorStream(), stderr);
        Thread stdoutThread = drainProgress(process.getInputStream(), progress);
        try {
            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("yt-dlp timed out after 10 minutes.");
            }
            stderrThread.join(2000);
            stdoutThread.join(2000);
            int exit = process.exitValue();
            String error = stderr.toString(StandardCharsets.UTF_8);
            if (exit != 0) {
                throw new IOException("yt-dlp failed (" + exit + "): " + brief(error));
            }
            if (!Files.exists(mp3)) {
                throw new IOException("yt-dlp produced no file. " + brief(error));
            }
            Files.move(mp3, output, StandardCopyOption.REPLACE_EXISTING);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyTree(process);
            throw new IOException("Download interrupted.", e);
        } finally {
            destroyTree(process);
            try { Files.deleteIfExists(mp3); } catch (IOException ignored) {}
            // yt-dlp may leave partial/intermediate files next to target.
            try {
                Path parentDir = mp3.getParent();
                String base = mp3.getFileName().toString();
                if (parentDir != null && Files.isDirectory(parentDir)) {
                    try (var stream = Files.list(parentDir)) {
                        stream.filter(p -> {
                            String n = p.getFileName().toString();
                            return n.startsWith(base) && !n.equals(output.getFileName().toString());
                        }).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
                    }
                }
            } catch (IOException ignored) {}
        }
    }

    /** Reads stdout line by line (yt-dlp --newline) and reports download percentages. */
    private static Thread drainProgress(InputStream in, IntConsumer progress) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (progress == null) continue;
                    Matcher matcher = PROGRESS_PATTERN.matcher(line);
                    if (matcher.find()) {
                        try {
                            double pct = Double.parseDouble(matcher.group(1));
                            progress.accept((int) Math.max(0, Math.min(100, Math.round(pct))));
                        } catch (NumberFormatException ignored) {
                            // Ignore a malformed progress line.
                        }
                    }
                }
            } catch (IOException ignored) {
                // Process output is best-effort.
            }
        }, "yt-dlp-progress");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static Thread drainAsync(InputStream in) {
        return drainAsync(in, OutputStream.nullOutputStream());
    }

    private static Thread drainAsync(InputStream in, OutputStream out) {
        Thread thread = new Thread(() -> {
            try (InputStream input = in; OutputStream output = out) {
                input.transferTo(output);
            } catch (IOException ignored) {
                // Process output is best-effort; do not fail the caller from the drain thread.
            }
        }, "yt-dlp-drain");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String brief(String text) {
        String clean = text == null ? "" : text.trim();
        return clean.length() > 400 ? clean.substring(clean.length() - 400) : clean;
    }

    private static void destroyTree(Process process) {
        destroyTree(process, 2000);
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

    private static final class ProcessStream extends FilterInputStream {
        private final Process process;

        private ProcessStream(Process process, InputStream in) {
            super(in);
            this.process = process;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                // Streams are closed on the servlet thread whenever a live listener
                // seeks/skips (and on client disconnects); do not stall it for seconds.
                destroyTree(process, 300);
            }
        }
    }
}
