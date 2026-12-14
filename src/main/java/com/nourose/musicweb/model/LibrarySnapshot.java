package com.nourose.musicweb.model;

import java.util.List;

public record LibrarySnapshot(List<Track> tracks, List<Playlist> playlists) {
}
