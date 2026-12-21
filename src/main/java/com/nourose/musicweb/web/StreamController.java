package com.nourose.musicweb.web;

import com.nourose.musicweb.model.Track;
import com.nourose.musicweb.service.AudioStreamService;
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

    public StreamController(LibraryService library, AudioStreamService audio, YtDlpAudioService ytDlp) {
        this.library = library;
        this.audio = audio;
        this.ytDlp = ytDlp;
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

        try (InputStream in = ytDlp.openStream(track)) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(playbackContentType(track));
            response.setHeader("X-Content-Type-Options", "nosniff");
            in.transferTo(response.getOutputStream());
        } catch (Exception e) {
            LOG.warn("Live stream fallback failed for track {} ({}): {}", track.id(), track.title(), e.toString());
            if (!response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_BAD_GATEWAY, "Remote source unavailable.");
            }
        }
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
