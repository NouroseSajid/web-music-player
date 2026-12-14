package com.nourose.musicweb.model;

/** A queue item with its own id so the same track can appear twice. */
public record QueueEntry(String entryId, Track track) {
}
