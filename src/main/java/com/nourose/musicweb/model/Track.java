package com.nourose.musicweb.model;

import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One song. A YouTube playlist entry and its downloaded local copy are the
 * SAME Track: location is the YouTube URL, cachedFileName is the local file.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Track(
        String id,
        String title,
        String artist,
        String sourceType,
        String location,
        String contentType,
        Long durationMillis,
        int playCount,
        String cachedFileName,
        String cacheStatus,
        String artworkUrl
) {

    public static Track local(String id, String title, String fileName, String contentType) {
        return new Track(id, title, "Local", "LOCAL", fileName, contentType, null, 0, fileName, "READY", null);
    }

    public static Track remote(String id, String title, String artist, String sourceType,
                               String url, String contentType, String artworkUrl) {
        return new Track(id, title, artist, sourceType, url, contentType, null, 0, null, "NONE", artworkUrl);
    }

    public boolean isLocal() {
        return "LOCAL".equalsIgnoreCase(sourceType);
    }

    public boolean hasCachedFile() {
        return cachedFileName != null && !cachedFileName.isBlank();
    }

    /** The file Brave should play, if we have one. */
    public String playbackFileName() {
        if (hasCachedFile()) {
            return cachedFileName;
        }
        return isLocal() ? location : null;
    }

    public boolean isCacheable() {
        return !isLocal();
    }

    public Track played() {
        return new Track(id, title, artist, sourceType, location, contentType,
                durationMillis, playCount + 1, cachedFileName, cacheStatus, artworkUrl);
    }

    public Track withDuration(Long millis) {
        return new Track(id, title, artist, sourceType, location, contentType,
                millis, playCount, cachedFileName, cacheStatus, artworkUrl);
    }

    public Track withCacheStatus(String status) {
        return new Track(id, title, artist, sourceType, location, contentType,
                durationMillis, playCount, cachedFileName, status, artworkUrl);
    }

    public Track withCachedFile(String fileName) {
        return new Track(id, title, artist, sourceType, location, "audio/mpeg",
                durationMillis, playCount, fileName, "READY", artworkUrl);
    }

    public Track withContentType(String contentType) {
        return new Track(id, title, artist, sourceType, location, contentType,
                durationMillis, playCount, cachedFileName, cacheStatus, artworkUrl);
    }

    public Track withoutCache() {
        return new Track(id, title, artist, sourceType, location, contentType,
                durationMillis, playCount, null, "NONE", artworkUrl);
    }

    public Track withArtwork(String url) {
        return new Track(id, title, artist, sourceType, location, contentType,
                durationMillis, playCount, cachedFileName, cacheStatus, url);
    }

    /** Revert a matched entry back to a plain local upload. */
    public Track asLocal() {
        if (!hasCachedFile()) {
            return this;
        }
        return new Track(id, title, "Local", "LOCAL", cachedFileName, contentType,
                durationMillis, playCount, cachedFileName, "READY", null);
    }

    /** Attach a YouTube/SoundCloud identity to an existing local or cached file. */
    public Track withRemoteSource(String remoteSourceType, String url, String remoteTitle,
                                  String remoteArtist, Long remoteDuration, String remoteArtwork) {
        Long duration = durationMillis != null ? durationMillis : remoteDuration;
        String status;
        if (!hasCachedFile()) {
            status = "NONE";
        } else if (isLocal() || "LINKED".equalsIgnoreCase(cacheStatus)) {
            status = "LINKED";
        } else {
            status = "READY";
        }
        String art = artworkUrl != null && !artworkUrl.isBlank() ? artworkUrl : remoteArtwork;
        return new Track(id,
                title == null || title.isBlank() ? remoteTitle : title,
                artist == null || artist.equalsIgnoreCase("Local") ? remoteArtist : artist,
                remoteSourceType,
                url,
                contentType,
                duration,
                playCount,
                cachedFileName,
                status,
                art);
    }

    /**
     * Used to auto-link a YouTube playlist entry to a local file. Tokens are
     * unique and sorted so "Artist - Song" and "Song - Artist" still match.
     *
     * <p>Keep numbers/version markers (live/remix/cover/acoustic) to avoid
     * collapsing distinct recordings; strip common upload-noise words only.
     */
    public String fingerprint() {
        String base = ((artist == null ? "" : artist + " ") + (title == null ? "" : title))
                .toLowerCase(Locale.ROOT);
        base = base.replaceAll("\\([^)]*\\)", " ")
                .replaceAll("\\[[^]]*\\]", " ")
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .replaceAll("\\b(official|video|audio|lyrics|lyric|hd|hq|mv|full|song|music|visualizer|local|documentary|interview|feat|ft|topic)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (base.isBlank()) {
            return "";
        }
        return String.join(" ", new TreeSet<>(List.of(base.split(" "))));
    }
}
