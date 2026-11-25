package icu.funkye.clever.mcpapps;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/** Creates opaque, short-lived bridge sessions and delegates ownership/lifecycle checks to persistent storage. */
public final class AppBridgeSessionService {
    private static final int TOKEN_BYTES = 32;
    // Keep request validation aligned with clever_appbridge_session column widths. Reject before JDBC so a caller
    // cannot turn an oversized security binding into a provider-specific truncation/error or a misleading 500.
    private static final int MAX_SESSION_ID_LENGTH = 64;
    private static final int MAX_PRINCIPAL_SUBJECT_LENGTH = 512;
    private static final int MAX_WORKLOAD_ID_LENGTH = 36;
    private static final int MAX_HOST_SESSION_ID_LENGTH = 512;
    private static final int MAX_SERVER_ID_LENGTH = 36;
    private static final int MAX_RESOURCE_URI_LENGTH = 2048;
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
            String principalSubject, String mcpSessionId, String serverId, String resourceUri, long now)
            throws Exception {
        return create(principalSubject, null, mcpSessionId, serverId, resourceUri, now);
    }

    public AppBridgeSession create(
            String principalSubject,
            String workloadId,
            String mcpSessionId,
            String serverId,
            String resourceUri,
            long now)
            throws Exception {
        requireEnabled();
        String subject = requirePrincipalSubject(principalSubject);
        String workload = requireOptionalWorkloadId(workloadId);
        String hostSession = requireHostSessionId(mcpSessionId);
        String server = requireServerId(serverId);
        String resource = requireResourceUri(resourceUri);
        long ttlMillis = ttl.toMillis();
        long expiresAt;
        try {
            expiresAt = Math.addExact(now, ttlMillis);
        } catch (ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionService.java:61", e);
            throw new IllegalArgumentException("AppBridge session expiry overflow", e);
        }
        return store.create(new AppBridgeSession(
                randomId(),
                subject,
                workload,
                hostSession,
                server,
                resource,
                now,
                expiresAt,
                AppBridgeLifecycleState.CREATED));
    }

    public Optional<AppBridgeSession> resolve(String id, String principalSubject, String mcpSessionId, long now)
            throws Exception {
        return resolve(id, principalSubject, null, mcpSessionId, now);
    }

    public Optional<AppBridgeSession> resolve(
            String id, String principalSubject, String workloadId, String mcpSessionId, long now) throws Exception {
        requireEnabled();
        return store.findActive(
                requireBridgeSessionId(id),
                requirePrincipalSubject(principalSubject),
                requireOptionalWorkloadId(workloadId),
                requireHostSessionId(mcpSessionId),
                now);
    }

    /** Package-visible validators let the HTTP adapter reject invalid bindings before policy/catalog/database work. */
    static String requireBridgeSessionId(String value) {
        return requireBinding(value, "bridge session id", MAX_SESSION_ID_LENGTH);
    }

    static String requirePrincipalSubject(String value) {
        return requireBinding(value, "principal subject", MAX_PRINCIPAL_SUBJECT_LENGTH);
    }

    static String requireOptionalWorkloadId(String value) {
        if (value == null) return null;
        return requireBinding(value, "workload id", MAX_WORKLOAD_ID_LENGTH);
    }

    static String requireHostSessionId(String value) {
        return requireBinding(value, "Mcp-Session-Id", MAX_HOST_SESSION_ID_LENGTH);
    }

    static String requireServerId(String value) {
        return requireBinding(value, "server id", MAX_SERVER_ID_LENGTH);
    }

    static String requireResourceUri(String value) {
        String resource = requireBinding(value, "resource URI", MAX_RESOURCE_URI_LENGTH);
        if (!resource.regionMatches(true, 0, "ui://", 0, 5)) {
            throw new IllegalArgumentException("AppBridge resource URI must use ui://");
        }
        return resource;
    }

    /**
     * Start the View handshake. Truly concurrent requests may share work only while the persisted state is still
     * INITIALIZING. Once a successful initialize publishes INITIALIZE_READY, all later initialize requests are
     * rejected so a stale request cannot re-enter discovery after the Host is already allowed to complete handshake.
     */
    public Optional<AppBridgeSession> beginInitialization(AppBridgeSession session, long now) throws Exception {
        requireEnabled();
        if (session == null) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZE_READY
                || session.lifecycleState() == AppBridgeLifecycleState.INITIALIZED) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZING) {
            return refresh(session, now)
                    .filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZING);
        }
        if (store.transitionLifecycle(
                session.id(),
                session.principalSubject(),
                session.workloadId(),
                session.mcpSessionId(),
                AppBridgeLifecycleState.CREATED,
                AppBridgeLifecycleState.INITIALIZING,
                now)) {
            return Optional.of(session.withLifecycleState(AppBridgeLifecycleState.INITIALIZING));
        }
        return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZING);
    }

    /**
     * Publish that ui/initialize finished all fallible discovery/capability work successfully. This separate CAS is
     * the proof required by ui/notifications/initialized; merely entering INITIALIZING is never enough to complete
     * the handshake. A concurrent CAS loser may share READY, but never an already-completed INITIALIZED state.
     */
    public Optional<AppBridgeSession> markInitializationReady(AppBridgeSession session, long now) throws Exception {
        requireEnabled();
        if (session == null || session.lifecycleState() != AppBridgeLifecycleState.INITIALIZING) {
            return Optional.empty();
        }
        if (store.transitionLifecycle(
                session.id(),
                session.principalSubject(),
                session.workloadId(),
                session.mcpSessionId(),
                AppBridgeLifecycleState.INITIALIZING,
                AppBridgeLifecycleState.INITIALIZE_READY,
                now)) {
            return Optional.of(session.withLifecycleState(AppBridgeLifecycleState.INITIALIZE_READY));
        }
        return refresh(session, now)
                .filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZE_READY);
    }

    /**
     * Complete the handshake after ui/notifications/initialized. Duplicate notifications are idempotent. A session
     * that only entered INITIALIZING but whose ui/initialize later failed cannot complete the handshake.
     */
    public Optional<AppBridgeSession> completeInitialization(AppBridgeSession session, long now) throws Exception {
        requireEnabled();
        if (session == null) return Optional.empty();
        if (session.lifecycleState() == AppBridgeLifecycleState.INITIALIZED) {
            return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZED);
        }
        if (session.lifecycleState() != AppBridgeLifecycleState.INITIALIZE_READY) return Optional.empty();
        if (store.transitionLifecycle(
                session.id(),
                session.principalSubject(),
                session.workloadId(),
                session.mcpSessionId(),
                AppBridgeLifecycleState.INITIALIZE_READY,
                AppBridgeLifecycleState.INITIALIZED,
                now)) {
            return Optional.of(session.withLifecycleState(AppBridgeLifecycleState.INITIALIZED));
        }
        return refresh(session, now).filter(value -> value.lifecycleState() == AppBridgeLifecycleState.INITIALIZED);
    }

    private Optional<AppBridgeSession> refresh(AppBridgeSession session, long now) throws Exception {
        return store.findActive(
                session.id(), session.principalSubject(), session.workloadId(), session.mcpSessionId(), now);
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

    private static String requireBinding(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        String normalized = value.trim();
        if (normalized.length() > maxLength) throw new IllegalArgumentException(field + " is too long");
        return normalized;
    }
}
