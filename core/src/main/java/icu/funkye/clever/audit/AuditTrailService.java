package icu.funkye.clever.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import icu.funkye.clever.auth.AgentPrincipal;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Best-effort compliance audit writer. Audit persistence must never change the business operation result. */
public final class AuditTrailService {
    private static final Logger LOG = LoggerFactory.getLogger(AuditTrailService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_CONTEXT_DEPTH = 8;
    private static final int MAX_CONTEXT_ARRAY_ITEMS = 100;
    private static final int MAX_CONTEXT_STRING = 2048;
    private static final int MAX_CONTEXT_JSON = 32 * 1024;
    private static final Set<String> SECRET_KEYS = Set.of(
            "authorization", "proxy_authorization", "cookie", "set_cookie", "password", "passphrase",
            "client_secret", "secret", "access_token", "refresh_token", "id_token", "subject_token",
            "actor_token", "code_verifier", "api_key", "apikey", "credential", "credentials",
            "x_clever_agent_authorization", "agent_authorization");

    private final AuditTrailStore store;
    private final IdentityStore identities;
    private final PlatformRuntimeMetrics metrics;

    public AuditTrailService(AuditTrailStore store, IdentityStore identities) {
        this(store, identities, PlatformRuntimeMetrics.disabled());
    }

    public AuditTrailService(AuditTrailStore store, IdentityStore identities, PlatformRuntimeMetrics metrics) {
        this.store = store;
        this.identities = identities;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
    }

    public void log(GatewayRequest request, AuditAction action, String resourceType, String resourceId,
                    String resourceName, boolean success, String errorMessage, JsonNode context) {
        try {
            Principal principal = request.principal();
            AgentPrincipal agent = request.agentPrincipal();
            String subject = principal == null ? null : principal.subject();
            String email = resolveEmail(subject);
            String correlationId = correlationId(request);
            String agentId = agent == null ? null : truncate(agent.id(), 64);
            String agentName = agent == null ? null : truncate(agent.name(), 512);
            String contextJson = serializedContext(authoritativeContext(context, agentId, agentName));
            store.append(new AuditRecord(
                    UUID.randomUUID().toString(), System.currentTimeMillis(), correlationId, action,
                    resourceType, resourceId, resourceName, subject, email, agentId, agentName,
                    singleTeam(principal), clientIp(request), truncate(request.header("user-agent"), 2048),
                    request.path(), request.method(),
                    principal == null || principal.credentialType() == null
                            ? null : principal.credentialType().name().toLowerCase(Locale.ROOT),
                    "restricted", false, success, truncate(errorMessage, 4096), contextJson));
            metrics.auditWriteSucceeded();
        } catch (Exception e) {
            metrics.auditWriteFailed();
            LOG.warn("Audit trail persistence failed for action={} resourceType={}: {}",
                    action, resourceType, e.toString());
        }
    }

    public static ObjectNode context() {
        return JSON.createObjectNode();
    }

    static JsonNode sanitizeContext(JsonNode context) {
        return sanitize(context, 0);
    }

    private static JsonNode authoritativeContext(JsonNode context, String agentId, String agentName) {
        if (agentId == null && agentName == null) {
            if (context == null || context.isNull() || !context.isObject()) return context;
            ObjectNode clean = ((ObjectNode) context).deepCopy();
            clean.remove("agent_id");
            clean.remove("agent_name");
            clean.remove("identity_mode");
            return clean;
        }
        ObjectNode result;
        if (context == null || context.isNull()) {
            result = JSON.createObjectNode();
        } else if (context.isObject()) {
            result = ((ObjectNode) context).deepCopy();
        } else {
            result = JSON.createObjectNode();
            result.set("detail", context.deepCopy());
        }
        // Agent identity is an authenticated projection and must never be accepted from arbitrary audit context.
        result.remove("agent_id");
        result.remove("agent_name");
        result.remove("identity_mode");
        result.put("agent_id", agentId);
        result.put("agent_name", agentName);
        result.put("identity_mode", "dual");
        return result;
    }

    private static JsonNode sanitize(JsonNode value, int depth) {
        if (value == null || value.isNull()) return JSON.nullNode();
        if (depth >= MAX_CONTEXT_DEPTH) return TextNode.valueOf("[TRUNCATED_DEPTH]");
        if (value.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            value.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                if (secretKey(key)) result.put(key, "[REDACTED]");
                else result.set(key, sanitize(entry.getValue(), depth + 1));
            });
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            int count = 0;
            for (JsonNode item : value) {
                if (count++ >= MAX_CONTEXT_ARRAY_ITEMS) {
                    result.add("[TRUNCATED_ITEMS]");
                    break;
                }
                result.add(sanitize(item, depth + 1));
            }
            return result;
        }
        if (value.isTextual()) return TextNode.valueOf(truncate(value.asText(), MAX_CONTEXT_STRING));
        return value.deepCopy();
    }

    private static String serializedContext(JsonNode context) throws Exception {
        if (context == null || context.isNull()) return null;
        JsonNode sanitized = sanitizeContext(context);
        String encoded = JSON.writeValueAsString(sanitized);
        if (encoded.length() <= MAX_CONTEXT_JSON) return encoded;
        ObjectNode summary = JSON.createObjectNode();
        summary.put("truncated", true);
        summary.put("reason", "audit context exceeded maximum serialized size");
        summary.put("original_characters", encoded.length());
        if (sanitized.isObject()) {
            JsonNode agentId = sanitized.get("agent_id");
            JsonNode agentName = sanitized.get("agent_name");
            JsonNode identityMode = sanitized.get("identity_mode");
            if (agentId != null && agentId.isTextual()) summary.set("agent_id", agentId.deepCopy());
            if (agentName != null && agentName.isTextual()) summary.set("agent_name", agentName.deepCopy());
            if (identityMode != null && identityMode.isTextual()) summary.set("identity_mode", identityMode.deepCopy());
        }
        return JSON.writeValueAsString(summary);
    }

    private static boolean secretKey(String key) {
        if (key == null) return false;
        String normalized = key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return SECRET_KEYS.contains(normalized)
                || (normalized.endsWith("_token") && !"token_type".equals(normalized))
                || normalized.endsWith("_secret")
                || normalized.endsWith("_password");
    }

    private String resolveEmail(String subject) {
        if (subject == null || identities == null) return null;
        try {
            return identities.findUserById(subject).map(user -> user.email()).orElse(null);
        } catch (Exception e) {
            LOG.debug("Unable to resolve audit subject email for {}: {}", subject, e.toString());
            return null;
        }
    }

    private static String correlationId(GatewayRequest request) {
        String value = request.header("x-correlation-id");
        if (value == null || value.isBlank()) value = request.header("x-request-id");
        if (value == null || value.isBlank()) return UUID.randomUUID().toString();
        return truncate(value.trim(), 128);
    }

    private static String clientIp(GatewayRequest request) {
        if (request.remoteAddress() instanceof InetSocketAddress inet) {
            return inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
        }
        return request.remoteAddress() == null ? null : truncate(request.remoteAddress().toString(), 255);
    }

    private static String singleTeam(Principal principal) {
        if (principal == null || principal.teams() == null || principal.teams().size() != 1) return null;
        return principal.teams().iterator().next();
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) return value;
        return value.substring(0, max);
    }
}
