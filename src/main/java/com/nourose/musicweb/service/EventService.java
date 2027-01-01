package com.nourose.musicweb.service;

import com.nourose.musicweb.model.ControlState;
import com.nourose.musicweb.model.PlayerState;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Server-Sent Events: pushes player + control changes to every open tab. */
@Service
public class EventService {

    private static final Logger LOG = LoggerFactory.getLogger(EventService.class);
    private static final int MAX_PENDING_PER_CLIENT = 8;

    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Map<SseEmitter, String> clients = new ConcurrentHashMap<>();
    private final Map<SseEmitter, Runnable> closeCallbacks = new ConcurrentHashMap<>();
    private final Map<SseEmitter, ClientOutbox> outboxes = new ConcurrentHashMap<>();
    private final ExecutorService sender = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "music-sse-send");
        t.setDaemon(true);
        return t;
    });

    private static final class OutMsg {
        final String name;
        final Object data;
        final boolean comment;
        OutMsg(String name, Object data, boolean comment) {
            this.name = name;
            this.data = data;
            this.comment = comment;
        }
    }

    private static final class ClientOutbox {
        final Deque<OutMsg> queue = new ArrayDeque<>();
        final AtomicBoolean draining = new AtomicBoolean(false);
        final AtomicReference<OutMsg> latestPosition = new AtomicReference<>();
    }

    public SseEmitter subscribe(PlayerState initialState, String clientId, Runnable onClose) {
        SseEmitter emitter = new SseEmitter(0L);
        outboxes.put(emitter, new ClientOutbox());
        if (onClose != null) {
            closeCallbacks.put(emitter, onClose);
        }

        Runnable cleanup = () -> drop(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());

        // Queue the initial snapshot before the emitter becomes visible to
        // publishers, so a broadcast can never overtake it and arrive before
        // the older initial state on the client.
        enqueue(emitter, new OutMsg("state", initialState, false), false);
        if (!outboxes.containsKey(emitter)) {
            return emitter; // dropped immediately (e.g. sender rejected during shutdown)
        }
        emitters.add(emitter);
        if (clientId != null) {
            clients.put(emitter, clientId);
        }
        return emitter;
    }

    public void publish(PlayerState state) {
        for (SseEmitter emitter : emitters) {
            enqueue(emitter, new OutMsg("state", state, false), false);
        }
    }

    /**
     * Lightweight position sync (no queue payload). Latest-wins/coalesced.
     * Carries the authoritative timeline anchors (same field names as the
     * full state snapshot) so clients can extrapolate position and spot a
     * scheduled skip without waiting for the next full state event.
     */
    public void publishPosition(PlayerState state) {
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("currentId", state.current() == null ? "" : state.current().id());
        payload.put("playToken", state.playToken() == null ? "" : state.playToken());
        payload.put("playing", state.playing());
        payload.put("buffering", state.buffering());
        payload.put("seekable", state.seekable());
        payload.put("radioReady", state.radioReady());
        payload.put("positionMillis", state.positionMillis());
        payload.put("durationMillis", state.durationMillis());
        payload.put("updatedAt", state.updatedAt());
        payload.put("serverNow", state.updatedAt());
        payload.put("timelineSeq", state.timelineSeq());
        payload.put("seq", state.timelineSeq());
        payload.put("trackStartAtServerMs", state.trackStartAtServerMs());
        payload.put("switchAtServerMs", state.switchAtServerMs());
        payload.put("switchToTrackId", state.switchToTrackId());
        payload.put("streamCutSeq", state.streamCutSeq());
        OutMsg msg = new OutMsg("position", payload, false);
        for (SseEmitter emitter : emitters) {
            enqueue(emitter, msg, true);
        }
    }

    /** Each client receives its own role; no client ids are broadcast. */
    public void publishControl(Function<String, ControlState> forClient) {
        for (SseEmitter emitter : emitters) {
            String clientId = clients.get(emitter);
            if (clientId == null) {
                continue;
            }
            try {
                ControlState payload = forClient.apply(clientId);
                enqueue(emitter, new OutMsg("control", payload, false), false);
            } catch (Exception e) {
                drop(emitter);
            }
        }
    }

    /** Used to pause the playback clock when nobody has a tab open. */
    public int connectedCount() {
        return emitters.size();
    }

    /** Keeps tunnels/proxies from closing an otherwise idle SSE connection. */
    @Scheduled(fixedDelay = 15000)
    public void heartbeat() {
        for (SseEmitter emitter : emitters) {
            enqueue(emitter, new OutMsg(null, null, true), false);
        }
    }

    private void enqueue(SseEmitter emitter, OutMsg msg, boolean coalesceLatestPosition) {
        ClientOutbox outbox = outboxes.get(emitter);
        if (outbox == null) return;

        synchronized (outbox) {
            if (coalesceLatestPosition) {
                outbox.latestPosition.set(msg);
            } else {
                if (outbox.queue.size() >= MAX_PENDING_PER_CLIENT) {
                    LOG.warn("Dropping slow SSE client ({} pending state/control msgs).", outbox.queue.size());
                    // Drop outside lock.
                    outbox.queue.clear();
                    outbox.latestPosition.set(null);
                    drop(emitter);
                    return;
                }
                outbox.queue.addLast(msg);
            }
        }
        scheduleDrain(emitter, outbox);
    }

    private void scheduleDrain(SseEmitter emitter, ClientOutbox outbox) {
        if (!outbox.draining.compareAndSet(false, true)) {
            return;
        }
        try {
            sender.submit(() -> drain(emitter, outbox));
        } catch (RejectedExecutionException e) {
            outbox.draining.set(false);
            drop(emitter);
        }
    }

    private void drain(SseEmitter emitter, ClientOutbox outbox) {
        try {
            while (true) {
                OutMsg next;
                OutMsg position = null;
                synchronized (outbox) {
                    next = outbox.queue.pollFirst();
                    if (next == null) {
                        position = outbox.latestPosition.getAndSet(null);
                    }
                    if (next == null && position == null) {
                        outbox.draining.set(false);
                        // Re-check for race where item arrived before draining=false was visible.
                        boolean hasMore;
                        synchronized (outbox) {
                            hasMore = !outbox.queue.isEmpty() || outbox.latestPosition.get() != null;
                            if (hasMore && outbox.draining.compareAndSet(false, true)) {
                                // continue loop
                            } else {
                                return;
                            }
                        }
                        continue;
                    }
                }
                OutMsg toSend = next != null ? next : position;
                try {
                    if (toSend.comment) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    } else {
                        emitter.send(SseEmitter.event().name(toSend.name).data(toSend.data));
                    }
                } catch (Exception e) {
                    drop(emitter);
                    return;
                }
            }
        } finally {
            outbox.draining.set(false);
        }
    }

    /**
     * Remove an emitter and run its disconnect callback once. A client can have
     * more than one emitter during an EventSource reconnect, so the callback
     * only runs when no other emitter for the same client remains.
     */
    private void drop(SseEmitter emitter) {
        if (!emitters.remove(emitter) && !clients.containsKey(emitter) && !closeCallbacks.containsKey(emitter)) {
            outboxes.remove(emitter);
            return;
        }
        emitters.remove(emitter);
        outboxes.remove(emitter);
        String clientId = clients.remove(emitter);
        Runnable callback = closeCallbacks.remove(emitter);
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // Already completed/failed.
        }
        if (callback == null) {
            return;
        }
        if (clientId != null && clients.containsValue(clientId)) {
            return; // the same client already reconnected on another emitter
        }
        try {
            callback.run();
        } catch (RuntimeException ignored) {
            // A failing callback must not break the other clients.
        }
    }

    @PreDestroy
    public void shutdown() {
        sender.shutdownNow();
    }
}
