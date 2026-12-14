package com.nourose.musicweb.model;

/** Result shape used by the stage-2 YouTube/SoundCloud search. */
public record SearchResult(String sourceType, String title, String artist, String url, String durationLabel) {
}
