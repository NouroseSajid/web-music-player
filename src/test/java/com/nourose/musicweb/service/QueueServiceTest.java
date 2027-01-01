package com.nourose.musicweb.service;

import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.QueueEntry;
import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueueServiceTest {

    private static Track track(String id) {
        return Track.remote(id, "Title " + id, "Artist", "YOUTUBE", "https://youtu.be/" + id, "audio/mp4", null);
    }

    private static List<String> ids(List<Track> tracks) {
        return tracks.stream().map(Track::id).toList();
    }

    @Test
    void priorityTrackPlaysBeforeNormalTracks() {
        QueueService queue = new QueueService();
        queue.enqueue(track("normal"), InsertMode.NORMAL);
        queue.enqueue(track("next"), InsertMode.NEXT);
        queue.enqueue(track("after"), InsertMode.AFTER);

        assertEquals("next", queue.next().track().id());
        assertEquals("after", queue.next().track().id());
        assertEquals("normal", queue.next().track().id());
        assertNull(queue.next());
        assertFalse(queue.hasNext());
    }

    @Test
    void enqueueAllNextPreservesPlaylistOrder() {
        QueueService queue = new QueueService();
        queue.enqueue(track("existing"), InsertMode.NORMAL);
        queue.enqueueAll(List.of(track("a"), track("b"), track("c")), InsertMode.NEXT);

        assertEquals(List.of("a", "b", "c"), ids(queue.peek(3)));
        assertEquals(List.of("a", "b", "c", "existing"), ids(queue.peek(10)));
    }

    @Test
    void peekIsCappedAndDoesNotConsume() {
        QueueService queue = new QueueService();
        for (String id : List.of("a", "b", "c", "d")) {
            queue.enqueue(track(id), InsertMode.NORMAL);
        }
        assertEquals(List.of("a", "b"), ids(queue.peek(2)));
        assertEquals(4, queue.size());
        assertEquals(List.of(), queue.peek(0));
    }

    @Test
    void moveKeepsTierBoundaryAndOrder() {
        QueueService queue = new QueueService();
        queue.enqueue(track("next"), InsertMode.NEXT);
        queue.enqueue(track("a"), InsertMode.NORMAL);
        queue.enqueue(track("b"), InsertMode.NORMAL);

        assertTrue(queue.move(2, 0));

        assertEquals(List.of("b", "next", "a"), ids(queue.peek(3)));
        assertEquals(3, queue.snapshot().size());
    }

    @Test
    void moveRejectsOutOfRangeIndices() {
        QueueService queue = new QueueService();
        queue.enqueue(track("a"), InsertMode.NORMAL);
        assertFalse(queue.move(-1, 0));
        assertFalse(queue.move(0, 3));
        assertFalse(queue.move(0, 0));
        assertEquals(List.of("a"), ids(queue.peek(1)));
        assertEquals(1, queue.snapshot().size());
    }

    @Test
    void removeFindsEntriesInEitherTier() {
        QueueService queue = new QueueService();
        queue.enqueue(track("p"), InsertMode.NEXT);
        queue.enqueue(track("n"), InsertMode.NORMAL);
        List<QueueEntry> entries = queue.snapshot();

        assertTrue(queue.remove(entries.get(0).entryId()));
        assertTrue(queue.remove(entries.get(1).entryId()));
        assertFalse(queue.remove("missing"));
        assertEquals(0, queue.size());
    }

    @Test
    void peekNextMirrorsNextWithoutConsuming() {
        QueueService queue = new QueueService();
        assertNull(queue.peekNext());

        queue.enqueue(track("normal"), InsertMode.NORMAL);
        queue.enqueue(track("next"), InsertMode.NEXT);

        assertEquals("next", queue.peekNext().track().id());
        assertEquals("next", queue.peekNext().track().id());
        assertEquals(2, queue.size());
        assertEquals("next", queue.next().track().id());
        assertEquals("normal", queue.peekNext().track().id());
    }

    @Test
    void takeRemovesEntryByIdFromEitherTier() {
        QueueService queue = new QueueService();
        queue.enqueue(track("next"), InsertMode.NEXT);
        queue.enqueue(track("a"), InsertMode.NORMAL);
        queue.enqueue(track("b"), InsertMode.NORMAL);
        List<QueueEntry> entries = queue.snapshot();

        QueueEntry taken = queue.take(entries.get(2).entryId());
        assertEquals("b", taken.track().id());
        assertEquals(entries.get(2).entryId(), queue.current().entryId());
        assertEquals(List.of("next", "a"), ids(queue.peek(5)));

        assertNull(queue.take(null));
        assertNull(queue.take("missing"));
        assertEquals(entries.get(0).entryId(), queue.take(entries.get(0).entryId()).entryId());
        assertEquals(List.of("a"), ids(queue.peek(5)));
    }
}
