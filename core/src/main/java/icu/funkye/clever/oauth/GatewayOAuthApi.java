package icu.funkye.clever.oauth;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/** Browser-facing OAuth Authorization Code endpoints for per-user upstream Gateway consent. */
public final class GatewayOAuthApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final RegistryStore registry;
    private final GatewayOAuthTokenProvider oauth;
    private final GatewayOAuthStore oauthStore;
    private final GatewayRegistryService gatewayRegistry;
    private final AuditTrailService audit;

    public GatewayOAuthApi(
            AuthService auth,
            RegistryStore registry,
            GatewayOAuthTokenProvider oauth,
            GatewayOAuthStore oauthStore,
            GatewayRegistryService gatewayRegistry) {
        this(auth, registry, oauth, oauthStore, gatewayRegistry, null);
    }

    public GatewayOAuthApi(
            AuthService auth,
            RegistryStore registry,
            GatewayOAuthTokenProvider oauth,
            GatewayOAuthStore oauthStore,
            GatewayRegistryService gatewayRegistry,
            AuditTrailService audit) {
        this.auth = auth;
        this.registry = registry;
        this.oauth = oauth;
        this.oauthStore = oauthStore;
        this.gatewayRegistry = gatewayRegistry;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/oauth/authorize/{id}", this::authorize);
        router.get("/oauth/client-metadata/{id}", this::clientMetadata);
        router.get("/oauth/callback", this::callback);
        router.get("/oauth/status/{id}", this::status);
        router.post("/oauth/fetch-tools/{id}", this::fetchTools);
        router.delete("/oauth/authorization/{id}", this::revoke);
        router.get("/oauth/registered-clients", this::registeredClients);
        router.get("/oauth/registered-clients/{id}", this::registeredClientForGateway);
        router.delete("/oauth/registered-clients/{id}", this::deleteRegisteredClient);
    }

    private GatewayResponse authorize(GatewayRequest request) {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:81", e);
            return unauthorized(e.getMessage());
        }
        if (!principal.authenticated()) return unauthorized("Authentication required");
        // Interactive OAuth changes the upstream identity bound to the durable Clever user. Delegated API
        // tokens (for example agent credentials) must never be able to overwrite that user's browser consent.
        if (!principal.managementSession()
                || principal.subject() == null
                || principal.subject().isBlank()
                || "bootstrap".equals(principal.subject())) {
            return error(403, "A user session or OIDC identity is required for Gateway OAuth authorization");
        }

        try {
            GatewayRecord gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null || !visible(principal, gateway)) return error(404, "Gateway not found");
            GatewayOAuthTokenProvider.AuthorizationStart start = oauth.beginAuthorization(gateway, principal.subject());
            if ("json".equalsIgnoreCase(request.queryParam("format"))) {
                ObjectNode body = JSON.createObjectNode();
                body.put("authorization_url", start.authorizationUri().toString());
                body.put("expires_at", start.expiresAt());
                body.put("gateway_id", gateway.id());
                return noStoreJson(200, body);
            }
            return noStoreRedirect(start.authorizationUri().toString());
        } catch (McpServiceException | IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:108", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:112", e);
            return error(500, "Unable to start OAuth authorization");
        }
    }

    private GatewayResponse clientMetadata(GatewayRequest request) {
        try {
            GatewayRecord gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null) return error(404, "OAuth client metadata not found");
            ObjectNode document = oauth.clientMetadataDocument(gateway);
            return new GatewayResponse(
                    200,
                    Map.of(
                            "content-type", "application/json; charset=utf-8",
                            "cache-control", "public, max-age=300",
                            "referrer-policy", "no-referrer",
                            "x-content-type-options", "nosniff"),
                    document.toString().getBytes(StandardCharsets.UTF_8));
        } catch (McpServiceException | IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:132", e);
            // The endpoint is intentionally unauthenticated because the Authorization Server fetches it.
            // Avoid revealing whether a private Gateway exists when it is not configured for self-hosted CIMD.
            return error(404, "OAuth client metadata not found");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:138", e);
            return error(500, "Unable to build OAuth client metadata");
        }
    }

    private GatewayResponse callback(GatewayRequest request) {
        String rawState = request.queryParam("state");
        GatewayOAuthState state;
        try {
            state = oauth.consumeAuthorizationState(rawState);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:150", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:154", e);
            return error(500, "OAuth state store unavailable");
        }

        String responseIssuer = request.queryParam("iss");
        try {
            // RFC 9207 validation applies to success and error responses. Never act on or echo provider error
            // parameters until the response issuer has been checked against the issuer recorded with PKCE state.
            oauth.validateAuthorizationResponseIssuer(state, responseIssuer);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:165", e);
            return error(400, e.getMessage());
        }

        String providerError = request.queryParam("error");
        if (providerError != null && !providerError.isBlank()) {
            return error(400, "OAuth provider rejected authorization: " + safeProviderError(providerError));
        }
        String code = request.queryParam("code");
        try {
            GatewayRecord gateway = registry.getGateway(state.gatewayId()).orElse(null);
            if (gateway == null) return error(404, "OAuth Gateway no longer exists");
            oauth.completeAuthorization(gateway, state, code, responseIssuer);
            String html =
                    "<!doctype html><html><head><meta charset=\"utf-8\"><title>OAuth Authorization Successful</title>"
                            + "</head><body><h1>OAuth Authorization Successful</h1>"
                            + "<p>You can close this window and return to Clever.</p></body></html>";
            return new GatewayResponse(
                    200,
                    Map.of(
                            "content-type", "text/html; charset=utf-8",
                            "cache-control", "no-store",
                            "pragma", "no-cache",
                            "referrer-policy", "no-referrer",
                            "content-security-policy", "default-src 'none'; base-uri 'none'; form-action 'none'"),
                    html.getBytes(StandardCharsets.UTF_8));
        } catch (McpServiceException | IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:193", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:197", e);
            return error(502, "OAuth token exchange failed");
        }
    }

    private GatewayResponse status(GatewayRequest request) {
        Principal principal = authenticatedUser(request, "check Gateway OAuth status");
        if (principal == null) return unauthorizedOrForbidden(request, "check Gateway OAuth status");
        try {
            GatewayRecord gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null || !visible(principal, gateway)) return error(404, "Gateway not found");
            GatewayOAuthTokenProvider.AuthorizationStatus status =
                    oauth.authorizationStatus(gateway, principal.subject());
            ObjectNode body = JSON.createObjectNode();
            body.put("gateway_id", gateway.id());
            body.put("grant_type", "authorization_code");
            body.put("authorized", status.authorized());
            body.put("access_token_expired", status.accessTokenExpired());
            body.put("refreshable", status.refreshable());
            if (status.expiresAt() == null) body.putNull("expires_at");
            else body.put("expires_at", status.expiresAt());
            var scopes = body.putArray("scopes");
            status.scopes().forEach(scopes::add);
            body.put("authorize_url", "/oauth/authorize/" + gateway.id());
            return noStoreJson(200, body);
        } catch (McpServiceException | IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:224", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:228", e);
            return error(500, "Unable to read OAuth authorization status");
        }
    }

    private GatewayResponse fetchTools(GatewayRequest request) {
        Principal principal = authenticatedUser(request, "refresh the Gateway catalog");
        if (principal == null) return unauthorizedOrForbidden(request, "refresh the Gateway catalog");
        GatewayRequest authenticated = request.withPrincipal(principal);
        GatewayResponse response;
        GatewayRecord gateway = null;
        try {
            gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null || !visible(principal, gateway)) {
                response = error(404, "Gateway not found");
            } else if (!PermissionPolicy.can(
                    principal, "gateways.update", gateway.visibility(), gateway.teamId(), gateway.ownerId())) {
                response = error(403, "Missing gateways.update permission for Gateway scope");
            } else {
                String grantType = gatewayGrantType(gateway);
                if (!("authorization_code".equals(grantType) || "token-exchange".equals(grantType))) {
                    response = error(
                            400,
                            "Gateway is not configured for an interactive or token-exchange OAuth catalog refresh");
                } else if (requiresStoredAuthorization(gateway)) {
                    GatewayOAuthTokenProvider.AuthorizationStatus status =
                            oauth.authorizationStatus(gateway, principal.subject());
                    if (!status.authorized()) {
                        ObjectNode body = JSON.createObjectNode();
                        body.put("detail", "Gateway OAuth authorization is required before fetching the catalog");
                        body.put("gateway_id", gateway.id());
                        body.put("authorize_url", "/oauth/authorize/" + gateway.id());
                        response = noStoreJson(409, body);
                    } else {
                        response = noStoreJson(
                                200, catalogRefreshJson(gatewayRegistry.refreshCatalog(gateway.id(), authenticated)));
                    }
                } else {
                    // RFC 8693 token exchange has no consent step. The inbound caller JWT is exchanged on demand;
                    // only the exchanged bearer reaches the MCP server.
                    response = noStoreJson(
                            200, catalogRefreshJson(gatewayRegistry.refreshCatalog(gateway.id(), authenticated)));
                }
            }
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:274", e);
            if (e.code() == -32004) {
                ObjectNode body = JSON.createObjectNode();
                body.put("detail", "A valid caller credential is required to refresh this Gateway catalog");
                if (gateway != null) body.put("gateway_id", gateway.id());
                response = noStoreJson(400, body);
            } else {
                response = error(502, "Unable to refresh the Gateway catalog through upstream OAuth");
            }
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:285", e);
            response = error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:289", e);
            response = error(502, "Unable to fetch the Gateway catalog");
        }
        ManagementAuditSupport.record(
                audit, authenticated, AuditAction.EXECUTE, "gateway", "gateways.update", response);
        return response;
    }

    static String gatewayGrantType(GatewayRecord gateway) {
        JsonNode config = gateway == null ? null : gateway.oauthConfig();
        return config == null || !config.isObject()
                ? ""
                : config.path("grant_type").asText("").trim().toLowerCase(Locale.ROOT);
    }

    static boolean requiresStoredAuthorization(GatewayRecord gateway) {
        return "authorization_code".equals(gatewayGrantType(gateway));
    }

    private ObjectNode catalogRefreshJson(GatewayRegistryService.RefreshResult result) {
        ObjectNode body = JSON.createObjectNode();
        body.put("success", true);
        body.put("gateway_id", result.gateway().id());
        body.put("tools_added", result.toolsAdded());
        body.put("tools_updated", result.toolsUpdated());
        body.put("tools_removed", result.toolsRemoved());
        body.put("resources_added", result.resourcesAdded());
        body.put("resources_updated", result.resourcesUpdated());
        body.put("resources_removed", result.resourcesRemoved());
        body.put("prompts_added", result.promptsAdded());
        body.put("prompts_updated", result.promptsUpdated());
        body.put("prompts_removed", result.promptsRemoved());
        body.put("tool_count", result.gateway().toolCount());
        body.put("resource_count", result.gateway().resourceCount());
        body.put("prompt_count", result.gateway().promptCount());
        return body;
    }

    private GatewayResponse revoke(GatewayRequest request) {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:333", e);
            return unauthorized(e.getMessage());
        }
        if (!principal.authenticated()) return unauthorized("Authentication required");
        GatewayRequest authenticated = request.withPrincipal(principal);
        if (!principal.managementSession()
                || principal.subject() == null
                || principal.subject().isBlank()
                || "bootstrap".equals(principal.subject())) {
            GatewayResponse denied =
                    error(403, "A user session or OIDC identity is required to revoke Gateway OAuth authorization");
            ManagementAuditSupport.record(
                    audit,
                    authenticated,
                    AuditAction.DELETE,
                    "gateway_oauth_authorization",
                    "oauth.authorization.revoke",
                    denied);
            return denied;
        }
        GatewayResponse response;
        try {
            GatewayRecord gateway = registry.getGateway(request.pathParam("id")).orElse(null);
            if (gateway == null || !visible(principal, gateway)) {
                response = error(404, "Gateway not found");
            } else {
                boolean removed = oauth.revokeLocalAuthorization(gateway.id(), principal.subject());
                response = removed ? GatewayResponse.empty(204) : error(404, "OAuth authorization not found");
            }
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:364", e);
            response = error(503, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:368", e);
            response = error(500, "Unable to revoke OAuth authorization");
        }
        ManagementAuditSupport.record(
                audit,
                authenticated,
                AuditAction.DELETE,
                "gateway_oauth_authorization",
                "oauth.authorization.revoke",
                response);
        return response;
    }

    private GatewayResponse registeredClients(GatewayRequest request) {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:387", e);
            return unauthorized(e.getMessage());
        }
        GatewayResponse denied = registeredClientAdminDenied(principal, "admin.oauth_clients:read");
        if (denied != null) return denied;
        if (oauthStore == null || !oauthStore.available()) return error(503, "Durable OAuth store is unavailable");
        try {
            return noStoreJson(200, registeredClientsJson(oauthStore.listRegisteredClients()));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:397", e);
            return error(500, "Unable to list registered OAuth clients");
        }
    }

    private GatewayResponse registeredClientForGateway(GatewayRequest request) {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:408", e);
            return unauthorized(e.getMessage());
        }
        GatewayResponse denied = registeredClientAdminDenied(principal, "admin.oauth_clients:read");
        if (denied != null) return denied;
        if (oauthStore == null || !oauthStore.available()) return error(503, "Durable OAuth store is unavailable");
        try {
            var clients = oauthStore.listRegisteredClients(request.pathParam("id"));
            if (clients.isEmpty()) return error(404, "Registered OAuth client not found");
            // A Gateway normally has one current issuer. If historical issuer registrations remain, return the
            // newest record deterministically while the list endpoint remains available for full cleanup.
            return noStoreJson(200, registeredClientJson(clients.getFirst()));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:422", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:426", e);
            return error(500, "Unable to read registered OAuth client");
        }
    }

    private GatewayResponse deleteRegisteredClient(GatewayRequest request) {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:437", e);
            return unauthorized(e.getMessage());
        }
        GatewayRequest authenticated = request.withPrincipal(principal);
        GatewayResponse denied = registeredClientAdminDenied(principal, "admin.oauth_clients:delete");
        if (denied != null) {
            ManagementAuditSupport.record(
                    audit,
                    authenticated,
                    AuditAction.DELETE,
                    "registered_oauth_client",
                    "admin.oauth_clients:delete",
                    denied);
            return denied;
        }
        GatewayResponse response;
        if (oauthStore == null || !oauthStore.available()) {
            response = error(503, "Durable OAuth store is unavailable");
        } else {
            String clientId = request.pathParam("id");
            if (clientId == null || clientId.isBlank()) {
                response = error(400, "OAuth client_id is required");
            } else {
                try {
                    var matches = oauthStore.listRegisteredClients().stream()
                            .filter(value -> clientId.equals(value.clientId()))
                            .toList();
                    if (matches.isEmpty()) {
                        response = error(404, "Registered OAuth client not found");
                    } else if (matches.size() != 1) {
                        // OAuth client_id is issuer-local, not globally unique. Refuse an ambiguous destructive
                        // operation.
                        response = error(
                                409,
                                "OAuth client_id is ambiguous across issuers; remove the stale registration by Gateway/issuer in storage");
                    } else {
                        RegisteredOAuthClientMetadata target = matches.getFirst();
                        if (oauth != null) oauth.invalidateRegisteredClient(target.gatewayId(), target.issuer());
                        try {
                            response = oauthStore.deleteRegisteredClient(target.gatewayId(), target.issuer())
                                    ? GatewayResponse.empty(204)
                                    : error(404, "Registered OAuth client not found");
                        } finally {
                            if (oauth != null) oauth.invalidateRegisteredClient(target.gatewayId(), target.issuer());
                        }
                    }
                } catch (Exception e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:485", e);
                    response = error(500, "Unable to delete registered OAuth client");
                }
            }
        }
        ManagementAuditSupport.record(
                audit,
                authenticated,
                AuditAction.DELETE,
                "registered_oauth_client",
                "admin.oauth_clients:delete",
                response);
        return response;
    }

    static GatewayResponse registeredClientAdminDenied(Principal principal, String permission) {
        if (principal == null || !principal.authenticated()) return unauthorized("Authentication required");
        // DCR clients are global credentials. A team/public narrowed API token must not gain access even if it
        // carries a wildcard permission. Session/OIDC principals are resolved from the authoritative DB.
        if (!principal.adminBypass()
                || (principal.credentialType() == CredentialType.API_TOKEN && principal.teams() != null)) {
            return error(403, "OAuth client management requires un-narrowed admin access");
        }
        // Deliberately inspect global permissions only: a team-scoped grant cannot authorize a global secret catalog.
        if (!(principal.permissions().contains("*") || principal.permissions().contains(permission))) {
            return error(403, "Missing permission: " + permission);
        }
        return null;
    }

    static ArrayNode registeredClientsJson(java.util.List<RegisteredOAuthClientMetadata> clients) {
        ArrayNode values = JSON.createArrayNode();
        if (clients != null) {
            for (RegisteredOAuthClientMetadata client : clients) values.add(registeredClientJson(client));
        }
        return values;
    }

    static ObjectNode registeredClientJson(RegisteredOAuthClientMetadata client) {
        ObjectNode node = JSON.createObjectNode();
        node.put("gateway_id", client.gatewayId());
        node.put("issuer", client.issuer());
        node.put("client_id", client.clientId());
        node.put("client_secret_set", client.clientSecretSet());
        node.set("redirect_uris", JSON.valueToTree(client.redirectUris()));
        node.set("grant_types", JSON.valueToTree(client.grantTypes()));
        node.set("response_types", JSON.valueToTree(client.responseTypes()));
        node.set("scopes", JSON.valueToTree(client.scopes()));
        node.put("token_endpoint_auth_method", client.tokenEndpointAuthMethod());
        if (client.registrationClientUri() == null) node.putNull("registration_client_uri");
        else node.put("registration_client_uri", client.registrationClientUri());
        node.put("registration_access_token_set", client.registrationAccessTokenSet());
        if (client.clientSecretExpiresAt() == null) node.putNull("client_secret_expires_at");
        else node.put("client_secret_expires_at", client.clientSecretExpiresAt());
        node.put("created_at", client.createdAt());
        node.put("updated_at", client.updatedAt());
        return node;
    }

    private Principal authenticatedUser(GatewayRequest request, String action) {
        try {
            Principal principal = auth.authenticate(request);
            if (!principal.authenticated()) return null;
            if (!principal.managementSession()
                    || principal.subject() == null
                    || principal.subject().isBlank()
                    || "bootstrap".equals(principal.subject())) return null;
            return principal;
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:555", e);
            return null;
        }
    }

    private GatewayResponse unauthorizedOrForbidden(GatewayRequest request, String action) {
        try {
            Principal principal = auth.authenticate(request);
            if (!principal.authenticated()) return unauthorized("Authentication required");
            return error(403, "A user session or OIDC identity is required to " + action);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/oauth/GatewayOAuthApi.java:567", e);
            return unauthorized(e.getMessage());
        }
    }

    private static boolean visible(Principal principal, GatewayRecord gateway) {
        if (principal.adminBypass()) return true;
        if (gateway.visibility() == Visibility.PUBLIC) return true;
        if (gateway.visibility() == Visibility.PRIVATE) {
            return gateway.ownerId() != null && gateway.ownerId().equals(principal.subject());
        }
        return gateway.teamId() != null
                && principal.teams() != null
                && principal.teams().contains(gateway.teamId());
    }

    private static String safeProviderError(String value) {
        String cleaned = value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "www-authenticate", "Bearer realm=\"clever\"",
                        "cache-control", "no-store",
                        "pragma", "no-cache"),
                JSON.createObjectNode()
                        .put("detail", message == null ? "Unauthorized" : message)
                        .toString()
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static GatewayResponse error(int status, String message) {
        return noStoreJson(
                status, JSON.createObjectNode().put("detail", message == null ? "OAuth operation failed" : message));
    }

    private static GatewayResponse noStoreJson(int status, JsonNode body) {
        return new GatewayResponse(
                status,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "cache-control", "no-store",
                        "pragma", "no-cache",
                        "referrer-policy", "no-referrer"),
                body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static GatewayResponse noStoreRedirect(String location) {
        return new GatewayResponse(
                302,
                Map.of(
                        "location", location,
                        "cache-control", "no-store",
                        "pragma", "no-cache",
                        "referrer-policy", "no-referrer"),
                new byte[0]);
    }
}
