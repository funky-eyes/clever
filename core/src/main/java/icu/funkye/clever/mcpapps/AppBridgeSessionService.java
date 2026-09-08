package icu.funkye.clever.mcpapps;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/** Creates opaque, short-lived bridge sessions and delegates ownership/lifecycle checks to persistent storage. */
public final class AppBridgeSessionService {
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_BINDING_LENGTH = 2048;
    private static final Duration MAX_TTL = Duration.ofMinutes(30);

    private final McpAppsPolicy policy;
    private final AppBridgeSessionStore store;
    private final Duration ttl;
    private final SecureRandom random;

    public AppBridgeSessionService(McpAppsPolicy policy, AppBridgeSessionStore store, Duration ttl) {
        this(policy, store, ttl, new SecureRandom());
    }

    AppBridgeSessionService(McpAppsPolicy policy, AppBridgeSessionStore store, Duration ttl, SecureRandom random) {
        this.policy = policy;
        this.store = store;
        this.ttl = requireTtl(ttl);
        this.random = random;
    }

    public AppBridgeSession create(
            String principalSubject, String mcpSessionId, String serverId, String resourceUri, long now) throws Exception {
        requireEnabled();
        String subject = requireBinding(principalSubject, "principal subject");
        String hostSession = requireBinding(mcpSessionId, "Mcp-Session-Id");
        String server = requireBinding(serverId, "server id");
        String resource = requireBinding(resourceUri, "resource URI");
        if (!resource.regionMatches(true, 0, "ui://", 0, 5)) {
            throw new IllegalArgumentException("AppBridge resource URI must use ui://");
        }
        long ttlMillis = ttl.toMillis();
        long expiresAt;
        try { expiresAt = Math.addExact(now, ttlMillis); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("AppBridge session expiry overflow", e); }
        return store.create(new AppBridgeSession(randomId(), subject, hostSession, server, resource, now, expiresAt,
                AppBridgeLifecycleState.CREATED));
    }

    public Optional<AppBridgeSession> resolve(
            String id, String principalSubject, String mcpSessionId, long now) throws Exception {
        requireEnabled();
        return store.findActive(requireBinding(id, "bridge session id"),
                requireBinding(principalSubject, "principal subject"),
                requireBinding(mcpSessionId, "Mcp-Session-Id"), now);
    }

    /**
     * Start the View handshake. Repeated/concurrent initialize requests are idempotent while INITIALIZING, but an
     * already INITIALIZED session cannot be reinitialized. Empty means the binding expired or raced to another state.
     */
    public Optional<AppBridgeSession> beginInitialization(AppBridgeSession session, long now) throws Exception {
        requireEnabled();
        if (session == null) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZED) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZING) {
            return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZING);
        }
        if (store.transitionLifecycle(session.id(), session.principalSubject(), session.mcpSessionId(),
                AppBridgeLifecycleState.CREATED, AppBridgeLifecycleState.INITIALIZING, now)) {
            return Optional.of(session.withLifecycleState(AppBridgeLifecycleState.INITIALIZING));
        }
        return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZING);
    }

    /**
     * Complete the handshake after ui/notifications/initialized. Duplicate notifications are idempotent; a session
     * that never completed ui/initialize cannot skip directly from CREATED to INITIALIZED.
     */
    public Optional<AppBridgeSession> completeInitialization(AppBridgeSession session, long now) throws Exception {
        requireEnabled();
        if (session == null) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZED) {
            return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZED);
        }
        if (session.lifecycleState() != AppBridgeLifecycleState.INITIALIZING) return Optional.empty();
        if (store.transitionLifecycle(session.id(), session.principalSubject(), session.mcpSessionId(),
                AppBridgeLifecycleState.INITIALIZING, AppBridgeLifecycleState.INITIALIZED, now)) {
            return Optional.of(session.withLifecycleState(AppBridgeLifecycleState.INITIALIZED));
        }
        return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZED);
    }

    private Optional<AppBridgeSession> refresh(AppBridgeSession session, long now) throws Exception {
        return store.findActive(session.id(), session.principalSubject(), session.mcpSessionId(), now);
    }

    private String randomId() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void requireEnabled() {
        if (!policy.enabled()) throw new IllegalArgumentException("MCP Apps support is disabled");
    }

    private static Duration requireTtl(Duration value) {
        if (value == null || value.isZero() || value.isNegative() || value.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("AppBridge session TTL must be > 0 and <= 30 minutes");
        }
        return value;
    }

    private static String requireBinding(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        String normalized = value.trim();
        if (normalized.length() > MAX_BINDING_LENGTH) throw new IllegalArgumentException(field + " is too long");
        return normalized;
    }
}
