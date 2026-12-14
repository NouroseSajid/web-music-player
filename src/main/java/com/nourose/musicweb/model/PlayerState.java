package com.nourose.musicweb.model;

import java.util.List;

/**
 * Snapshot sent to the browser and over Server-Sent Events.
 *
 * <p>{@code positionMillis} is the server's position at {@code updatedAt}. Clients
 * add their own elapsed time to that value so every listener follows the same
 * clock instead of drifting independently.
 */
public record PlayerState(Track current,
                          boolean playing,
                          String playToken,
                          List<QueueEntry> queue,
                          long positionMillis,
                          long durationMillis,
                          long updatedAt,
                          boolean buffering,
                          boolean seekable) {

    public static PlayerState idle() {
        return new PlayerState(null, false, null, List.of(), 0, 0, System.currentTimeMillis(), false, false);
    }
}
