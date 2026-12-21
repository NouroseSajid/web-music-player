package com.nourose.musicweb.model;

import java.util.ArrayList;
import java.util.List;

/** A named list of track ids, saved in the library JSON file. */
public final class Playlist {

    private String id;
    private String name;
    private List<String> trackIds = new ArrayList<>();

    public Playlist() {
    }

    public Playlist(String id, String name) {
        this.id = id;
        this.name = name;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public List<String> getTrackIds() {
        return trackIds;
    }

    public void setTrackIds(List<String> trackIds) {
        this.trackIds = trackIds == null ? new ArrayList<>() : new ArrayList<>(trackIds);
    }

    /** Defensive copy for snapshots/serialization. */
    public Playlist copy() {
        Playlist p = new Playlist(id, name);
        p.setTrackIds(trackIds);
        return p;
    }

    public void addTrack(String trackId) {
        if (!trackIds.contains(trackId)) {
            trackIds.add(trackId);
        }
    }

    public void removeTrack(String trackId) {
        trackIds.remove(trackId);
    }

    /** Moves the track at {@code from} to {@code to}, shifting the rest. */
    public void moveTrack(int from, int to) {
        if (from < 0 || from >= trackIds.size() || to < 0 || to >= trackIds.size() || from == to) {
            return;
        }
        String id = trackIds.remove(from);
        trackIds.add(to, id);
    }
}
