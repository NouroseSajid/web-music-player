package com.nourose.musicweb.model;

/**
 * What the single broadcast encoder should play at a given server time.
 *
 * <p>{@code offsetMillis} is the position inside {@code track} that is audible
 * at that server time on the shared broadcast timeline.
 */
public record BroadcastPoint(Track track, long offsetMillis) {
}
