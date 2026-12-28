package com.nourose.musicweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nourose.musicweb.model.Track;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Uses Lavalink's REST loadtracks endpoint for search/metadata only. */
@Service
public class LavalinkSearchService {

    // Explicit timeouts so a wedged Lavalink cannot hold request threads forever.
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(20))
            .callTimeout(Duration.ofSeconds(25))
            .build();
    private final ObjectMapper mapper;
    private final String baseUri;
    private final String password;

    public LavalinkSearchService(
            ObjectMapper mapper,
            @Value("${musicweb.lavalink.uri:http://127.0.0.1:2333}") String uri,
            @Value("${musicweb.lavalink.password:youshallnotpass}") String password) {
        this.mapper = mapper;
        this.baseUri = uri.replaceAll("/+$", "");
        this.password = password;
    }

    public List<Track> load(String sourceType, String query) {
        return load(sourceType, query, Integer.MAX_VALUE);
    }

    /** Search results are capped so a broad query cannot flood the library. */
    public List<Track> load(String sourceType, String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }

        String source = sourceType == null ? "YOUTUBE" : sourceType.toUpperCase(Locale.ROOT);
        String normalizedSource = "SOUNDCLOUD".equals(source) ? "SOUNDCLOUD" : "YOUTUBE";
        String prefix = "SOUNDCLOUD".equals(normalizedSource) ? "scsearch:" : "ytsearch:";
        String identifier;
        if (query.regionMatches(true, 0, "http", 0, 4)) {
            if (!isAllowedRemoteUrl(query)) {
                throw new IllegalArgumentException("Only YouTube/SoundCloud URLs are supported.");
            }
            identifier = query;
        } else {
            identifier = prefix + query;
        }

        HttpUrl url = HttpUrl.parse(baseUri + "/v4/loadtracks")
                .newBuilder()
                .addQueryParameter("identifier", identifier)
                .build();
        Request request = new Request.Builder()
                .url(url)
                .header("Authorization", password)
                .build();

        try (Response response = http.newCall(request).execute()) {
            if (response.body() == null) {
                throw new IllegalStateException("Lavalink returned no body (" + response.code() + ")");
            }
            String body = response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("Search service unavailable (HTTP " + response.code() + ").");
            }
            JsonNode root = mapper.readTree(body);
            String loadType = root.path("loadType").asText("");
            JsonNode data = root.get("data");

            List<JsonNode> nodes = new ArrayList<>();
            switch (loadType) {
                case "track" -> {
                    if (data != null && !data.isNull()) nodes.add(data);
                }
                case "search", "playlist" -> {
                    if (data != null && data.has("tracks")) {
                        for (JsonNode track : data.path("tracks")) nodes.add(track);
                    } else if (data != null && data.isArray()) {
                        for (JsonNode track : data) nodes.add(track);
                    }
                }
                default -> {
                    return List.of();
                }
            }

            List<Track> tracks = new ArrayList<>();
            for (JsonNode node : nodes) {
                if (tracks.size() >= limit) {
                    break;
                }
                tracks.add(toTrack(node, normalizedSource));
            }
            return List.copyOf(tracks);
        } catch (IOException e) {
            throw new IllegalStateException("Could not reach search service.", e);
        }
    }

    private static boolean isAllowedRemoteUrl(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("youtu.be")
                    || host.equals("youtube.com") || host.endsWith(".youtube.com")
                    || host.equals("music.youtube.com")
                    || host.equals("soundcloud.com") || host.endsWith(".soundcloud.com");
        } catch (Exception e) {
            return false;
        }
    }

    private Track toTrack(JsonNode node, String source) {
        JsonNode info = node.path("info");
        String title = info.path("title").asText("Untitled");
        String artist = info.path("author").asText("");
        String url = info.path("uri").asText(null);
        if (url == null || url.isBlank()) {
            url = info.path("identifier").asText("");
        }
        long length = info.path("length").asLong(0);
        String contentType = "SOUNDCLOUD".equals(source) ? "audio/mpeg" : "audio/mp4";
        String art = info.path("artworkUrl").asText(null);
        if (art == null || art.isBlank()) art = info.path("artwork").asText(null);
        Track track = Track.remote(UUID.randomUUID().toString(), title, artist, source, url, contentType, art);
        return length > 0 ? track.withDuration(length) : track;
    }
}
