package com.nourose.musicweb.model;

import java.util.List;

/**
 * Snapshot sent to the browser and over Server-Sent Events.
 *
 * <p>{@code positionMillis} is the server's position at {@code updatedAt}.
 * Clients add their own elapsed time to that value so every listener follows the
 * same clock instead of drifting independently. While playing,
 * {@code trackStartAtServerMs} is the server time at which the current track's
 * position 0 was audible, so {@code position(now) = now - trackStartAtServerMs}.
 *
 * <p>{@code radioReady} says the current track has a local/cached file and a
 * known duration, so the continuous {@code /api/radio} stream can serve it.
 *
 * <p>{@code timelineSeq} is a monotonic counter bumped whenever the timeline is
 * redefined (play/pause/seek/stop, a scheduled skip, a natural advance). Queue
 * edits do not bump it. {@code switchAtServerMs} / {@code switchToTrackId}
 * describe a scheduled skip or play-now that will take over at that server
 * time; clients keep playing the old track until then and simply follow the
 * state broadcast when it promotes.
 *
 * <p>{@code streamCutSeq} is bumped only when the shared broadcast stream must
 * drop what it has buffered (pause/play/seek/stop, or an immediate fallback
 * switch). Natural advances and scheduled skips keep it constant, so clients
 * keep one uninterrupted {@code /api/radio} connection.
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
                          long timelineSeq,
                          long trackStartAtServerMs,
                          long switchAtServerMs,
                          String switchToTrackId,
                          long streamCutSeq) {

    public static PlayerState idle() {
        return new PlayerState(null, false, null, List.of(), 0, 0, System.currentTimeMillis(), false, false,
                false, 0, 0, 0, null, 0);
    }
}
