package com.nourose.musicweb.service;

import com.nourose.musicweb.model.ControlState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Decides who drives the player.
 *
 * <p>New visitors are listeners. A device that knows the owner key can take
 * control instantly; anyone else can request control and gets it immediately.
 * A master is not demoted automatically: mobile browsers throttle background
 * timers, so a disconnected-but-alive tab would lose control while music plays.
 * Anyone can still request control, and the owner key can always reclaim it.
 */
@Service
public class ControlService {

    private static final Logger LOG = LoggerFactory.getLogger(ControlService.class);
    private static final long STALE_CLIENT_MILLIS = 2 * 60 * 1000;

    private final EventService events;
    private final String configuredKey;
    private final long graceMillis;
    private final boolean autoDemote;
    private final boolean stickyMaster;

    private final Map<String, Client> clients = new LinkedHashMap<>();
    private String masterId;
    private Long masterDisconnectedAt;

    private static final class Client {
        final String id;
        String label;
        boolean connected;
        long lastSeen;

        Client(String id, String label) {
            this.id = id;
            this.label = label;
            this.connected = true;
            this.lastSeen = System.currentTimeMillis();
        }
    }

    public ControlService(EventService events,
                          @Value("${musicweb.master.key:}") String configuredKey,
                          @Value("${musicweb.master.grace-seconds:3600}") long graceSeconds,
                          @Value("${musicweb.master.auto-demote:false}") boolean autoDemote,
                          @Value("${musicweb.master.sticky:true}") boolean stickyMaster) {
        this.events = events;
        this.configuredKey = configuredKey == null ? "" : configuredKey.trim();
        this.graceMillis = Math.max(0, graceSeconds * 1000);
        this.autoDemote = autoDemote;
        this.stickyMaster = stickyMaster;
        LOG.info("ControlService: stickyMaster={} autoDemote={} graceSeconds={}",
                stickyMaster, autoDemote, graceSeconds);
    }

    public String normalizeId(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("Missing client id.");
        }
        String clean = clientId.trim();
        if (clean.length() > 64 || !clean.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid client id.");
        }
        return clean;
    }

    public boolean keyConfigured() {
        return !configuredKey.isBlank();
    }



    public boolean keyMatches(String key) {
        if (!keyConfigured() || key == null || key.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(configuredKey.getBytes(StandardCharsets.UTF_8),
                key.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized boolean isMaster(String clientId) {
        return clientId != null && clientId.equals(masterId);
    }

    public synchronized ControlState snapshot(String clientId) {
        String id = normalizeId(clientId);
        touchLocked(id, null);
        return snapshotFor(id);
    }

    public synchronized ControlState register(String clientId, String label, String key) {
        String id = normalizeId(clientId);
        touchLocked(id, label);
        if (keyMatches(key)) {
            promoteLocked(id);
        }
        ControlState mine = snapshotFor(id);
        publishAsync();
        return mine;
    }

    /** Owner-key reclaim. Wrong keys are rejected before anything changes. */
    public synchronized ControlState claim(String clientId, String key) {
        if (!keyMatches(key)) {
            throw new IllegalArgumentException("That owner key is not correct.");
        }
        String id = normalizeId(clientId);
        touchLocked(id, null);
        promoteLocked(id);
        ControlState mine = snapshotFor(id);
        publishAsync();
        return mine;
    }

    public synchronized ControlState release(String clientId) {
        if (!isMaster(clientId)) {
            throw new IllegalStateException("Only the master can release control.");
        }
        masterId = null;
        masterDisconnectedAt = null;
        ControlState mine = snapshotFor(normalizeId(clientId));
        publishAsync();
        return mine;
    }

    /** A listener asks for the seat. Control is granted immediately. */
    public synchronized ControlState request(String clientId) {
        String id = normalizeId(clientId);
        touchLocked(id, null);
        if (!id.equals(masterId)) {
            promoteLocked(id);
            LOG.info("{} took control immediately.", clients.get(id).label);
        }
        ControlState mine = snapshotFor(id);
        publishAsync();
        return mine;
    }

    public synchronized void ping(String clientId) {
        touchLocked(normalizeId(clientId), null);
    }

    public synchronized void disconnect(String clientId) {
        String id = normalizeId(clientId);
        Client client = clients.get(id);
        if (client != null) {
            client.connected = false;
            client.lastSeen = System.currentTimeMillis();
        }
        if (id.equals(masterId)) {
            masterDisconnectedAt = System.currentTimeMillis();
        }
        publishAsync();
    }

    /** Demotes a disconnected master after the grace period, if enabled and not sticky. */
    @Scheduled(fixedDelay = 1000)
    public void tick() {
        boolean changed;
        synchronized (this) {
            long now = System.currentTimeMillis();
            changed = false;

            if (!stickyMaster && autoDemote && masterId != null && masterDisconnectedAt != null
                    && now - masterDisconnectedAt >= graceMillis) {
                masterId = null;
                masterDisconnectedAt = null;
                changed = true;
                LOG.info("Master disconnected for {}s with no successor; station has no master.",
                        graceMillis / 1000);
            }

            Iterator<Map.Entry<String, Client>> it = clients.entrySet().iterator();
            while (it.hasNext()) {
                Client client = it.next().getValue();
                if (!client.connected && !client.id.equals(masterId)
                        && now - client.lastSeen > STALE_CLIENT_MILLIS) {
                    it.remove();
                    changed = true;
                }
            }
        }
        if (changed) {
            publishAsync();
        }
    }

    private void touchLocked(String id, String label) {
        Client client = clients.get(id);
        if (client == null) {
            client = new Client(id, cleanLabel(label));
            clients.put(id, client);
        } else {
            client.label = label == null || label.isBlank() ? client.label : cleanLabel(label);
            client.connected = true;
            client.lastSeen = System.currentTimeMillis();
        }
        if (id.equals(masterId)) {
            masterDisconnectedAt = null;
        }
    }

    private void promoteLocked(String id) {
        masterId = id;
        Client client = clients.get(id);
        masterDisconnectedAt = client == null || !client.connected
                ? System.currentTimeMillis() : null;
    }

    /** Publish control state outside the control lock. */
    private void publishAsync() {
        events.publishControl(clientId -> {
            synchronized (ControlService.this) {
                return snapshotFor(clientId);
            }
        });
    }

    private ControlState snapshotFor(String clientId) {
        String role = clientId != null && clientId.equals(masterId) ? "MASTER" : "SLAVE";
        Client master = masterId == null ? null : clients.get(masterId);
        return new ControlState(role, System.currentTimeMillis(), keyConfigured(),
                master == null ? null : master.label);
    }

    private static String cleanLabel(String label) {
        if (label == null || label.isBlank()) {
            return "This device";
        }
        String clean = label.trim();
        return clean.length() > 40 ? clean.substring(0, 40) : clean;
    }
}
