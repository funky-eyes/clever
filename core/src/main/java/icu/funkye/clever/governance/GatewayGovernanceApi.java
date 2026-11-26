package icu.funkye.clever.governance;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ConcurrentModificationException;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/** Versioned control plane for distributed Gateway resilience and header policy. */
public final class GatewayGovernanceApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final RegistryStore gateways;
    private final GatewayGovernanceStore store;
    private final AuditTrailService audit;
    private final GatewayGovernanceService governance;

    public GatewayGovernanceApi(
            AuthService auth, RegistryStore gateways, GatewayGovernanceStore store, AuditTrailService audit) {
        this(auth, gateways, store, audit, null);
    }

    public GatewayGovernanceApi(
            AuthService auth,
            RegistryStore gateways,
            GatewayGovernanceStore store,
            AuditTrailService audit,
            GatewayGovernanceService governance) {
        this.auth = java.util.Objects.requireNonNull(auth, "auth");
        this.gateways = java.util.Objects.requireNonNull(gateways, "gateways");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.audit = audit;
        this.governance = governance;
    }

    public void register(Router router) {
        router.get("/v1/gateway-policies/{id}", ApiSecurity.globalPermission(auth, "plugins.read", this::get));
        router.put(
                "/v1/gateway-policies/{id}/circuit-breaker",
                ApiSecurity.globalPermission(
                        auth,
                        "plugins.update",
                        request -> audited(
                                request,
                                AuditAction.UPDATE,
                                "gateway_circuit_breaker",
                                "plugins.update",
                                this::saveCircuitBreaker)));
        router.delete(
                "/v1/gateway-policies/{id}/circuit-breaker",
                ApiSecurity.globalPermission(
                        auth,
                        "plugins.update",
                        request -> audited(
                                request,
                                AuditAction.DELETE,
                                "gateway_circuit_breaker",
                                "plugins.update",
                                this::deleteCircuitBreaker)));
        router.get(
                "/v1/gateway-policies/{id}/circuit-breaker/status",
                ApiSecurity.globalPermission(auth, "plugins.read", this::circuitStatus));
        router.post(
                "/v1/gateway-policies/{id}/circuit-breaker/reset",
                ApiSecurity.globalPermission(
                        auth,
                        "plugins.update",
                        request -> audited(
                                request,
                                AuditAction.UPDATE,
                                "gateway_circuit_breaker",
                                "plugins.update",
                                this::resetCircuit)));
        router.put(
                "/v1/gateway-policies/{id}/headers",
                ApiSecurity.globalPermission(
                        auth,
                        "plugins.update",
                        request -> audited(
                                request,
                                AuditAction.UPDATE,
                                "gateway_header_policy",
                                "plugins.update",
                                this::saveHeaders)));
        router.delete(
                "/v1/gateway-policies/{id}/headers",
                ApiSecurity.globalPermission(
                        auth,
                        "plugins.update",
                        request -> audited(
                                request,
                                AuditAction.DELETE,
                                "gateway_header_policy",
                                "plugins.update",
                                this::deleteHeaders)));
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        ObjectNode body = JSON.createObjectNode();
        body.put("gateway_id", gatewayId);
        Optional<GatewayGovernanceStore.CircuitBreakerPolicy> circuit = store.circuitBreakerPolicy(gatewayId);
        if (circuit.isPresent()) body.set("circuit_breaker", circuitJson(circuit.get()));
        else body.putNull("circuit_breaker");
        Optional<GatewayGovernanceStore.HeaderPolicy> headers = store.headerPolicy(gatewayId);
        if (headers.isPresent()) body.set("headers", headerJson(headers.get()));
        else body.putNull("headers");
        body.set("circuit_state", stateJson(gatewayId));
        return GatewayResponse.json(200, body.toString());
    }

    private GatewayResponse saveCircuitBreaker(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        ObjectNode body = objectBody(request);
        GatewayGovernanceStore.CircuitBreakerPolicy defaults =
                GatewayGovernanceStore.CircuitBreakerPolicy.defaults(gatewayId);
        GatewayGovernanceStore.CircuitBreakerPolicy current =
                store.circuitBreakerPolicy(gatewayId).orElse(defaults);
        GatewayGovernanceStore.CircuitBreakerPolicy desired = new GatewayGovernanceStore.CircuitBreakerPolicy(
                gatewayId,
                booleanValue(body, "enabled", current.enabled()),
                intValue(body, "failure_threshold", current.failureThreshold()),
                intValue(body, "success_threshold", current.successThreshold()),
                intValue(body, "open_seconds", current.openSeconds()),
                intValue(body, "half_open_max_probes", current.halfOpenMaxProbes()),
                0L,
                0L);
        try {
            GatewayGovernanceStore.CircuitBreakerPolicy saved =
                    store.saveCircuitBreakerPolicy(desired, nullableLong(body, "version"));
            return GatewayResponse.json(200, circuitJson(saved).toString());
        } catch (ConcurrentModificationException conflict) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/governance/GatewayGovernanceApi.java:147", conflict);
            return ApiSecurity.error(409, conflict.getMessage());
        }
    }

    private GatewayResponse deleteCircuitBreaker(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        try {
            boolean deleted = store.deleteCircuitBreakerPolicy(gatewayId, queryVersion(request));
            return deleted
                    ? GatewayResponse.json(200, "{\"deleted\":true}")
                    : ApiSecurity.error(404, "Circuit-breaker policy not found");
        } catch (ConcurrentModificationException conflict) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/governance/GatewayGovernanceApi.java:161", conflict);
            return ApiSecurity.error(409, conflict.getMessage());
        }
    }

    private GatewayResponse circuitStatus(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        return GatewayResponse.json(200, stateJson(gatewayId).toString());
    }

    private GatewayResponse resetCircuit(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        if (governance != null && governance.localEnabled()) governance.resetLocalCircuit(gatewayId);
        else store.resetCircuit(gatewayId, System.currentTimeMillis());
        return GatewayResponse.json(200, stateJson(gatewayId).toString());
    }

    private ObjectNode stateJson(String gatewayId) throws Exception {
        boolean local = governance != null && governance.localEnabled();
        ObjectNode result =
                circuitStateJson(local ? governance.localCircuitSnapshot(gatewayId) : store.circuitSnapshot(gatewayId));
        if (local) result.put("scope", "replica");
        return result;
    }

    private GatewayResponse saveHeaders(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        ObjectNode body = objectBody(request);
        Set<String> passthrough = headerSet(body.get("passthrough_headers"), true);
        Set<String> remove = headerSet(body.get("remove_headers"), false);
        GatewayGovernanceStore.HeaderPolicy desired =
                new GatewayGovernanceStore.HeaderPolicy(gatewayId, passthrough, remove, 0L, 0L);
        try {
            GatewayGovernanceStore.HeaderPolicy saved = store.saveHeaderPolicy(desired, nullableLong(body, "version"));
            return GatewayResponse.json(200, headerJson(saved).toString());
        } catch (ConcurrentModificationException conflict) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/governance/GatewayGovernanceApi.java:198", conflict);
            return ApiSecurity.error(409, conflict.getMessage());
        }
    }

    private GatewayResponse deleteHeaders(GatewayRequest request) throws Exception {
        String gatewayId = requireGateway(request);
        try {
            boolean deleted = store.deleteHeaderPolicy(gatewayId, queryVersion(request));
            return deleted
                    ? GatewayResponse.json(200, "{\"deleted\":true}")
                    : ApiSecurity.error(404, "Header policy not found");
        } catch (ConcurrentModificationException conflict) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/governance/GatewayGovernanceApi.java:212", conflict);
            return ApiSecurity.error(409, conflict.getMessage());
        }
    }

    private GatewayResponse audited(
            GatewayRequest request, AuditAction action, String type, String permission, Handler handler)
            throws Exception {
        GatewayResponse response = handler.handle(request);
        ManagementAuditSupport.record(audit, request, action, type, permission, response);
        return response;
    }

    private String requireGateway(GatewayRequest request) throws Exception {
        String id = request.pathParam("id");
        if (id == null || id.isBlank() || id.length() > 128) throw new IllegalArgumentException("Invalid Gateway id");
        if (gateways.getGateway(id).isEmpty()) throw new IllegalArgumentException("Gateway not found: " + id);
        return id;
    }

    private static ObjectNode circuitJson(GatewayGovernanceStore.CircuitBreakerPolicy policy) {
        ObjectNode node = JSON.createObjectNode();
        node.put("gateway_id", policy.gatewayId());
        node.put("enabled", policy.enabled());
        node.put("failure_threshold", policy.failureThreshold());
        node.put("success_threshold", policy.successThreshold());
        node.put("open_seconds", policy.openSeconds());
        node.put("half_open_max_probes", policy.halfOpenMaxProbes());
        node.put("version", policy.version());
        node.put("updated_at", policy.updatedAt());
        return node;
    }

    private static ObjectNode headerJson(GatewayGovernanceStore.HeaderPolicy policy) {
        ObjectNode node = JSON.createObjectNode();
        node.put("gateway_id", policy.gatewayId());
        ArrayNode passthrough = node.putArray("passthrough_headers");
        policy.passthroughHeaders().stream().sorted().forEach(passthrough::add);
        ArrayNode remove = node.putArray("remove_headers");
        policy.removeHeaders().stream().sorted().forEach(remove::add);
        node.put("version", policy.version());
        node.put("updated_at", policy.updatedAt());
        return node;
    }

    private static ObjectNode circuitStateJson(GatewayGovernanceStore.CircuitSnapshot state) {
        ObjectNode node = JSON.createObjectNode();
        node.put("gateway_id", state.gatewayId());
        node.put("state", state.state().name().toLowerCase(java.util.Locale.ROOT));
        node.put("consecutive_failures", state.consecutiveFailures());
        node.put("half_open_successes", state.halfOpenSuccesses());
        node.put("half_open_probes", state.halfOpenProbes());
        node.put("open_until", state.openUntilEpochMillis());
        node.put("updated_at", state.updatedAt());
        return node;
    }

    private static Set<String> headerSet(JsonNode node, boolean passthrough) {
        if (node == null || node.isNull()) return Set.of();
        if (!node.isArray()) throw new IllegalArgumentException("header policy values must be arrays");
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) throw new IllegalArgumentException("header names must be strings");
            String value = item.asText().trim().toLowerCase(java.util.Locale.ROOT);
            if (value.isEmpty()) continue;
            if (passthrough && GatewayGovernanceService.protectedHeader(value)) {
                throw new IllegalArgumentException("protected header cannot be passed through: " + value);
            }
            out.add(value);
        }
        return Set.copyOf(out);
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) body;
    }

    private static boolean booleanValue(JsonNode body, String field, boolean fallback) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.booleanValue();
    }

    private static int intValue(JsonNode body, String field, int fallback) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        return value.intValue();
    }

    private static Long nullableLong(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.canConvertToLong()) throw new IllegalArgumentException(field + " must be an integer");
        return value.longValue();
    }

    private static Long queryVersion(GatewayRequest request) {
        String value = request.queryParam("version");
        if (value == null || value.isBlank()) return null;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/governance/GatewayGovernanceApi.java:319", e);
            throw new IllegalArgumentException("version must be an integer");
        }
    }

    @FunctionalInterface
    private interface Handler {
        GatewayResponse handle(GatewayRequest request) throws Exception;
    }
}
