package com.nourose.musicweb.service;

import com.nourose.musicweb.model.ControlState;
import com.nourose.musicweb.model.PlayerState;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Server-Sent Events: pushes player + control changes to every open tab. */
@Service
public class EventService {

    private static final Logger LOG = LoggerFactory.getLogger(EventService.class);
    private static final int MAX_PENDING_PER_CLIENT = 4;

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Map<SseEmitter, String> clients = new ConcurrentHashMap<>();
    private final Map<SseEmitter, Runnable> closeCallbacks = new ConcurrentHashMap<>();
    private final Map<SseEmitter, AtomicInteger> pending = new ConcurrentHashMap<>();
    private final ExecutorService sender = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "music-sse-send");
        t.setDaemon(true);
        return t;
    });

    public SseEmitter subscribe(PlayerState initialState, String clientId, Runnable onClose) {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        pending.put(emitter, new AtomicInteger(0));
        if (clientId != null) {
            clients.put(emitter, clientId);
        }
        if (onClose != null) {
            closeCallbacks.put(emitter, onClose);
        }

        Runnable cleanup = () -> drop(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());

        try {
            emitter.send(SseEmitter.event().name("state").data(initialState));
        } catch (IOException e) {
            drop(emitter);
        }
        return emitter;
    }

    public void publish(PlayerState state) {
        for (SseEmitter emitter : emitters) {
            sendAsync(emitter, "state", state);
        }
    }

    /** Lightweight position sync (no queue payload). */
    public void publishPosition(PlayerState state) {
        java.util.Map<String, Object> payload = java.util.Map.of(
                "currentId", state.current() == null ? "" : state.current().id(),
                "playToken", state.playToken() == null ? "" : state.playToken(),
                "playing", state.playing(),
                "buffering", state.buffering(),
                "seekable", state.seekable(),
                "positionMillis", state.positionMillis(),
                "durationMillis", state.durationMillis(),
                "updatedAt", state.updatedAt()
        );
        for (SseEmitter emitter : emitters) {
            sendAsync(emitter, "position", payload);
        }
    }

    /** Each client receives its own role; no client ids are broadcast. */
    public void publishControl(Function<String, ControlState> forClient) {
        for (SseEmitter emitter : emitters) {
            String clientId = clients.get(emitter);
            if (clientId == null) {
                continue;
            }
            sendAsync(emitter, "control", forClient.apply(clientId));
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
            sendCommentAsync(emitter);
        }
    }

    private void sendAsync(SseEmitter emitter, String name, Object data) {
        AtomicInteger counter = pending.get(emitter);
        if (counter == null) {
            return;
        }
        int queued = counter.incrementAndGet();
        if (queued > MAX_PENDING_PER_CLIENT) {
            counter.decrementAndGet();
            LOG.warn("Dropping slow SSE client ({} pending).", queued);
            drop(emitter);
            return;
        }
        try {
            sender.submit(() -> {
                try {
                    emitter.send(SseEmitter.event().name(name).data(data));
                } catch (Exception e) {
                    drop(emitter);
                } finally {
                    counter.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            counter.decrementAndGet();
            drop(emitter);
        }
    }

    private void sendCommentAsync(SseEmitter emitter) {
        AtomicInteger counter = pending.get(emitter);
        if (counter == null) {
            return;
        }
        int queued = counter.incrementAndGet();
        if (queued > MAX_PENDING_PER_CLIENT) {
            counter.decrementAndGet();
            drop(emitter);
            return;
        }
        try {
            sender.submit(() -> {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (Exception e) {
                    drop(emitter);
                } finally {
                    counter.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            counter.decrementAndGet();
            drop(emitter);
        }
    }

    /**
     * Remove an emitter and run its disconnect callback once. A client can have
     * more than one emitter during an EventSource reconnect, so the callback
     * only runs when no other emitter for the same client remains.
     */
    private void drop(SseEmitter emitter) {
        if (!emitters.remove(emitter) && !clients.containsKey(emitter) && !closeCallbacks.containsKey(emitter)) {
            pending.remove(emitter);
            return;
        }
        emitters.remove(emitter);
        pending.remove(emitter);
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
