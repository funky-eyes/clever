package icu.funkye.clever.a2a;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.ExpectedVersionQuery;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** ContextForge v1.0.7-compatible A2A registration and invocation surface. */
public final class A2AManagementApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    // Parse every A2A JSON request strictly so duplicate fields or trailing documents cannot
    // change endpoint, auth_config, visibility or other security-sensitive management settings.
    private static final ObjectReader STRICT_A2A_REQUEST = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private final A2AAgentStore store;
    private final AuthService auth;
    private final IdentityStore identities;
    private final A2AExecutor executor;
    private final UpstreamTargetPolicy targetPolicy;
    private final RegistryChangePublisher changes;
    private final AuditTrailService audit;
    private final icu.funkye.clever.audit.DataPlaneAuditService dataPlaneAudit;
    private final McpSnapshotAccess invocationSnapshots;

    public A2AManagementApi(
            A2AAgentStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            A2AExecutor executor,
            UpstreamTargetPolicy targetPolicy) {
        this(store, servers, auth, identities, executor, targetPolicy, null, null);
    }

    public A2AManagementApi(
            A2AAgentStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            A2AExecutor executor,
            UpstreamTargetPolicy targetPolicy,
            RegistryChangePublisher changes) {
        this(store, servers, auth, identities, executor, targetPolicy, changes, null);
    }

    public A2AManagementApi(
            A2AAgentStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            A2AExecutor executor,
            UpstreamTargetPolicy targetPolicy,
            RegistryChangePublisher changes,
            AuditTrailService audit) {
        this(store, servers, auth, identities, executor, targetPolicy, changes, audit, null);
    }

    public A2AManagementApi(
            A2AAgentStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            A2AExecutor executor,
            UpstreamTargetPolicy targetPolicy,
            RegistryChangePublisher changes,
            AuditTrailService audit,
            icu.funkye.clever.audit.DataPlaneAuditService dataPlaneAudit) {
        this(store, servers, auth, identities, executor, targetPolicy, changes, audit, dataPlaneAudit, null);
    }

    public A2AManagementApi(
            A2AAgentStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            A2AExecutor executor,
            UpstreamTargetPolicy targetPolicy,
            RegistryChangePublisher changes,
            AuditTrailService audit,
            icu.funkye.clever.audit.DataPlaneAuditService dataPlaneAudit,
            McpSnapshotAccess invocationSnapshots) {
        this.store = store;
        this.auth = auth;
        this.identities = identities;
        this.executor = executor;
        this.targetPolicy = targetPolicy;
        this.changes = changes;
        this.audit = audit;
        this.dataPlaneAudit = dataPlaneAudit;
        this.invocationSnapshots = invocationSnapshots;
    }

    public void register(Router router) {
        register(router, SecurityAuditService.disabled());
    }

    public void register(Router router, SecurityAuditService securityAudit) {
        router.get("/a2a", secure("a2a.read", AuditAction.READ, "a2a_agent", this::list));
        router.post("/a2a", secure("a2a.create", AuditAction.CREATE, "a2a_agent", this::create));
        router.get("/a2a/{id}", secure("a2a.read", AuditAction.READ, "a2a_agent", this::get));
        router.put("/a2a/{id}", secure("a2a.update", AuditAction.UPDATE, "a2a_agent", this::update));
        router.delete("/a2a/{id}", secure("a2a.delete", AuditAction.DELETE, "a2a_agent", this::delete));
        router.post(
                "/a2a/{name}/invoke",
                secure("a2a.invoke", AuditAction.EXECUTE, "a2a_agent", true, this::invoke, securityAudit));
        router.post(
                "/a2a/{name}/jsonrpc",
                secure("a2a.invoke", AuditAction.EXECUTE, "a2a_agent", true, this::jsonrpc, securityAudit));
    }

    private GatewayHandler secure(
            String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return secure(
                permission,
                auditAction,
                resourceType,
                false,
                (request, snapshot) -> delegate.handle(request),
                SecurityAuditService.disabled());
    }

    @FunctionalInterface
    private interface InvocationHandler {
        GatewayResponse handle(GatewayRequest request, McpSnapshotAccess.View snapshot) throws Exception;
    }

    private GatewayHandler secure(
            String permission,
            AuditAction auditAction,
            String resourceType,
            boolean dataPlane,
            InvocationHandler delegate,
            SecurityAuditService securityAudit) {
        GatewayHandler secured = request -> {
            Principal principal;
            McpSnapshotAccess.View snapshot;
            try {
                snapshot = dataPlane ? invocationSnapshot(request) : null;
                principal = snapshot == null ? auth.authenticate(request) : snapshot.principal();
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:148", e);
                securityAudit.record(Operation.A2A, Outcome.CREDENTIAL_REJECTED);
                return unauthorized(e.getMessage()).withNoStore();
            } catch (SnapshotUnavailableException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error("A2A invocation snapshot authentication", e);
                return error(503, "Data-plane snapshot unavailable").withNoStore();
            }
            if (!principal.authenticated()) {
                securityAudit.record(Operation.A2A, Outcome.CREDENTIAL_REJECTED);
                return unauthorized("Authentication required").withNoStore();
            }
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                if (dataPlane) securityAudit.record(Operation.A2A, Outcome.ACCESS_DENIED);
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                recordAudit(authenticated, auditAction, resourceType, permission, denied, dataPlane);
                return denied.withNoStore();
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated, snapshot);
            } catch (AuthenticationStoreUnavailableException unavailable) {
                response = error(503, "Authentication store unavailable");
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:164", e);
                response = error(400, e.getMessage());
            } catch (IllegalStateException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:168", e);
                response = error(409, e.getMessage());
            } catch (SecurityException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:172", e);
                response = error(403, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:176", e);
                response = error(502, "A2A operation failed");
            }
            // Successful management mutations record their allowlisted projections at
            // the mutation site. Failures still use the ordinary audit path here.
            if (dataPlane || response.status() >= 400 || auditAction == AuditAction.READ)
                recordAudit(authenticated, auditAction, resourceType, permission, response, dataPlane);
            // A2A management listings are scoped by identity, and direct Agent
            // replies may include private task data. Neither belongs in a
            // browser or intermediary HTTP cache, including errors and denials.
            return response.withNoStore();
        };
        return dataPlane ? securityAudit.decisions(Operation.A2A, secured) : secured;
    }

    private McpSnapshotAccess.View invocationSnapshot(GatewayRequest request) throws Exception {
        if (invocationSnapshots == null) return null;
        try {
            return invocationSnapshots.current(request);
        } catch (AuthenticationException failure) {
            if (!failure.isOidcSnapshotTransition()) throw failure;
            // First-time provisioning and pending invitations require a JDBC transaction.
            return null;
        }
    }

    private void recordAudit(
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response,
            boolean dataPlane) {
        if (dataPlane) {
            if (dataPlaneAudit != null)
                ManagementAuditSupport.recordDataPlane(
                        dataPlaneAudit, request, action, resourceType, permission, response);
            else
                ManagementAuditSupport.recordLegacyDataPlane(
                        audit, request, action, resourceType, permission, response);
        } else if (action != AuditAction.READ || (audit != null && audit.managementReadsEnabled()))
            ManagementAuditSupport.record(audit, request, action, resourceType, permission, response);
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        boolean includeInactive = boolQuery(request, "include_inactive", false);
        String team = blank(request.queryParam("team_id"));
        Visibility visibility =
                request.queryParam("visibility") == null ? null : Visibility.parse(request.queryParam("visibility"));
        ArrayNode values = JSON.createArrayNode();
        for (A2AAgentRecord agent : store.list(includeInactive)) {
            if (team != null && !Objects.equals(team, agent.teamId())) continue;
            if (visibility != null && visibility != agent.visibility()) continue;
            if (PermissionPolicy.can(
                    request.principal(), "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())) {
                values.add(json(agent));
            }
        }
        return GatewayResponse.json(200, values.toString());
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        A2AAgentRecord agent = findByIdOrName(request.pathParam("id"));
        if (agent == null
                || !PermissionPolicy.can(
                        request.principal(), "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())) {
            return error(404, "A2A agent not found");
        }
        return GatewayResponse.json(200, json(agent).toString());
    }

    GatewayResponse create(GatewayRequest request) throws Exception {
        if (!hasJsonContentType(request)) return error(415, "Content-Type must be application/json");
        ObjectNode body = body(request);
        String name = required(body, "name");
        if (store.findByName(name).isPresent()) return error(409, "A2A agent name already exists: " + name);
        Scope scope = scope(request.principal(), body, null, null, null, "a2a.create");
        String endpoint = required(body, "endpoint_url");
        validateEndpoint(endpoint);
        String agentType = text(body, "agent_type", "jsonrpc").toLowerCase(Locale.ROOT);
        if (!Set.of("jsonrpc", "generic").contains(agentType))
            throw new IllegalArgumentException("Only jsonrpc/generic A2A agents are supported");
        String authType = nullable(body, "auth_type");
        JsonNode configuredAuth = authConfig(body);
        if (isNoAuth(authType) && configuredAuth != null) {
            throw new IllegalArgumentException("auth_config requires an enabled auth_type");
        }
        long now = System.currentTimeMillis();
        A2AAgentRecord candidate = new A2AAgentRecord(
                UUID.randomUUID().toString(),
                name,
                endpoint,
                agentType,
                text(body, "protocol_version", "1.0"),
                nullable(body, "description"),
                strings(body.get("passthrough_headers"), "passthrough_headers"),
                authType,
                configuredAuth,
                strings(body.get("tags"), "tags"),
                positiveLong(body.get("timeout_ms")),
                enabled(body, true),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                now,
                now,
                0);
        validateTransportConfiguration(candidate);
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        A2AAgentRecord created =
                transactionalNotification ? store.createAndEnqueueNotification(candidate) : store.create(candidate);
        if (!transactionalNotification) publishAgent(created);
        GatewayResponse response = GatewayResponse.json(201, json(created).toString());
        recordChange(request, AuditAction.CREATE, "a2a.create", response, null, candidate);
        return response;
    }

    GatewayResponse update(GatewayRequest request) throws Exception {
        A2AAgentRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null
                || !PermissionPolicy.can(
                        request.principal(),
                        "a2a.update",
                        existing.visibility(),
                        existing.teamId(),
                        existing.ownerId())) {
            return error(404, "A2A agent not found");
        }
        if (!hasJsonContentType(request)) return error(415, "Content-Type must be application/json");
        ObjectNode body = body(request);
        if (body.has("version")) {
            JsonNode suppliedVersion = body.get("version");
            if (suppliedVersion == null || !suppliedVersion.isIntegralNumber() || !suppliedVersion.canConvertToLong()) {
                throw new IllegalArgumentException("version must be an integer");
            }
            if (suppliedVersion.longValue() != existing.version()) {
                return error(409, "A2A agent version conflict");
            }
        }
        Scope scope = scope(
                request.principal(), body, existing.visibility(), existing.teamId(), existing.ownerId(), "a2a.update");
        String name = body.has("name") ? required(body, "name") : existing.name();
        Optional<A2AAgentRecord> collision = store.findByName(name);
        if (collision.isPresent() && !collision.get().id().equals(existing.id()))
            return error(409, "A2A agent name already exists: " + name);
        String endpoint = body.has("endpoint_url") ? required(body, "endpoint_url") : existing.endpointUrl();
        validateEndpoint(endpoint);
        String agentType =
                body.has("agent_type") ? required(body, "agent_type").toLowerCase(Locale.ROOT) : existing.agentType();
        if (!Set.of("jsonrpc", "generic").contains(agentType))
            throw new IllegalArgumentException("Only jsonrpc/generic A2A agents are supported");
        String authType = body.has("auth_type") ? nullable(body, "auth_type") : existing.authType();
        boolean credentialSupplied = body.has("auth_config") || body.has("auth_value");
        JsonNode suppliedConfig = credentialSupplied ? authConfig(body) : null;
        JsonNode effectiveConfig;
        if (isNoAuth(authType)) {
            // Switching to none must erase persisted secrets even when the request
            // does not mention auth_config; clean legacy no-auth rows on update too.
            if (suppliedConfig != null) {
                throw new IllegalArgumentException("auth_config requires an enabled auth_type");
            }
            effectiveConfig = null;
        } else if (credentialSupplied) {
            // Explicit null must not silently reuse an old secret.
            effectiveConfig = suppliedConfig;
        } else {
            if (!canonicalAuthType(authType).equals(canonicalAuthType(existing.authType()))) {
                throw new IllegalArgumentException("Changing auth_type requires new auth_config");
            }
            // Non-auth updates and equivalent spelling aliases retain the credential.
            effectiveConfig = existing.authConfig();
        }
        A2AAgentRecord candidate = new A2AAgentRecord(
                existing.id(),
                name,
                endpoint,
                agentType,
                body.has("protocol_version") ? text(body, "protocol_version", "1.0") : existing.protocolVersion(),
                body.has("description") ? nullable(body, "description") : existing.description(),
                body.has("passthrough_headers")
                        ? strings(body.get("passthrough_headers"), "passthrough_headers")
                        : existing.passthroughHeaders(),
                authType,
                effectiveConfig,
                body.has("tags") ? strings(body.get("tags"), "tags") : existing.tags(),
                body.has("timeout_ms") ? positiveLong(body.get("timeout_ms")) : existing.timeoutMs(),
                enabled(body, existing.enabled()),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        validateTransportConfiguration(candidate);
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        A2AAgentRecord updated = transactionalNotification
                ? store.updateAndEnqueueNotification(candidate, existing.version())
                : store.update(candidate, existing.version());
        if (!transactionalNotification) publishAgentUpdate(existing, updated);
        GatewayResponse response = GatewayResponse.json(200, json(updated).toString());
        recordChange(request, AuditAction.UPDATE, "a2a.update", response, existing, candidate);
        return response;
    }

    private GatewayResponse delete(GatewayRequest request) throws Exception {
        A2AAgentRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null
                || !PermissionPolicy.can(
                        request.principal(),
                        "a2a.delete",
                        existing.visibility(),
                        existing.teamId(),
                        existing.ownerId())) {
            return error(404, "A2A agent not found");
        }
        var expected = ExpectedVersionQuery.parse(request);
        if (expected.isPresent()) {
            // The interface default is read-then-delete and cannot honor this precondition atomically.
            if (!(store instanceof JdbcA2AAgentStore jdbc) || !jdbc.supportsAuthoritativeVersionedDelete())
                return error(503, "Versioned A2A delete unavailable");
            if (expected.getAsLong() != existing.version()) return error(409, "A2A agent version conflict");
        }
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        boolean deleted = transactionalNotification
                ? store.deleteIfVersionAndEnqueueNotification(existing)
                : store.deleteIfVersion(existing.id(), existing.version());
        if (!deleted) {
            if (expected.isPresent()) {
                A2AAgentRecord current = store.get(existing.id()).orElse(null);
                if (current != null
                        && PermissionPolicy.can(
                                request.principal(),
                                "a2a.delete",
                                current.visibility(),
                                current.teamId(),
                                current.ownerId())) return error(409, "A2A agent version conflict");
            }
            return error(404, "A2A agent not found");
        }
        if (!transactionalNotification) publishAgent(existing);
        GatewayResponse response = GatewayResponse.json(
                200,
                JSON.createObjectNode()
                        .put("message", "A2A agent deleted successfully")
                        .toString());
        recordChange(request, AuditAction.DELETE, "a2a.delete", response, existing, null);
        return response;
    }

    private void recordChange(
            GatewayRequest request,
            AuditAction action,
            String permission,
            GatewayResponse response,
            A2AAgentRecord before,
            A2AAgentRecord after) {
        if (audit == null) return;
        try {
            ObjectNode change = JSON.createObjectNode();
            if (before != null) change.set("before", auditProjection(before));
            if (after != null) change.set("after", auditProjection(after));
            if (before != null && after != null)
                change.put("tracked_fields_changed", !auditProjection(before).equals(auditProjection(after)));
            ManagementAuditSupport.record(audit, request, action, "a2a_agent", permission, response, change);
        } catch (Exception failure) {
            // Audit preparation must never turn a completed mutation into an error.
            icu.funkye.clever.logging.CaughtExceptionLogger.error("A2A management audit preparation", failure);
        }
    }

    private static ObjectNode auditProjection(A2AAgentRecord agent) {
        ObjectNode result = JSON.createObjectNode();
        result.put("enabled", agent.enabled());
        if (agent.visibility() != null)
            result.put("visibility", agent.visibility().name().toLowerCase(Locale.ROOT));
        if (agent.timeoutMs() != null) result.put("timeout_ms", agent.timeoutMs());
        else result.putNull("timeout_ms");
        return result;
    }

    GatewayResponse invoke(GatewayRequest request) throws Exception {
        return invoke(request, null);
    }

    private GatewayResponse invoke(GatewayRequest request, McpSnapshotAccess.View snapshot) throws Exception {
        A2AAgentRecord agent = invokable(request, snapshot);
        if (agent == null) return error(404, "A2A agent not found");
        if (!hasJsonContentType(request)) return error(415, "Content-Type must be application/json");
        JsonNode body = parseInvokeBody(request.body());
        try {
            return executor.invokeEnvelope(
                    agent, body, request, () -> requireCurrentInvocation(agent, request, snapshot));
        } catch (A2ARegistrationChangedException changed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:407", changed);
            return error(409, changed.getMessage());
        } catch (AuthenticationStoreUnavailableException unavailable) {
            return error(503, "Authentication store unavailable");
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error("A2A invoke dispatch snapshot", unavailable);
            return error(503, "Data-plane snapshot unavailable");
        }
    }

    GatewayResponse jsonrpc(GatewayRequest request) throws Exception {
        return jsonrpc(request, null);
    }

    private GatewayResponse jsonrpc(GatewayRequest request, McpSnapshotAccess.View snapshot) throws Exception {
        A2AAgentRecord agent = invokable(request, snapshot);
        if (agent == null)
            return jsonRpcError(404, -32001, "A2A Agent not found with name: " + request.pathParam("name"), null);
        if (!hasJsonContentType(request)) {
            return jsonRpcError(415, -32600, "Content-Type must be application/json", null);
        }
        JsonNode body;
        try {
            body = parseJsonRpcBody(request.body());
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:424", e);
            return jsonRpcError(400, -32700, "Parse error", null);
        }
        try {
            return executor.invokeJsonRpc(
                    agent, body, request, null, () -> requireCurrentInvocation(agent, request, snapshot));
        } catch (A2ARegistrationChangedException changed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:431", changed);
            return jsonRpcError(409, -32003, changed.getMessage(), body == null ? null : body.get("id"));
        } catch (AuthenticationStoreUnavailableException unavailable) {
            return jsonRpcError(503, -32603, "Authentication store unavailable", body.get("id"));
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error("A2A JSON-RPC dispatch snapshot", unavailable);
            return jsonRpcError(503, -32603, "Data-plane snapshot unavailable", body.get("id"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:435", e);
            return jsonRpcError(400, -32600, e.getMessage(), body == null ? null : body.get("id"));
        }
    }

    private void requireCurrentInvocation(
            A2AAgentRecord resolved, GatewayRequest request, McpSnapshotAccess.View snapshot) throws Exception {
        if (snapshot == null) {
            if (!A2ARegistrationFence.matches(store, resolved, request.principal())) {
                throw new A2ARegistrationChangedException();
            }
            return;
        }
        McpSnapshotAccess.View current;
        try {
            current = invocationSnapshots.current(request, snapshot);
        } catch (AuthenticationException revoked) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error("A2A dispatch snapshot authentication", revoked);
            if (!revoked.isOidcSnapshotTransition()) SecurityAuditService.localDecision(Outcome.CREDENTIAL_REJECTED);
            throw new A2ARegistrationChangedException();
        }
        var registration = current.snapshot()
                .catalog()
                .discovery()
                .agentByIdOrName(request.pathParam("name"))
                .orElse(null);
        if (!A2ARegistrationFence.matchesRegistration(resolved, registration, current.principal())) {
            throw new A2ARegistrationChangedException();
        }
    }

    private static final class A2ARegistrationChangedException extends IllegalStateException {
        A2ARegistrationChangedException() {
            super("A2A agent changed during invocation");
        }
    }

    private A2AAgentRecord invokable(GatewayRequest request, McpSnapshotAccess.View snapshot) throws Exception {
        String selector = request.pathParam("name");
        A2AAgentRecord agent = snapshot == null
                ? findByIdOrName(selector)
                : snapshot.snapshot()
                        .catalog()
                        .discovery()
                        .agentByIdOrName(selector)
                        .orElse(null);
        if (agent == null || !agent.enabled()) return null;
        if (!PermissionPolicy.can(
                request.principal(), "a2a.invoke", agent.visibility(), agent.teamId(), agent.ownerId())) {
            SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
            return null;
        }
        return agent;
    }

    private A2AAgentRecord findByIdOrName(String value) throws Exception {
        Optional<A2AAgentRecord> byId = store.get(value);
        return byId.isPresent() ? byId.get() : store.findByName(value).orElse(null);
    }

    private Scope scope(
            Principal principal,
            ObjectNode body,
            Visibility current,
            String currentTeam,
            String currentOwner,
            String permission)
            throws Exception {
        Visibility visibility;
        if (body.has("visibility")) {
            JsonNode suppliedVisibility = body.get("visibility");
            if (suppliedVisibility == null || !suppliedVisibility.isTextual()) {
                throw new IllegalArgumentException("visibility must be a string");
            }
            visibility = Visibility.parse(suppliedVisibility.textValue());
        } else {
            visibility = current == null ? Visibility.PUBLIC : current;
        }
        String teamId = body.has("team_id") ? nullable(body, "team_id") : currentTeam;
        String ownerId = body.has("owner_id") || body.has("owner_email") ? owner(body, currentOwner) : currentOwner;
        if (visibility == Visibility.PRIVATE && ownerId == null) ownerId = principal.subject();
        if (current == null && visibility == Visibility.PRIVATE && ownerId == null) ownerId = principal.subject();
        ServerRegistryService.validateScope(visibility, teamId, ownerId);
        PermissionPolicy.requireForTarget(principal, permission, visibility, teamId, ownerId);
        return new Scope(visibility, teamId, ownerId);
    }

    private String owner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullable(body, "owner_id");
        if (body.has("owner_email")) {
            String value = nullable(body, "owner_email");
            if (value == null) return null;
            return identities
                    .findUserByLogin(value)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    private void validateEndpoint(String endpoint) {
        targetPolicy.validate(endpoint);
    }

    private void publishAgentUpdate(A2AAgentRecord before, A2AAgentRecord after) {
        if (scopeChanged(before, after)) publishAgent(before);
        publishAgent(after);
    }

    private static boolean scopeChanged(A2AAgentRecord before, A2AAgentRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private void publishAgent(A2AAgentRecord agent) {
        if (changes == null) return;
        try {
            changes.a2aAgentChanged(agent);
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:527", ignored);
        }
    }

    private ObjectNode json(A2AAgentRecord a) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", a.id());
        node.put("name", a.name());
        node.put("endpoint_url", a.endpointUrl());
        node.put("agent_type", a.agentType());
        node.put("protocol_version", a.protocolVersion());
        if (a.description() == null) node.putNull("description");
        else node.put("description", a.description());
        node.set("passthrough_headers", JSON.valueToTree(a.passthroughHeaders()));
        if (a.authType() == null) node.putNull("auth_type");
        else node.put("auth_type", a.authType());
        node.put(
                "auth_configured",
                a.authConfig() != null
                        && !a.authConfig().isNull()
                        && !a.authConfig().isEmpty());
        node.set("tags", JSON.valueToTree(a.tags()));
        if (a.timeoutMs() == null) node.putNull("timeout_ms");
        else node.put("timeout_ms", a.timeoutMs());
        node.put("enabled", a.enabled());
        node.put("is_active", a.enabled());
        node.put("visibility", a.visibility().wireValue());
        if (a.teamId() == null) node.putNull("team_id");
        else node.put("team_id", a.teamId());
        if (a.ownerId() == null) {
            node.putNull("owner_id");
            node.putNull("owner_email");
        } else {
            node.put("owner_id", a.ownerId());
            Optional<UserRecord> owner = identities.findUserById(a.ownerId());
            if (owner.isPresent() && owner.get().email() != null)
                node.put("owner_email", owner.get().email());
            else node.putNull("owner_email");
        }
        node.put("created_at", a.createdAt());
        node.put("updated_at", a.updatedAt());
        node.put("version", a.version());
        return node;
    }

    /**
     * Reject invalid wire-format settings at registration time rather than
     * persisting a record which fails when the first real A2A request is made.
     * Historical records remain readable without a storage migration.
     */
    private static void validateTransportConfiguration(A2AAgentRecord agent) {
        A2AExecutor.validateConfiguredAuth(agent);
        String version =
                agent.protocolVersion() == null ? "" : agent.protocolVersion().trim();
        if (version.length() > 32 || !version.matches("(?i)v?[0-9]+(?:\\.[0-9]+){0,2}")) {
            throw new IllegalArgumentException("protocol_version must be a numeric A2A version");
        }
        String numeric = version.charAt(0) == 'v' || version.charAt(0) == 'V' ? version.substring(1) : version;
        int dot = numeric.indexOf('.');
        try {
            Integer.parseInt(dot < 0 ? numeric : numeric.substring(0, dot));
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:590", e);
            throw new IllegalArgumentException("protocol_version major number is too large", e);
        }
        for (String header : agent.passthroughHeaders()) {
            if (!isHttpFieldName(header)) {
                throw new IllegalArgumentException("A2A passthrough header name is invalid");
            }
        }
    }

    /** RFC 9110 field-name token grammar (including the ASCII backtick). */
    private static boolean isHttpFieldName(String header) {
        if (header == null || header.isEmpty()) return false;
        for (int i = 0; i < header.length(); i++) {
            char ch = header.charAt(i);
            if ((ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == 0x60
                    || "!#$%&'*+-.^_|~".indexOf(ch) >= 0) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static String canonicalAuthType(String authType) {
        if (authType == null || authType.isBlank()) return "none";
        String value = authType.trim().toLowerCase(Locale.ROOT);
        return "apikey".equals(value) ? "api_key" : value;
    }

    private static boolean isNoAuth(String authType) {
        return "none".equals(canonicalAuthType(authType));
    }

    private static JsonNode authConfig(ObjectNode body) {
        if (body.has("auth_config") && body.has("auth_value")) {
            throw new IllegalArgumentException("auth_config and auth_value are mutually exclusive");
        }
        JsonNode value = body.has("auth_config") ? body.get("auth_config") : body.get("auth_value");
        if (value == null || value.isNull()) return null;
        if (value.isObject()) return value.deepCopy();
        if (!value.isTextual()) {
            throw new IllegalArgumentException("auth_config must be an object or string");
        }
        ObjectNode wrapped = JSON.createObjectNode();
        wrapped.put("value", value.textValue());
        return wrapped;
    }

    private static boolean hasJsonContentType(GatewayRequest request) {
        List<String> values = request.headerValues("content-type");
        if (values.size() != 1 || values.getFirst() == null) return false;
        return JsonContentType.matches(values.getFirst());
    }

    // A missing/empty document, duplicate members and trailing tokens are parse errors.
    // The caller chooses its public error envelope; never echo an ambiguous request ID.
    static JsonNode parseJsonRpcBody(byte[] bytes) throws IOException {
        // RFC 8259 requires UTF-8 for JSON exchanged across systems.
        // Jackson's byte-array entry point auto-detects UTF-16/UTF-32 and
        // accepts them even for application/json. Force a reporting UTF-8
        // decoder on the streaming Reader path instead, without allocating
        // a second full-size String or weakening duplicate/trailing guards.
        try (Reader utf8 = new InputStreamReader(
                new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            JsonNode parsed = STRICT_A2A_REQUEST.readValue(utf8);
            if (parsed == null) throw new IOException("A2A JSON request body is empty");
            return parsed;
        } catch (tools.jackson.core.JacksonException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:667", invalid);
            throw new IOException("Invalid A2A JSON", invalid);
        }
    }

    // Simplified invokes return HTTP 400 rather than treating client JSON errors as upstream 502.
    static JsonNode parseInvokeBody(byte[] bytes) {
        try {
            return parseJsonRpcBody(bytes);
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:678", e);
            throw new IllegalArgumentException("A2A invoke body must be valid JSON", e);
        }
    }

    static ObjectNode parseManagementBody(byte[] bytes) {
        final JsonNode parsed;
        try {
            parsed = parseJsonRpcBody(bytes);
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/a2a/A2AManagementApi.java:689", e);
            throw new IllegalArgumentException("A2A management body must be valid JSON", e);
        }
        if (!(parsed instanceof ObjectNode object)) {
            throw new IllegalArgumentException("JSON object body required");
        }
        return object;
    }

    private static ObjectNode body(GatewayRequest request) {
        return parseManagementBody(request.body());
    }

    private static String required(ObjectNode b, String f) {
        String value = nullable(b, f);
        if (value == null) throw new IllegalArgumentException(f + " is required");
        return value;
    }

    private static String nullable(ObjectNode b, String f) {
        JsonNode value = b.get(f);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(f + " must be a string");
        String text = value.textValue();
        return text.isBlank() ? null : text;
    }

    private static String text(ObjectNode b, String f, String d) {
        String v = nullable(b, f);
        return v == null ? d : v;
    }
    /** One activation contract for create and update, including the legacy is_active alias. */
    private static boolean enabled(ObjectNode body, boolean defaultValue) {
        JsonNode explicitEnabled = body.get("enabled");
        JsonNode legacyActive = body.get("is_active");
        if (explicitEnabled != null && !explicitEnabled.isBoolean()) {
            throw new IllegalArgumentException("enabled must be boolean");
        }
        if (legacyActive != null && !legacyActive.isBoolean()) {
            throw new IllegalArgumentException("is_active must be boolean");
        }
        if (explicitEnabled != null
                && legacyActive != null
                && explicitEnabled.booleanValue() != legacyActive.booleanValue()) {
            throw new IllegalArgumentException("enabled and is_active must agree");
        }
        if (explicitEnabled != null) return explicitEnabled.booleanValue();
        if (legacyActive != null) return legacyActive.booleanValue();
        return defaultValue;
    }

    private static Long positiveLong(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new IllegalArgumentException("timeout_ms must be a positive integer");
        }
        return value.longValue();
    }

    private static List<String> strings(JsonNode v, String f) {
        if (v == null || v.isNull()) return List.of();
        if (!v.isArray()) throw new IllegalArgumentException(f + " must be an array");
        ArrayList<String> out = new ArrayList<>();
        for (JsonNode n : v) {
            if (!n.isTextual() || n.asText().isBlank())
                throw new IllegalArgumentException(f + " must contain non-empty strings");
            out.add(n.asText().trim());
        }
        return List.copyOf(out);
    }

    private static boolean boolQuery(GatewayRequest r, String f, boolean d) {
        String v = r.queryParam(f);
        return v == null ? d : Boolean.parseBoolean(v);
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static GatewayResponse error(int s, String m) {
        return GatewayResponse.json(
                s,
                JSON.createObjectNode().put("detail", m == null ? "error" : m).toString());
    }

    private static GatewayResponse unauthorized(String m) {
        ObjectNode b = JSON.createObjectNode().put("detail", m == null ? "Unauthorized" : m);
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-management\""),
                b.toString().getBytes(StandardCharsets.UTF_8));
    }
    // Package-visible so the malformed-request response contract has a direct regression test.
    static GatewayResponse jsonRpcError(int status, int code, String message, JsonNode id) {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
        ObjectNode error = body.putObject("error");
        error.put("code", code);
        error.put("message", message);
        // JSON-RPC 2.0 requires id=null when the request ID cannot be identified.
        // Invalid boolean/object/array IDs must never be echoed into the error envelope.
        if (id == null || id.isNull() || (!id.isTextual() && !id.isNumber())) body.putNull("id");
        else body.set("id", id.deepCopy());
        return GatewayResponse.json(status, body.toString());
    }

    private record Scope(Visibility visibility, String teamId, String ownerId) {}
}
