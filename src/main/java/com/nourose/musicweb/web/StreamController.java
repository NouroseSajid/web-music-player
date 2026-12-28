package com.nourose.musicweb.web;

import com.nourose.musicweb.model.Track;
import com.nourose.musicweb.service.AudioStreamService;
import com.nourose.musicweb.service.CacheService;
import com.nourose.musicweb.service.LibraryService;
import com.nourose.musicweb.service.YtDlpAudioService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

@Controller
public class StreamController {

    private static final Logger LOG = LoggerFactory.getLogger(StreamController.class);

    private final LibraryService library;
    private final AudioStreamService audio;
    private final YtDlpAudioService ytDlp;
    private final CacheService cache;

    public StreamController(LibraryService library, AudioStreamService audio, YtDlpAudioService ytDlp,
                            CacheService cache) {
        this.library = library;
        this.audio = audio;
        this.ytDlp = ytDlp;
        this.cache = cache;
    }

    @RequestMapping(value = "/api/stream/{trackId}", method = {org.springframework.web.bind.annotation.RequestMethod.GET,
            org.springframework.web.bind.annotation.RequestMethod.HEAD})
    public void stream(@PathVariable String trackId,
                       HttpServletRequest request,
                       HttpServletResponse response) throws IOException {
        Track track = library.requireTrack(trackId);

        if (track.hasCachedFile() || track.isLocal()) {
            try {
                Path file = library.localPath(track);
                if (!track.isLocal()) {
                    cache.touch(trackId);
                }
                audio.stream(playbackContentType(track), file, request, response);
                return;
            } catch (IllegalStateException missing) {
                if (track.isLocal()) {
                    response.sendError(HttpServletResponse.SC_NOT_FOUND, "Local file is missing.");
                    return;
                }
                library.markCacheFailed(trackId);
                track = library.requireTrack(trackId);
                // Fall through to YouTube/SoundCloud with corrected state.
            }
        }

        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            // Do not spawn yt-dlp just to probe a live fallback; the stream has no length.
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(playbackContentType(track));
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-store");
            return;
        }

        try (InputStream in = ytDlp.openStream(track)) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(playbackContentType(track));
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-store");
            in.transferTo(response.getOutputStream());
        } catch (Exception e) {
            if (isClientAbort(e)) {
                // Normal when a listener seeks/skips/pauses a live stream.
                LOG.debug("Live stream client disconnected for track {}: {}", track.id(), e.toString());
                return;
            }
            LOG.warn("Live stream fallback failed for track {} ({}): {}", track.id(), track.title(), e.toString());
            if (!response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_BAD_GATEWAY, "Remote source unavailable.");
            }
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

    /** Cached downloads are mp3; live YouTube is m4a; uploads keep their own type. */
    private static String playbackContentType(Track track) {
        if (track.isLocal()) {
            return track.contentType();
        }
        if (track.hasCachedFile()) {
            return "audio/mpeg";
        }
        return "SOUNDCLOUD".equalsIgnoreCase(track.sourceType()) ? "audio/mpeg" : "audio/mp4";
    }
}
