package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.AgentPrincipal;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Emits a bounded, HMAC-authenticated end-user/agent identity envelope to explicitly trusted upstream hosts.
 * Caller supplied X-Forwarded-User-* / X-Forwarded-Agent-* values are never accepted by {@link McpUpstreamClient}.
 */
public final class IdentityPropagation {
    static final String HEADER_PREFIX = "x-forwarded-user-";
    static final String AGENT_HEADER_PREFIX = "x-forwarded-agent-";
    private static final int MAX_TEAMS = 128;
    private static final int MAX_TEAMS_BYTES = 4096;
    private static final int MAX_VALUE_BYTES = 1024;

    @FunctionalInterface
    interface UserLookup {
        Optional<UserRecord> find(String userId) throws Exception;
    }

    private final boolean enabled;
    private final Set<String> allowedHosts;
    private final byte[] secret;
    private final UserLookup users;
    private final LongSupplier epochSeconds;

    private IdentityPropagation(boolean enabled, Set<String> allowedHosts, byte[] secret,
                                UserLookup users, LongSupplier epochSeconds) {
        this.enabled = enabled;
        this.allowedHosts = Set.copyOf(allowedHosts);
        this.secret = secret.clone();
        this.users = users;
        this.epochSeconds = epochSeconds;
    }

    public static IdentityPropagation disabled() {
        return new IdentityPropagation(false, Set.of(), new byte[0], ignored -> Optional.empty(),
                () -> Instant.now().getEpochSecond());
    }

    public static IdentityPropagation fromSystem(IdentityStore identities) {
        boolean enabled = Boolean.parseBoolean(value("CLEVER_IDENTITY_PROPAGATION_ENABLED", "false"));
        if (!enabled) return disabled();
        Set<String> hosts = csv("CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS");
        if (hosts.isEmpty()) {
            throw new IllegalArgumentException(
                    "CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS is required when identity propagation is enabled");
        }
        String rawSecret = System.getenv("CLEVER_IDENTITY_PROPAGATION_SECRET");
        if (rawSecret == null || rawSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(
                    "CLEVER_IDENTITY_PROPAGATION_SECRET must contain at least 32 UTF-8 bytes");
        }
        return new IdentityPropagation(true, hosts, rawSecret.getBytes(StandardCharsets.UTF_8),
                identities::findUserById, () -> Instant.now().getEpochSecond());
    }

    static IdentityPropagation forTest(Set<String> allowedHosts, String secret, UserLookup users,
                                       LongSupplier epochSeconds) {
        return new IdentityPropagation(true, normalizeHosts(allowedHosts), secret.getBytes(StandardCharsets.UTF_8),
                users, epochSeconds);
    }

    /** Preserves the v1 user-only contract for callers that do not have a second agent identity. */
    public Map<String, String> headers(URI target, Principal principal) throws Exception {
        return headers(target, principal, null);
    }

    /**
     * Emits v1 for a user-only request and v2 when an agent credential is present. The v2 canonical payload
     * signs the user and agent fields together, preventing either identity from being substituted independently.
     */
    public Map<String, String> headers(URI target, Principal principal, AgentPrincipal agent) throws Exception {
        if (!enabled || target == null || principal == null || !propagatable(principal.credentialType())) {
            return Map.of();
        }
        String host = target.getHost();
        if (host == null || !hostAllowed(host)) return Map.of();

        UserRecord user = users.find(principal.subject())
                .orElseThrow(() -> new IllegalStateException("Authenticated propagation user no longer exists"));
        if (!user.enabled()) throw new IllegalStateException("Authenticated propagation user is disabled");

        String userId = safe(user.id(), "user id");
        String username = safe(user.username(), "username");
        String email = user.email() == null ? "" : safe(user.email(), "email");
        String userTeams = teams(principal.teams());
        String userScope = principal.teams() == null ? "global" : "scoped";
        String credential = principal.credentialType().name().toLowerCase(Locale.ROOT);
        long issuedAt = epochSeconds.getAsLong();
        if (issuedAt <= 0) throw new IllegalStateException("Identity propagation clock returned an invalid timestamp");
        String targetBinding = targetBinding(target);

        String version;
        String canonical;
        String agentId = "";
        String agentName = "";
        String agentTeams = "";
        String agentScope = "";
        if (agent == null) {
            version = "v1";
            canonical = String.join("\n",
                    "clever-identity-v1",
                    "POST",
                    targetBinding,
                    Long.toString(issuedAt),
                    userId,
                    username,
                    email,
                    userTeams,
                    credential,
                    userScope);
        } else {
            version = "v2";
            agentId = safe(agent.id(), "agent id");
            agentName = safe(agent.name(), "agent name");
            agentTeams = teams(agent.teams());
            agentScope = agent.teams() == null ? "global" : "scoped";
            canonical = String.join("\n",
                    "clever-identity-v2",
                    "POST",
                    targetBinding,
                    Long.toString(issuedAt),
                    userId,
                    username,
                    email,
                    userTeams,
                    credential,
                    userScope,
                    agentId,
                    agentName,
                    agentTeams,
                    agentScope);
        }
        String signature = version + "=" + hmac(secret, canonical);

        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Forwarded-User-Id", userId);
        headers.put("X-Forwarded-User-Name", username);
        if (!email.isEmpty()) headers.put("X-Forwarded-User-Email", email);
        if (!userTeams.isEmpty()) headers.put("X-Forwarded-User-Teams", userTeams);
        headers.put("X-Forwarded-User-Scope", userScope);
        headers.put("X-Forwarded-User-Credential-Type", credential);
        headers.put("X-Forwarded-User-Timestamp", Long.toString(issuedAt));
        if (agent != null) {
            headers.put("X-Forwarded-Agent-Id", agentId);
            headers.put("X-Forwarded-Agent-Name", agentName);
            if (!agentTeams.isEmpty()) headers.put("X-Forwarded-Agent-Teams", agentTeams);
            headers.put("X-Forwarded-Agent-Scope", agentScope);
        }
        headers.put("X-Forwarded-User-Signature", signature);
        return Map.copyOf(headers);
    }

    private boolean hostAllowed(String host) {
        String candidate = host.toLowerCase(Locale.ROOT);
        for (String rule : allowedHosts) {
            if (rule.startsWith("*.")) {
                String suffix = rule.substring(1);
                if (candidate.endsWith(suffix) && candidate.length() > suffix.length()) return true;
            } else if (candidate.equals(rule)) {
                return true;
            }
        }
        return false;
    }

    private static boolean propagatable(CredentialType type) {
        return type == CredentialType.SESSION || type == CredentialType.OIDC || type == CredentialType.API_TOKEN;
    }

    private static String teams(Set<String> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return "";
        if (teamIds.size() > MAX_TEAMS) throw new IllegalStateException("Identity propagation team scope exceeds limit");
        List<String> sorted = new ArrayList<>(teamIds.size());
        for (String team : teamIds) sorted.add(safe(team, "team id"));
        sorted.sort(String::compareTo);
        String result = String.join(",", sorted);
        if (result.getBytes(StandardCharsets.UTF_8).length > MAX_TEAMS_BYTES) {
            throw new IllegalStateException("Identity propagation team scope exceeds byte limit");
        }
        return result;
    }

    private static String safe(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalStateException("Identity propagation " + label + " is empty");
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf(',') >= 0) {
            throw new IllegalStateException("Identity propagation " + label + " contains an unsafe character");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw new IllegalStateException("Identity propagation " + label + " exceeds byte limit");
        }
        return value;
    }

    static String targetBinding(URI target) {
        String scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
        String host = target.getHost() == null ? "" : target.getHost().toLowerCase(Locale.ROOT);
        int port = target.getPort();
        if (port < 0) port = "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
        String authority = port < 0 ? host : host + ":" + port;
        String path = target.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        return scheme + "://" + authority + path;
    }

    static String hmac(byte[] key, String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to sign propagated identity", e);
        }
    }

    private static String value(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static Set<String> csv(String key) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) return Set.of();
        return normalizeHosts(Set.of(raw.split(",")));
    }

    private static Set<String> normalizeHosts(Set<String> hosts) {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        for (String host : hosts) {
            String value = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
            if (value.isEmpty()) continue;
            if (value.contains("://") || value.contains("/") || value.contains(":")
                    || (value.contains("*") && !value.startsWith("*."))) {
                throw new IllegalArgumentException("Invalid identity propagation host rule: " + value);
            }
            result.add(value);
        }
        return Set.copyOf(result);
    }
}
