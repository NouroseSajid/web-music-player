package com.nourose.musicweb.service;

import com.nourose.musicweb.model.ControlState;
import com.nourose.musicweb.model.PlayerState;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Server-Sent Events: pushes player + control changes to every open tab. */
@Service
public class EventService {

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Map<SseEmitter, String> clients = new ConcurrentHashMap<>();
    private final Map<SseEmitter, Runnable> closeCallbacks = new ConcurrentHashMap<>();

    public SseEmitter subscribe(PlayerState initialState, String clientId, Runnable onClose) {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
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
            try {
                emitter.send(SseEmitter.event().name("state").data(state));
            } catch (Exception e) {
                drop(emitter);
            }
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
                emitter.send(SseEmitter.event().name("control").data(forClient.apply(clientId)));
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
            try {
                emitter.send(SseEmitter.event().comment("keep-alive"));
            } catch (Exception e) {
                drop(emitter);
            }
        }
    }

    /**
     * Remove an emitter and run its disconnect callback once. A client can have
     * more than one emitter during an EventSource reconnect, so the callback
     * only runs when no other emitter for the same client remains.
     */
    private void drop(SseEmitter emitter) {
        emitters.remove(emitter);
        String clientId = clients.remove(emitter);
        Runnable callback = closeCallbacks.remove(emitter);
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
}
