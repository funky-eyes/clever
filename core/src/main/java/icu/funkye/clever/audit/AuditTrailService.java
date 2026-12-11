package icu.funkye.clever.audit;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Best-effort compliance audit writer. Audit persistence must never change the business operation result. */
public final class AuditTrailService {
    private static final Logger LOG = LoggerFactory.getLogger(AuditTrailService.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_CONTEXT_DEPTH = 8;
    private static final int MAX_CONTEXT_ARRAY_ITEMS = 100;
    private static final int MAX_CONTEXT_STRING = 2048;
    private static final int MAX_CONTEXT_JSON = 32 * 1024;
    private static final Set<String> SECRET_KEYS = Set.of(
            "authorization",
            "proxy_authorization",
            "cookie",
            "set_cookie",
            "password",
            "passphrase",
            "client_secret",
            "secret",
            "access_token",
            "refresh_token",
            "id_token",
            "subject_token",
            "actor_token",
            "code_verifier",
            "api_key",
            "apikey",
            "credential",
            "credentials");

    private final AuditTrailStore store;
    private final IdentityStore identities;
    private final PlatformRuntimeMetrics metrics;
    private final boolean managementReadsEnabled;

    public AuditTrailService(AuditTrailStore store, IdentityStore identities) {
        this(store, identities, PlatformRuntimeMetrics.disabled());
    }

    public AuditTrailService(AuditTrailStore store, IdentityStore identities, PlatformRuntimeMetrics metrics) {
        this(store, identities, metrics, false);
    }

    public AuditTrailService(
            AuditTrailStore store,
            IdentityStore identities,
            PlatformRuntimeMetrics metrics,
            boolean managementReadsEnabled) {
        this.store = store;
        this.identities = identities;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.managementReadsEnabled = managementReadsEnabled;
    }

    public boolean managementReadsEnabled() {
        return managementReadsEnabled;
    }

    public void log(
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            boolean success,
            String errorMessage,
            JsonNode context) {
        try {
            Principal principal = request.principal();
            String subject = principal == null ? null : principal.subject();
            String email = resolveEmail(subject);
            String correlationId = correlationId(request);
            String contextJson = serializedContext(enrichActorContext(context, principal));
            store.append(new AuditRecord(
                    UUID.randomUUID().toString(),
                    System.currentTimeMillis(),
                    correlationId,
                    action,
                    resourceType,
                    resourceId,
                    resourceName,
                    subject,
                    email,
                    singleTeam(principal),
                    clientIp(request),
                    truncate(request.header("user-agent"), 2048),
                    request.path(),
                    request.method(),
                    principal == null || principal.credentialType() == null
                            ? null
                            : principal.credentialType().name().toLowerCase(Locale.ROOT),
                    "restricted",
                    false,
                    success,
                    truncate(errorMessage, 4096),
                    contextJson));
            metrics.auditWriteSucceeded();
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditTrailService.java:105", e);
            metrics.auditWriteFailed();
            LOG.warn(
                    "Audit trail persistence failed for action={} resourceType={}: {}",
                    action,
                    resourceType,
                    e.toString());
        }
    }

    /** Capture bounded, credential-free request metadata before handing it to the audit worker. */
    AuditRecord prepareDataPlane(
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            boolean success,
            String errorMessage,
            JsonNode context)
            throws Exception {
        Principal principal = request.principal();
        return new AuditRecord(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                correlationId(request),
                action,
                resourceType,
                resourceId,
                resourceName,
                principal == null ? null : principal.subject(),
                null,
                singleTeam(principal),
                clientIp(request),
                truncate(request.header("user-agent"), 2048),
                truncate(request.path(), 8192),
                truncate(request.method(), 32),
                principal == null || principal.credentialType() == null
                        ? null
                        : principal.credentialType().name().toLowerCase(Locale.ROOT),
                "restricted",
                false,
                success,
                truncate(errorMessage, 4096),
                serializedContext(enrichActorContext(context, principal)));
    }

    /** Resolve the email once on the worker so retries keep the exact same record. */
    AuditRecord enrichDataPlane(AuditRecord r) {
        return new AuditRecord(
                r.id(),
                r.timestamp(),
                r.correlationId(),
                r.action(),
                r.resourceType(),
                r.resourceId(),
                r.resourceName(),
                r.userId(),
                resolveEmail(r.userId()),
                r.teamId(),
                r.clientIp(),
                r.userAgent(),
                r.requestPath(),
                r.requestMethod(),
                r.authMethod(),
                r.dataClassification(),
                r.requiresReview(),
                r.success(),
                r.errorMessage(),
                r.contextJson());
    }

    /** Runs only on the data-plane audit worker; management logging keeps its existing behavior. */
    boolean persistDataPlane(AuditRecord r) {
        try {
            store.append(r);
            metrics.auditWriteSucceeded();
            return true;
        } catch (Exception failure) {
            // An INSERT can commit before its acknowledgement is lost. The same event ID
            // is reused on retry; accept a duplicate only when the stored record matches.
            if (duplicateKey(failure)) {
                try {
                    if (store.get(r.id()).filter(r::equals).isPresent()) {
                        metrics.auditWriteSucceeded();
                        return true;
                    }
                } catch (Exception unavailable) {
                    // A failed readback is not proof that the write committed.
                }
            }
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditTrailService.java:179", failure);
            metrics.auditWriteFailed();
            LOG.warn(
                    "Data-plane audit persistence failed: {}",
                    failure.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean duplicateKey(Throwable failure) {
        var pending = new java.util.ArrayDeque<Throwable>();
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        while (!pending.isEmpty() && seen.size() < 128) {
            var current = pending.removeFirst();
            if (!seen.add(current)) continue;
            if (current instanceof java.sql.SQLException sql) {
                if ("23505".equals(sql.getSQLState()) || sql.getErrorCode() == 1062) return true;
                if (sql.getNextException() != null) pending.add(sql.getNextException());
            }
            if (current.getCause() != null) pending.add(current.getCause());
        }
        return false;
    }

    void dataPlaneDropped() {
        metrics.auditDataPlaneDropped();
    }

    void securityDropped() {
        metrics.auditSecurityDropped();
    }

    public static ObjectNode context() {
        return JSON.createObjectNode();
    }

    static JsonNode sanitizeContext(JsonNode context) {
        return sanitize(context, 0);
    }

    /**
     * Adds a reserved, authoritative actor chain before the existing sanitizer/fingerprint path.
     * Caller-provided _actor data is always replaced; permissions and bearer material are never included.
     */
    static JsonNode enrichActorContext(JsonNode context, Principal principal) {
        if (principal == null || !principal.authenticated()) return context;
        ObjectNode result;
        if (context instanceof ObjectNode object) {
            result = object.deepCopy();
        } else {
            result = JSON.createObjectNode();
            if (context != null && !context.isNull()) result.set("details", context.deepCopy());
        }

        ObjectNode actor = result.putObject("_actor");
        if (principal.subject() != null && !principal.subject().isBlank()) actor.put("subject", principal.subject());
        if (principal.credentialType() != null) {
            actor.put("credential_type", principal.credentialType().name().toLowerCase(Locale.ROOT));
        }
        actor.put("delegated", principal.delegatedWorkload());

        if (principal.userIdentity() != null) {
            var user = principal.userIdentity();
            ObjectNode node = actor.putObject("user");
            node.put("id", user.id());
            putOptional(node, "username", user.username());
            putOptional(node, "email", user.email());
            putOptional(node, "display_name", user.displayName());
        }
        if (principal.workloadIdentity() != null) {
            var workload = principal.workloadIdentity();
            ObjectNode node = actor.putObject("workload");
            node.put("id", workload.id());
            node.put("kind", workload.kind().name().toLowerCase(Locale.ROOT));
            putOptional(node, "name", workload.name());
        }

        if (principal.teams() == null) {
            actor.put("team_scope", "all");
        } else {
            actor.put("team_scope", "restricted");
            ArrayNode teams = actor.putArray("team_ids");
            ArrayList<String> sorted = new ArrayList<>(principal.teams());
            sorted.sort(Comparator.naturalOrder());
            sorted.forEach(teams::add);
        }
        return result;
    }

    private static JsonNode sanitize(JsonNode value, int depth) {
        if (value == null || value.isNull()) return JSON.nullNode();
        if (depth >= MAX_CONTEXT_DEPTH) return StringNode.valueOf("[TRUNCATED_DEPTH]");
        if (value.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            value.properties().iterator().forEachRemaining(entry -> {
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
        if (value.isTextual()) return StringNode.valueOf(truncate(value.asText(), MAX_CONTEXT_STRING));
        return value.deepCopy();
    }

    private static String serializedContext(JsonNode context) throws Exception {
        if (context == null || context.isNull()) return null;
        String encoded = JSON.writeValueAsString(sanitizeContext(context));
        if (encoded.length() <= MAX_CONTEXT_JSON) return encoded;
        ObjectNode summary = JSON.createObjectNode();
        summary.put("truncated", true);
        summary.put("reason", "audit context exceeded maximum serialized size");
        summary.put("original_characters", encoded.length());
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditTrailService.java:302", e);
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
            return inet.getAddress() == null
                    ? inet.getHostString()
                    : inet.getAddress().getHostAddress();
        }
        return request.remoteAddress() == null
                ? null
                : truncate(request.remoteAddress().toString(), 255);
    }

    private static String singleTeam(Principal principal) {
        if (principal == null || principal.teams() == null || principal.teams().size() != 1) return null;
        return principal.teams().iterator().next();
    }

    private static void putOptional(ObjectNode node, String name, String value) {
        if (value != null && !value.isBlank()) node.put(name, value);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) return value;
        return value.substring(0, max);
    }
}
