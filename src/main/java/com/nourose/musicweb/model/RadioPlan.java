package com.nourose.musicweb.model;

import java.util.List;

/**
 * Snapshot of what the continuous radio stream should play, built at the
 * moment a listener connects.
 *
 * <p>Each segment is a ready (local/cached) track. {@code startOffsetMillis}
 * is only non-zero on the first segment (joining mid-song, or already inside
 * the crossfade into the next track). {@code fadeOutMillis} is how long the
 * crossfade into the following segment lasts; the last segment always has 0.
 */
public record RadioPlan(List<Segment> segments) {

    public record Segment(Track track, long startOffsetMillis, long fadeOutMillis) {
    }
}
