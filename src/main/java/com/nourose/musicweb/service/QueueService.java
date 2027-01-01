package com.nourose.musicweb.service;

import com.nourose.musicweb.model.InsertMode;
import com.nourose.musicweb.model.QueueEntry;
import com.nourose.musicweb.model.Track;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

/**
 * Same two-queue idea as the old bot, but no Discord guild needed because this
 * web app has one listener: you.
 */
public final class QueueService {

    private final LinkedList<QueueEntry> priority = new LinkedList<>();
    private final LinkedList<QueueEntry> normal = new LinkedList<>();
    private QueueEntry current;

    public synchronized void enqueue(Track track, InsertMode mode) {
        QueueEntry entry = new QueueEntry(UUID.randomUUID().toString(), track);
        switch (mode) {
            case NEXT -> priority.addFirst(entry);
            case AFTER -> priority.addLast(entry);
            case NORMAL -> normal.addLast(entry);
        }
    }

    public synchronized void enqueueAll(Collection<Track> tracks, InsertMode mode) {
        List<Track> list = new ArrayList<>(tracks);
        if (mode == InsertMode.NEXT) {
            for (int i = list.size() - 1; i >= 0; i--) {
                enqueue(list.get(i), mode);
            }
        } else {
            for (Track track : list) {
                enqueue(track, mode);
            }
        }
    }

    public synchronized QueueEntry next() {
        QueueEntry entry = priority.poll();
        if (entry == null) {
            entry = normal.poll();
        }
        current = entry;
        return entry;
    }

    /** The entry {@link #next()} would return, without consuming it. */
    public synchronized QueueEntry peekNext() {
        return priority.isEmpty() ? normal.peek() : priority.peek();
    }

    /** Removes a specific entry from either tier and marks it as the current one. */
    public synchronized QueueEntry take(String entryId) {
        if (entryId == null) {
            return null;
        }
        QueueEntry found = null;
        for (QueueEntry entry : priority) {
            if (entry.entryId().equals(entryId)) {
                found = entry;
                break;
            }
        }
        if (found != null) {
            priority.remove(found);
        } else {
            for (QueueEntry entry : normal) {
                if (entry.entryId().equals(entryId)) {
                    found = entry;
                    break;
                }
            }
            if (found != null) {
                normal.remove(found);
            }
        }
        if (found != null) {
            current = found;
        }
        return found;
    }

    public synchronized QueueEntry current() {
        return current;
    }

    public synchronized boolean hasNext() {
        return !priority.isEmpty() || !normal.isEmpty();
    }

    public synchronized List<Track> peek(int count) {
        if (count <= 0) return List.of();
        List<Track> result = new ArrayList<>(Math.min(count, priority.size() + normal.size()));
        for (QueueEntry entry : priority) {
            result.add(entry.track());
            if (result.size() >= count) return List.copyOf(result);
        }
        for (QueueEntry entry : normal) {
            result.add(entry.track());
            if (result.size() >= count) return List.copyOf(result);
        }
        return List.copyOf(result);
    }

    public synchronized int size() {
        return priority.size() + normal.size();
    }

    public synchronized List<QueueEntry> snapshot() {
        List<QueueEntry> result = new ArrayList<>(priority);
        result.addAll(normal);
        return List.copyOf(result);
    }

    public synchronized boolean remove(String entryId) {
        boolean removed = priority.removeIf(entry -> entry.entryId().equals(entryId));
        return normal.removeIf(entry -> entry.entryId().equals(entryId)) || removed;
    }

    public synchronized void clear() {
        priority.clear();
        normal.clear();
        current = null;
    }

    /** Moves an entry by visible queue index (0-based across priority+normal). */
    public synchronized boolean move(int from, int to) {
        List<QueueEntry> all = new ArrayList<>(snapshot());
        if (from < 0 || from >= all.size() || to < 0 || to >= all.size() || from == to) return false;
        int pCount = priority.size();
        QueueEntry moved = all.remove(from);
        all.add(to, moved);
        // Keep the priority/normal split size stable; items crossing the boundary
        // just change tier, which matches how the queue is presented to users.
        pCount = Math.max(0, Math.min(pCount, all.size()));
        priority.clear();
        normal.clear();
        for (int i = 0; i < all.size(); i++) {
            (i < pCount ? priority : normal).add(all.get(i));
        }
        return true;
    }
}
