package com.nourose.musicweb.model;

/** Where a track is inserted, mirroring the old bot commands. */
public enum InsertMode {
    /** End of the normal queue, like /play. */
    NORMAL,
    /** Immediately after the current track, like /playnext. */
    NEXT,
    /** After other inserted tracks but before the normal queue, like /after. */
    AFTER
}
