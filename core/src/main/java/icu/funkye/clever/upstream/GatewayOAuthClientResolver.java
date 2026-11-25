package icu.funkye.clever.upstream;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.registry.GatewayRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** RFC 8414/OIDC discovery and RFC 7591 Dynamic Client Registration for Gateway OAuth. */
final class GatewayOAuthClientResolver {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_CLIENT_ID_CHARS = 4096;
    private static final int MAX_SECRET_CHARS = 64 * 1024;

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRetries;
    private final UpstreamTargetPolicy targetPolicy;
    private final GatewayOAuthStore store;
    private final GatewayOAuthCredentialCache<RegisteredOAuthClient> clientCache;
    private final boolean discoveryEnabled;
    private final Optional<String> clientMetadataBaseUrl;
    private final boolean dcrEnabled;
    private final boolean autoRegister;
    private final List<String> defaultScopes;
    private final Set<String> allowedIssuers;
    private final String defaultTokenEndpointAuthMethod;
    private final boolean requestRefreshTokenWhenUnsupported;
    private final Duration metadataCacheTtl;
    private final String clientNameTemplate;
    private final ConcurrentHashMap<String, CachedMetadata> metadataCache = new ConcurrentHashMap<>();

    GatewayOAuthClientResolver(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            CleverConfig config) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                config.oauthDiscoveryEnabled(),
                config.oauthClientMetadataBaseUrl(),
                config.dcrEnabled(),
                config.dcrAutoRegisterOnMissingCredentials(),
                config.dcrDefaultScopes(),
                config.dcrAllowedIssuers(),
                config.dcrTokenEndpointAuthMethod(),
                config.dcrRequestRefreshTokenWhenUnsupported(),
                config.dcrMetadataCacheTtl(),
                config.dcrClientNameTemplate());
    }

    GatewayOAuthClientResolver(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            boolean discoveryEnabled,
            boolean dcrEnabled,
            boolean autoRegister,
            List<String> defaultScopes,
            Set<String> allowedIssuers,
            String defaultTokenEndpointAuthMethod,
            boolean requestRefreshTokenWhenUnsupported,
            Duration metadataCacheTtl,
            String clientNameTemplate) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                discoveryEnabled,
                Optional.empty(),
                dcrEnabled,
                autoRegister,
                defaultScopes,
                allowedIssuers,
                defaultTokenEndpointAuthMethod,
                requestRefreshTokenWhenUnsupported,
                metadataCacheTtl,
                clientNameTemplate);
    }

    GatewayOAuthClientResolver(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            boolean discoveryEnabled,
            Optional<String> clientMetadataBaseUrl,
            boolean dcrEnabled,
            boolean autoRegister,
            List<String> defaultScopes,
            Set<String> allowedIssuers,
            String defaultTokenEndpointAuthMethod,
            boolean requestRefreshTokenWhenUnsupported,
            Duration metadataCacheTtl,
            String clientNameTemplate) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRetries = maxRetries;
        this.targetPolicy = targetPolicy;
        this.store = store;
        GatewayOAuthCredentialCacheSettings cacheSettings = GatewayOAuthCredentialCacheSettings.dcrFromSystem();
        this.clientCache = store == null
                ? null
                : new GatewayOAuthCredentialCache<>(
                        store::findRegisteredClient, cacheSettings.maxAge(), cacheSettings.maxEntries());
        this.discoveryEnabled = discoveryEnabled;
        this.clientMetadataBaseUrl = clientMetadataBaseUrl == null ? Optional.empty() : clientMetadataBaseUrl;
        this.dcrEnabled = dcrEnabled;
        this.autoRegister = autoRegister;
        this.defaultScopes = List.copyOf(defaultScopes == null ? List.of() : defaultScopes);
        this.allowedIssuers = Set.copyOf(allowedIssuers == null ? Set.of() : allowedIssuers);
        this.defaultTokenEndpointAuthMethod = normalizeAuthMethod(defaultTokenEndpointAuthMethod);
        this.requestRefreshTokenWhenUnsupported = requestRefreshTokenWhenUnsupported;
        this.metadataCacheTtl = metadataCacheTtl;
        this.clientNameTemplate = clientNameTemplate;
    }

    /** Returns an in-memory effective config; discovered/DCR secrets are never written back to Gateway JSON. */
    JsonNode resolve(GatewayRecord gateway, JsonNode rawConfig, boolean allowRegistration) throws Exception {
        // Interactive authorization and callback must observe the current durable client registration.
        return resolve(gateway, rawConfig, allowRegistration, null, false, null);
    }

    JsonNode resolve(
            GatewayRecord gateway,
            JsonNode rawConfig,
            boolean allowRegistration,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        return resolve(gateway, rawConfig, allowRegistration, beforeDispatch, true, null);
    }

    JsonNode resolve(
            GatewayRecord gateway,
            JsonNode rawConfig,
            boolean allowRegistration,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch,
            java.util.function.Consumer<GatewayOAuthCredentialCache.Lease> registerLease)
            throws Exception {
        return resolve(gateway, rawConfig, allowRegistration, beforeDispatch, true, registerLease);
    }

    private JsonNode resolve(
            GatewayRecord gateway,
            JsonNode rawConfig,
            boolean allowRegistration,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch,
            boolean useClientCache,
            java.util.function.Consumer<GatewayOAuthCredentialCache.Lease> registerLease)
            throws Exception {
        if (rawConfig == null || !rawConfig.isObject())
            throw new McpServiceException(-32001, "OAuth Gateway has no oauth_config");
        ObjectNode effective = ((ObjectNode) rawConfig).deepCopy();
        String issuerValue = optionalText(effective, "issuer");
        if (issuerValue == null) return effective;

        String issuer = canonicalIssuer(issuerValue);
        effective.put("issuer", issuer);
        String grantType = text(effective, "grant_type", "client_credentials").toLowerCase(Locale.ROOT);
        boolean authorizationCode = "authorization_code".equals(grantType);
        boolean missingClient = authorizationCode && optionalText(effective, "client_id") == null;
        boolean missingEndpoints = optionalText(effective, "token_url") == null
                || (authorizationCode && optionalText(effective, "authorization_url") == null);
        // If this Gateway depends on a dynamically registered client, reject a disallowed issuer before
        // making even a metadata request. This makes the DCR allowlist an outbound trust boundary, not
        // merely a guard around the final registration POST.
        if (missingClient && !allowedIssuers.isEmpty()) ensureIssuerAllowed(issuer);

        AuthorizationServerMetadata metadata = null;
        if (discoveryEnabled && authorizationCode && (missingEndpoints || missingClient)) {
            metadata = discover(issuer, beforeDispatch);
            applyMetadata(effective, metadata);
        }

        if (!missingClient) return effective;
        if (store != null && store.available()) {
            GatewayOAuthCredentialCache.Pinned<RegisteredOAuthClient> pinned = useClientCache && registerLease != null
                    ? clientCache
                            .findAndPin(gateway.id(), issuer, ignored -> true)
                            .orElse(null)
                    : null;
            RegisteredOAuthClient existing = pinned != null
                    ? pinned.value()
                    : (useClientCache && registerLease == null
                                    ? clientCache.find(gateway.id(), issuer)
                                    : useClientCache
                                            ? Optional.<RegisteredOAuthClient>empty()
                                            : store.findRegisteredClient(gateway.id(), issuer))
                            .orElse(null);
            boolean transferred = false;
            try {
                if (usable(existing, effective, Instant.now().getEpochSecond())) {
                    applyRegisteredClient(effective, existing);
                    if (pinned != null) {
                        GatewayOAuthCredentialCache.Lease inner = pinned.lease();
                        registerLease.accept(new GatewayOAuthCredentialCache.Lease() {
                            @Override
                            public void check() throws McpServiceException {
                                inner.check();
                                if (existing.clientSecretExpired(Instant.now().getEpochSecond())) {
                                    throw new McpServiceException(-32001, "OAuth client credential expired");
                                }
                            }

                            @Override
                            public void close() {
                                inner.close();
                            }
                        });
                        transferred = true;
                    }
                    return effective;
                }
            } finally {
                if (pinned != null && !transferred) pinned.lease().close();
            }
        }
        if (metadata != null && metadata.clientIdMetadataDocumentSupported()) {
            String metadataUrl = clientMetadataUrl(gateway, effective);
            if (metadataUrl != null) {
                applyClientMetadataDocument(effective, metadataUrl);
                return effective;
            }
        }
        if (!allowRegistration) {
            throw new McpServiceException(
                    -32001, "OAuth DCR client is not registered for this Gateway; restart authorization");
        }
        if (!dcrEnabled || !autoRegister) {
            throw new McpServiceException(
                    -32001, "OAuth client_id is required because Dynamic Client Registration is disabled");
        }
        requireStore();
        ensureIssuerAllowed(issuer);
        if (!discoveryEnabled) {
            throw new McpServiceException(-32001, "OAuth discovery must be enabled for Dynamic Client Registration");
        }
        if (metadata == null) metadata = discover(issuer, beforeDispatch);
        applyMetadata(effective, metadata);

        RegisteredOAuthClient registered = registerSingleFlight(gateway, issuer, effective, metadata, beforeDispatch);
        applyRegisteredClient(effective, registered);
        return effective;
    }

    private RegisteredOAuthClient registerSingleFlight(
            GatewayRecord gateway,
            String issuer,
            ObjectNode config,
            AuthorizationServerMetadata metadata,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        RegisteredOAuthClient existing =
                store.findRegisteredClient(gateway.id(), issuer).orElse(null);
        if (usable(existing, config, now)) return existing;

        String leaseId = randomUrlSafe(24);
        long leaseSeconds = Math.max(30L, (requestTimeout.toMillis() + 9_999L) / 1_000L + 10L);
        long leaseUntil = Math.addExact(now, leaseSeconds);
        if (!store.tryAcquireRegistrationLease(gateway.id(), issuer, leaseId, now, leaseUntil)) {
            RegisteredOAuthClient peer = awaitPeerRegistration(gateway.id(), issuer, config);
            if (peer != null) return peer;
            throw new McpServiceException(
                    -32001, "OAuth Dynamic Client Registration is in progress; retry authorization");
        }

        try {
            existing = store.findRegisteredClient(gateway.id(), issuer).orElse(null);
            if (usable(existing, config, Instant.now().getEpochSecond())) return existing;
            RegisteredOAuthClient registered = register(gateway, issuer, config, metadata, beforeDispatch);
            boolean saved;
            try {
                saved = store.saveRegisteredClientIfRegistrationLease(registered, leaseId);
            } finally {
                clientCache.invalidate(gateway.id(), issuer);
            }
            if (saved) return registered;
            RegisteredOAuthClient successor = awaitPeerRegistration(gateway.id(), issuer, config);
            if (successor != null) return successor;
            throw new McpServiceException(
                    -32001,
                    "OAuth Dynamic Client Registration lease changed before credentials could be stored; restart authorization");
        } finally {
            try {
                store.releaseRegistrationLease(gateway.id(), issuer, leaseId);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:329", ignored);
                // Lease expiry is the crash/recovery path; do not hide a successful registration.
            }
        }
    }

    void invalidateRegisteredClient(String gatewayId, String issuer) {
        if (clientCache != null) clientCache.invalidate(gatewayId, issuer);
    }

    private RegisteredOAuthClient awaitPeerRegistration(String gatewayId, String issuer, ObjectNode config)
            throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            Thread.sleep(100L);
            RegisteredOAuthClient client =
                    store.findRegisteredClient(gatewayId, issuer).orElse(null);
            if (usable(client, config, Instant.now().getEpochSecond())) return client;
        }
        return null;
    }

    private RegisteredOAuthClient register(
            GatewayRecord gateway,
            String issuer,
            ObjectNode config,
            AuthorizationServerMetadata metadata,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (metadata.registrationEndpoint() == null) {
            throw new McpServiceException(
                    -32001, "OAuth Authorization Server does not advertise a registration_endpoint");
        }
        URI endpoint = targetPolicy.validate(metadata.registrationEndpoint());
        String redirectUri = validateRedirectUri(
                requiredText(config, "redirect_uri", "OAuth redirect_uri is required for Dynamic Client Registration"));
        String authMethod = optionalText(config, "token_endpoint_auth_method");
        if (authMethod == null) authMethod = defaultTokenEndpointAuthMethod;
        authMethod = normalizeAuthMethod(authMethod);
        validateAdvertisedAuthMethod(metadata, authMethod);

        List<String> scopes = configuredScopes(config);
        if (scopes.isEmpty()) scopes = defaultScopes;
        List<String> requestedGrantTypes = new ArrayList<>();
        requestedGrantTypes.add("authorization_code");
        if (metadata.grantTypesSupported().contains("refresh_token")
                || (!metadata.grantTypesAdvertised() && requestRefreshTokenWhenUnsupported)) {
            requestedGrantTypes.add("refresh_token");
        }
        ObjectNode requestBody = JSON.createObjectNode();
        requestBody.put("client_name", clientName(gateway));
        requestBody.put("application_type", applicationType(config, redirectUri));
        requestBody.putArray("redirect_uris").add(redirectUri);
        var grantTypesArray = requestBody.putArray("grant_types");
        requestedGrantTypes.forEach(grantTypesArray::add);
        requestBody.putArray("response_types").add("code");
        requestBody.put("token_endpoint_auth_method", authMethod);
        if (!scopes.isEmpty()) requestBody.put("scope", String.join(" ", scopes));

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("accept", "application/json")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody.toString(), StandardCharsets.UTF_8))
                .build();
        // RFC 7591 registration is not automatically retried: a lost success response can otherwise create duplicate
        // clients.
        HttpResponse<byte[]> response;
        if (beforeDispatch != null) beforeDispatch.check();
        try {
            response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:402", e);
            if (BoundedHttpClient.isResponseLimitFailure(e)) {
                throw new McpServiceException(-32001, "OAuth response exceeds CLEVER_OAUTH_MAX_RESPONSE_BYTES");
            }
            throw e;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new McpServiceException(
                    -32001, "OAuth Dynamic Client Registration failed with HTTP " + response.statusCode());
        }
        JsonNode envelope = parseJsonObject(body, "OAuth registration endpoint returned invalid JSON");
        String clientId = requiredText(envelope, "client_id", "OAuth registration response has no client_id");
        if (clientId.length() > MAX_CLIENT_ID_CHARS)
            throw new McpServiceException(-32001, "OAuth client_id is too long");
        String clientSecret = optionalText(envelope, "client_secret");
        if (clientSecret != null && clientSecret.length() > MAX_SECRET_CHARS) {
            throw new McpServiceException(-32001, "OAuth client_secret exceeds the maximum supported length");
        }
        String responseAuthMethod = optionalText(envelope, "token_endpoint_auth_method");
        if (responseAuthMethod == null) responseAuthMethod = authMethod;
        responseAuthMethod = normalizeAuthMethod(responseAuthMethod);
        if (!"none".equals(responseAuthMethod) && (clientSecret == null || clientSecret.isBlank())) {
            throw new McpServiceException(
                    -32001, "OAuth registration response omitted client_secret for a confidential client");
        }
        String registrationClientUri = optionalText(envelope, "registration_client_uri");
        if (registrationClientUri != null && registrationClientUri.length() > 2048) {
            throw new McpServiceException(-32001, "OAuth registration_client_uri exceeds the maximum supported length");
        }
        String registrationAccessToken = optionalText(envelope, "registration_access_token");
        if (registrationAccessToken != null && registrationAccessToken.length() > MAX_SECRET_CHARS) {
            throw new McpServiceException(
                    -32001, "OAuth registration_access_token exceeds the maximum supported length");
        }
        List<String> registeredRedirectUris =
                responseStringArray(envelope.get("redirect_uris"), List.of(redirectUri), "redirect_uris");
        if (!registeredRedirectUris.contains(redirectUri)) {
            throw new McpServiceException(
                    -32001, "OAuth registration response does not include the requested redirect_uri");
        }
        List<String> registeredGrantTypes =
                responseStringArray(envelope.get("grant_types"), requestedGrantTypes, "grant_types");
        if (!registeredGrantTypes.containsAll(requestedGrantTypes)) {
            throw new McpServiceException(
                    -32001, "OAuth registration response does not include all requested grant_types");
        }
        List<String> registeredResponseTypes =
                responseStringArray(envelope.get("response_types"), List.of("code"), "response_types");
        if (!registeredResponseTypes.contains("code")) {
            throw new McpServiceException(-32001, "OAuth registration response does not allow code response_type");
        }
        List<String> registeredScopes = registrationScopes(envelope.get("scope"), scopes);
        if (!registeredScopes.containsAll(scopes)) {
            throw new McpServiceException(-32001, "OAuth registration response does not include all requested scopes");
        }
        Long secretExpiresAt = epochSeconds(envelope.get("client_secret_expires_at"), "client_secret_expires_at");
        if (secretExpiresAt != null && secretExpiresAt == 0L) secretExpiresAt = null;
        long createdAt = Instant.now().getEpochSecond();
        if (!"none".equals(responseAuthMethod) && secretExpiresAt != null && secretExpiresAt <= createdAt) {
            throw new McpServiceException(
                    -32001, "OAuth registration response returned an already expired client_secret");
        }
        return new RegisteredOAuthClient(
                gateway.id(),
                issuer,
                clientId,
                clientSecret,
                registeredRedirectUris,
                registeredGrantTypes,
                registeredResponseTypes,
                registeredScopes,
                responseAuthMethod,
                registrationClientUri,
                registrationAccessToken,
                secretExpiresAt,
                createdAt,
                createdAt);
    }

    private AuthorizationServerMetadata discover(
            String issuer, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch) throws Exception {
        long now = Instant.now().getEpochSecond();
        CachedMetadata cached = metadataCache.get(issuer);
        if (cached != null && cached.expiresAt() > now) return cached.metadata();
        if (cached != null) OAuthBackgroundWork.call(() -> metadataCache.remove(issuer, cached));

        Exception oauthFailure = null;
        Exception[] rejected = new Exception[1];
        McpUpstreamClient.PreDispatchAuthorizationCheck checked = beforeDispatch == null
                ? null
                : () -> {
                    try {
                        beforeDispatch.check();
                    } catch (Exception failure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:498",
                                failure);
                        rejected[0] = failure;
                        throw failure;
                    }
                };
        for (URI discovery : discoveryUris(issuer)) {
            try {
                AuthorizationServerMetadata metadata = fetchMetadata(issuer, discovery, checked);
                OAuthBackgroundWork.call(() -> metadataCache.put(
                        issuer, new CachedMetadata(metadata, Math.addExact(now, metadataCacheTtl.toSeconds()))));
                return metadata;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:512", e);
                if (e instanceof InterruptedException interrupted) throw interrupted;
                if (e == rejected[0]) throw e;
                if (oauthFailure == null) oauthFailure = e;
            }
        }
        if (oauthFailure instanceof McpServiceException mse) throw mse;
        throw new McpServiceException(-32001, "Unable to discover OAuth Authorization Server metadata");
    }

    private AuthorizationServerMetadata fetchMetadata(
            String issuer, URI discoveryUri, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        URI target = targetPolicy.validate(discoveryUri.toString());
        HttpResponse<byte[]> response;
        Exception[] rejected = new Exception[1];
        McpUpstreamClient.PreDispatchAuthorizationCheck checked = beforeDispatch == null
                ? null
                : () -> {
                    try {
                        beforeDispatch.check();
                    } catch (Exception failure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:535",
                                failure);
                        rejected[0] = failure;
                        throw failure;
                    }
                };
        try {
            response = getWithRetries(target, checked);
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:545", e);
            if (e == rejected[0]) throw e;
            if (BoundedHttpClient.isResponseLimitFailure(e)) {
                throw new McpServiceException(-32001, "OAuth response exceeds CLEVER_OAUTH_MAX_RESPONSE_BYTES");
            }
            throw e;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        if (response.statusCode() != 200) {
            throw new McpServiceException(-32001, "OAuth metadata discovery failed with HTTP " + response.statusCode());
        }
        JsonNode node = parseJsonObject(body, "OAuth metadata discovery returned invalid JSON");
        String discoveredIssuerValue = requiredText(node, "issuer", "OAuth metadata has no issuer");
        // RFC 8414/OIDC discovery requires an exact match to the issuer identifier used to construct the
        // well-known URL. Do not canonicalize this comparison; RFC 9207 later reuses this exact recorded value.
        if (!issuer.equals(discoveredIssuerValue)) {
            throw new McpServiceException(-32001, "OAuth metadata issuer does not match configured issuer");
        }
        String authorizationEndpoint = validatedOptionalEndpoint(node, "authorization_endpoint");
        String tokenEndpoint = validatedOptionalEndpoint(node, "token_endpoint");
        String registrationEndpoint = validatedOptionalEndpoint(node, "registration_endpoint");
        if (authorizationEndpoint == null || tokenEndpoint == null) {
            throw new McpServiceException(
                    -32001, "OAuth metadata must advertise authorization_endpoint and token_endpoint");
        }
        if (!node.has("code_challenge_methods_supported")
                || !contains(node.get("code_challenge_methods_supported"), "S256")) {
            throw new McpServiceException(
                    -32001, "OAuth Authorization Server metadata must advertise PKCE S256 support");
        }
        boolean grantTypesAdvertised = node.has("grant_types_supported")
                && !node.get("grant_types_supported").isNull();
        List<String> grantTypesSupported = stringList(node.get("grant_types_supported"));
        if (grantTypesAdvertised && !grantTypesSupported.contains("authorization_code")) {
            throw new McpServiceException(
                    -32001, "OAuth Authorization Server does not advertise authorization_code support");
        }
        return new AuthorizationServerMetadata(
                discoveredIssuerValue,
                authorizationEndpoint,
                tokenEndpoint,
                registrationEndpoint,
                stringList(node.get("token_endpoint_auth_methods_supported")),
                grantTypesSupported,
                grantTypesAdvertised,
                node.path("client_id_metadata_document_supported").asBoolean(false),
                node.path("authorization_response_iss_parameter_supported").asBoolean(false));
    }

    private HttpResponse<byte[]> getWithRetries(
            URI target, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch) throws Exception {
        HttpResponse<byte[]> last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(requestTimeout)
                    .version(HttpClient.Version.HTTP_2)
                    .header("accept", "application/json")
                    .GET()
                    .build();
            if (beforeDispatch != null) beforeDispatch.check();
            last = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
            if (!retryable(last.statusCode()) || attempt == maxRetries) return last;
            Thread.sleep(Math.min(1_000L, 100L * (attempt + 1L)));
        }
        return last;
    }

    private void applyMetadata(ObjectNode config, AuthorizationServerMetadata metadata) {
        putIfMissing(config, "authorization_url", metadata.authorizationEndpoint());
        putIfMissing(config, "token_url", metadata.tokenEndpoint());
        config.put("_clever_expected_issuer", metadata.issuer());
        config.put(
                "_clever_authorization_response_iss_required", metadata.authorizationResponseIssParameterSupported());
        config.put("_clever_client_id_metadata_document_supported", metadata.clientIdMetadataDocumentSupported());
    }

    private static void applyRegisteredClient(ObjectNode config, RegisteredOAuthClient client) {
        config.put("client_id", client.clientId());
        if (client.clientSecret() == null) config.remove("client_secret");
        else config.put("client_secret", client.clientSecret());
        config.put("token_endpoint_auth_method", client.tokenEndpointAuthMethod());
        if ((config.get("scopes") == null || config.get("scopes").isNull())
                && !client.scopes().isEmpty()) {
            var array = config.putArray("scopes");
            client.scopes().forEach(array::add);
        }
    }

    private static boolean usable(RegisteredOAuthClient client, ObjectNode config, long now)
            throws McpServiceException {
        if (client == null || client.clientSecretExpired(now)) return false;
        String redirect = optionalText(config, "redirect_uri");
        if (redirect != null && !client.redirectUris().contains(redirect)) return false;
        List<String> requestedScopes = configuredScopes(config);
        return requestedScopes.isEmpty() || client.scopes().containsAll(requestedScopes);
    }

    String selfHostedClientMetadataUrl(GatewayRecord gateway) throws McpServiceException {
        if (clientMetadataBaseUrl.isEmpty()) return null;
        String id = gateway.id();
        if (id == null || !id.matches("[A-Za-z0-9._~-]{1,128}")) {
            throw new McpServiceException(
                    -32001, "Gateway id cannot be represented safely in an OAuth client metadata URL");
        }
        return validateClientMetadataUrl(clientMetadataBaseUrl.get() + "/oauth/client-metadata/" + id);
    }

    ObjectNode selfHostedClientMetadataDocument(GatewayRecord gateway) throws Exception {
        JsonNode raw = gateway.oauthConfig();
        if (raw == null
                || !raw.isObject()
                || !"authorization_code".equalsIgnoreCase(text(raw, "grant_type", "client_credentials"))) {
            throw new McpServiceException(-32001, "Gateway does not use OAuth authorization_code");
        }
        String clientId = selfHostedClientMetadataUrl(gateway);
        if (clientId == null) throw new McpServiceException(-32001, "OAuth client metadata base URL is not configured");
        String configured = optionalText(raw, "client_metadata_url");
        if (configured != null && !clientId.equals(validateClientMetadataUrl(configured))) {
            throw new McpServiceException(
                    -32001, "Gateway client_metadata_url is external and is not hosted by Clever");
        }
        String redirectUri = validateRedirectUri(
                requiredText(raw, "redirect_uri", "OAuth redirect_uri is required for Client ID Metadata Documents"));
        List<String> scopes = configuredScopes(raw);
        if (scopes.isEmpty()) scopes = defaultScopes;
        ObjectNode document = JSON.createObjectNode();
        document.put("client_id", clientId);
        document.put("client_name", clientName(gateway));
        document.putArray("redirect_uris").add(redirectUri);
        document.putArray("grant_types").add("authorization_code").add("refresh_token");
        document.putArray("response_types").add("code");
        document.put("token_endpoint_auth_method", "none");
        if (!scopes.isEmpty()) document.put("scope", String.join(" ", scopes));
        return document;
    }

    private String clientMetadataUrl(GatewayRecord gateway, JsonNode config) throws McpServiceException {
        String explicit = optionalText(config, "client_metadata_url");
        return explicit == null ? selfHostedClientMetadataUrl(gateway) : validateClientMetadataUrl(explicit);
    }

    private static void applyClientMetadataDocument(ObjectNode config, String metadataUrl) {
        config.put("client_id", metadataUrl);
        config.remove("client_secret");
        config.put("token_endpoint_auth_method", "none");
        config.put("_clever_client_registration_method", "client_id_metadata_document");
    }

    static String validateClientMetadataUrl(String raw) throws McpServiceException {
        try {
            URI uri = URI.create(raw);
            String path = uri.getRawPath();
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || path == null
                    || path.isEmpty()
                    || "/".equals(path)) {
                throw new IllegalArgumentException();
            }
            for (String segment : path.split("/", -1)) {
                if (".".equals(segment) || "..".equals(segment)) throw new IllegalArgumentException();
            }
            return uri.toString();
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:712", e);
            throw new McpServiceException(
                    -32001,
                    "OAuth client_metadata_url must be an HTTPS URL with a non-root path and no userinfo, fragment, or dot segments");
        }
    }

    private static String applicationType(JsonNode config, String redirectUri) throws McpServiceException {
        String explicit = optionalText(config, "application_type");
        if (explicit != null) {
            String value = explicit.toLowerCase(Locale.ROOT);
            if (!("native".equals(value) || "web".equals(value))) {
                throw new McpServiceException(-32001, "OAuth application_type must be native or web");
            }
            return value;
        }
        URI uri = URI.create(redirectUri);
        String host = uri.getHost();
        if (host != null
                && ("localhost".equalsIgnoreCase(host)
                        || "127.0.0.1".equals(host)
                        || "::1".equals(host)
                        || "[::1]".equals(host))) {
            return "native";
        }
        return "web";
    }

    private void requireStore() throws McpServiceException {
        if (store == null || !store.available()) {
            throw new McpServiceException(-32001, "Durable OAuth store is required for Dynamic Client Registration");
        }
    }

    private void ensureIssuerAllowed(String issuer) throws McpServiceException {
        if (allowedIssuers.isEmpty()) return;
        for (String allowed : allowedIssuers) {
            if (issuer.equals(canonicalIssuer(allowed))) return;
        }
        throw new McpServiceException(-32001, "OAuth issuer is not allowed for Dynamic Client Registration");
    }

    private void validateAdvertisedAuthMethod(AuthorizationServerMetadata metadata, String requested)
            throws McpServiceException {
        if (!metadata.tokenEndpointAuthMethodsSupported().isEmpty()
                && !metadata.tokenEndpointAuthMethodsSupported().contains(requested)) {
            throw new McpServiceException(
                    -32001, "OAuth Authorization Server does not support DCR token_endpoint_auth_method " + requested);
        }
    }

    private String validatedOptionalEndpoint(JsonNode node, String field) throws McpServiceException {
        String value = optionalText(node, field);
        if (value == null) return null;
        try {
            return targetPolicy.validate(value).toString();
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:770", e);
            throw new McpServiceException(-32001, "OAuth metadata contains an unsafe " + field);
        }
    }

    private static URI rfc8414DiscoveryUri(String issuer) throws McpServiceException {
        URI uri = URI.create(issuer);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || "/".equals(path)) path = "";
        String wellKnownPath = "/.well-known/oauth-authorization-server" + path;
        try {
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), wellKnownPath, null, null);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:784", e);
            throw new McpServiceException(-32001, "Unable to construct OAuth metadata discovery URL");
        }
    }

    private static List<URI> discoveryUris(String issuer) throws McpServiceException {
        URI uri = URI.create(issuer);
        String path = uri.getRawPath();
        boolean hasPath = path != null && !path.isEmpty() && !"/".equals(path);
        if (!hasPath) return List.of(rfc8414DiscoveryUri(issuer), oidcDiscoveryInsertionUri(issuer));
        return List.of(rfc8414DiscoveryUri(issuer), oidcDiscoveryInsertionUri(issuer), oidcDiscoveryAppendUri(issuer));
    }

    private static URI oidcDiscoveryInsertionUri(String issuer) throws McpServiceException {
        URI uri = URI.create(issuer);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || "/".equals(path)) path = "";
        String wellKnownPath = "/.well-known/openid-configuration" + path;
        try {
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), wellKnownPath, null, null);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:806", e);
            throw new McpServiceException(-32001, "Unable to construct OIDC metadata discovery URL");
        }
    }

    private static URI oidcDiscoveryAppendUri(String issuer) throws McpServiceException {
        URI uri = URI.create(issuer);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || "/".equals(path)) path = "";
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        try {
            return new URI(
                    uri.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    path + "/.well-known/openid-configuration",
                    null,
                    null);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:827", e);
            throw new McpServiceException(-32001, "Unable to construct OIDC metadata discovery URL");
        }
    }

    private static String validateRedirectUri(String raw) throws McpServiceException {
        try {
            URI uri = URI.create(raw);
            if (!uri.isAbsolute()
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return uri.toString();
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:845", e);
            throw new McpServiceException(
                    -32001, "OAuth redirect_uri must be an absolute HTTP(S) URI without userinfo or fragment");
        }
    }

    static String canonicalIssuer(String value) throws McpServiceException {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
            if (!("https".equals(scheme) || "http".equals(scheme))
                    || host == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || uri.getPort() == 0
                    || uri.getPort() > 65535) {
                throw new IllegalArgumentException();
            }
            int port = uri.getPort();
            if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) port = -1;
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "";
            String authority = new URI(scheme, null, host, port, null, null, null).toString();
            // Preserve already encoded issuer path octets; the component URI constructor would double-encode '%'.
            return URI.create(authority + path).toString();
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:874", e);
            throw new McpServiceException(
                    -32001, "OAuth issuer must be an absolute HTTP(S) URI without query, userinfo, or fragment");
        }
    }

    private static List<String> responseStringArray(JsonNode value, List<String> fallback, String field)
            throws McpServiceException {
        if (value == null || value.isNull()) return List.copyOf(fallback);
        if (!value.isArray())
            throw new McpServiceException(-32001, "OAuth registration " + field + " must be an array");
        ArrayList<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(-32001, "OAuth registration " + field + " contains an invalid value");
            }
            if (!result.contains(item.asText().trim())) result.add(item.asText().trim());
        }
        return List.copyOf(result);
    }

    private static List<String> registrationScopes(JsonNode value, List<String> fallback) throws McpServiceException {
        if (value == null || value.isNull()) return List.copyOf(fallback);
        if (!value.isTextual()) throw new McpServiceException(-32001, "OAuth registration scope must be a string");
        String raw = value.asText().trim();
        return raw.isEmpty() ? List.of() : List.of(raw.split("\\s+"));
    }

    private static List<String> configuredScopes(JsonNode config) throws McpServiceException {
        JsonNode value = config.get("scopes");
        if (value == null || value.isNull()) return List.of();
        if (value.isTextual()) {
            String raw = value.asText().trim();
            return raw.isBlank() ? List.of() : List.of(raw.split("\\s+"));
        }
        if (!value.isArray()) throw new McpServiceException(-32001, "OAuth scopes must be a string or array");
        ArrayList<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(-32001, "OAuth scopes must contain non-empty strings");
            }
            if (!result.contains(item.asText().trim())) result.add(item.asText().trim());
        }
        return List.copyOf(result);
    }

    private static String clientName(GatewayRecord gateway, String template) {
        String name = template.replace("{gateway_name}", gateway.name() == null ? gateway.id() : gateway.name())
                .trim();
        if (name.isBlank()) name = "Clever (" + gateway.id() + ")";
        return name.length() <= 255 ? name : name.substring(0, 255);
    }

    private String clientName(GatewayRecord gateway) {
        return clientName(gateway, clientNameTemplate);
    }

    private static String normalizeAuthMethod(String value) {
        String method = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!("client_secret_basic".equals(method) || "client_secret_post".equals(method) || "none".equals(method))) {
            throw new IllegalArgumentException("Unsupported OAuth token_endpoint_auth_method: " + value);
        }
        return method;
    }

    private static void putIfMissing(ObjectNode node, String field, String value) {
        if ((node.get(field) == null
                        || node.get(field).isNull()
                        || node.path(field).asText("").isBlank())
                && value != null) {
            node.put(field, value);
        }
    }

    private static boolean contains(JsonNode value, String expected) throws McpServiceException {
        if (!value.isArray()) throw new McpServiceException(-32001, "OAuth metadata capability must be an array");
        for (JsonNode item : value) if (item.isTextual() && expected.equals(item.asText())) return true;
        return false;
    }

    private static List<String> stringList(JsonNode value) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new McpServiceException(-32001, "OAuth metadata capability must be an array");
        ArrayList<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank())
                throw new McpServiceException(-32001, "OAuth metadata capability contains invalid value");
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    private static Long epochSeconds(JsonNode value, String field) throws McpServiceException {
        if (value == null || value.isNull()) return null;
        long result;
        if (value.isIntegralNumber()) result = value.longValue();
        else if (value.isTextual() && value.asText().matches("[0-9]+")) {
            try {
                result = Long.parseLong(value.asText());
            } catch (NumberFormatException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:975", e);
                throw new McpServiceException(-32001, "OAuth " + field + " is invalid");
            }
        } else throw new McpServiceException(-32001, "OAuth " + field + " must be a non-negative integer");
        if (result < 0) throw new McpServiceException(-32001, "OAuth " + field + " must be a non-negative integer");
        return result;
    }

    private static JsonNode parseJsonObject(String body, String message) throws McpServiceException {
        try {
            JsonNode parsed = JSON.readTree(body);
            if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException();
            return parsed;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:990", e);
            throw new McpServiceException(-32001, message);
        }
    }

    private static String optionalText(JsonNode node, String field) throws McpServiceException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new McpServiceException(-32001, "OAuth " + field + " must be a string");
        String result = value.asText().trim();
        return result.isEmpty() ? null : result;
    }

    private static String requiredText(JsonNode node, String field, String message) throws McpServiceException {
        String value = optionalText(node, field);
        if (value == null) throw new McpServiceException(-32001, message);
        return value;
    }

    private static String text(JsonNode node, String field, String fallback) throws McpServiceException {
        String value = optionalText(node, field);
        return value == null ? fallback : value;
    }

    private static boolean retryable(int status) {
        return status == 429 || status >= 500;
    }

    private static String randomUrlSafe(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    static String issuerHash(String issuer) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(issuer.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthClientResolver.java:1030", e);
            throw new IllegalStateException(e);
        }
    }

    private record AuthorizationServerMetadata(
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String registrationEndpoint,
            List<String> tokenEndpointAuthMethodsSupported,
            List<String> grantTypesSupported,
            boolean grantTypesAdvertised,
            boolean clientIdMetadataDocumentSupported,
            boolean authorizationResponseIssParameterSupported) {}

    private record CachedMetadata(AuthorizationServerMetadata metadata, long expiresAt) {}
}
