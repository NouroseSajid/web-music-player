package com.nourose.musicweb.model;

import java.util.List;

/**
 * Snapshot sent to the browser and over Server-Sent Events.
 *
 * <p>{@code positionMillis} is the server's position at {@code updatedAt}. Clients
 * add their own elapsed time to that value so every listener follows the same
 * clock instead of drifting independently.
 *
 * <p>{@code radioReady} says the current track has a local/cached file and a
 * known duration, so the continuous {@code /api/radio} stream can serve it.
 * {@code radioEpoch} changes whenever a manual action moves the live timeline
 * (play, pause, seek, skip, queue edit), telling radio clients to reconnect at
 * the new live position. Natural track changes keep the same epoch so the
 * stream plays straight through.
 */
public record PlayerState(Track current,
                          boolean playing,
                          String playToken,
                          List<QueueEntry> queue,
                          long positionMillis,
                          long durationMillis,
                          long updatedAt,
                          boolean buffering,
                          boolean seekable,
                          boolean radioReady,
                          long radioEpoch) {

    public static PlayerState idle() {
        return new PlayerState(null, false, null, List.of(), 0, 0, System.currentTimeMillis(), false, false,
                false, 0);
    }
}
