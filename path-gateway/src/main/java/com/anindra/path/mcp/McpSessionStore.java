package com.anindra.path.mcp;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Upstream MCP sessions, one per server rather than one per client.
 *
 * <p>The upstream call is authenticated with the server's stored credential, which is the
 * same for every caller, so a single session per server is correct and far cheaper than a
 * fan-out per client key. State is per process; another replica simply initialises its own
 * session, and a server that forgets sessions is handled by re-initialising on 404.
 */
@Service
public class McpSessionStore {

    private static final Duration TTL = Duration.ofMinutes(30);

    record Session(String id, String protocolVersion, Instant createdAt) {
        boolean expired() {
            return createdAt.plus(TTL).isBefore(Instant.now());
        }
    }

    private final Map<Long, Session> sessions = new ConcurrentHashMap<>();

    Optional<Session> get(Long serverId) {
        Session session = sessions.get(serverId);
        if (session == null) {
            return Optional.empty();
        }
        if (session.expired()) {
            sessions.remove(serverId, session);
            return Optional.empty();
        }
        return Optional.of(session);
    }

    void put(Long serverId, String id, String protocolVersion) {
        // A server that issues no session id is legal; "" means "no header", not "absent",
        // so the next call does not initialise again.
        sessions.put(serverId, new Session(id == null ? "" : id, protocolVersion, Instant.now()));
    }

    void forget(Long serverId) {
        sessions.remove(serverId);
    }
}
