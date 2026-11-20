package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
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
import java.util.concurrent.atomic.AtomicLong;

/** Runtime OAuth acquisition, Authorization Code lifecycle, and RFC 8693 token exchange for Gateway upstream authentication. */
public final class GatewayOAuthTokenProvider {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TOKEN_CHARS = 64 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRetries;
    private final UpstreamTargetPolicy targetPolicy;
    private final OAuthTokenEndpointClient tokenEndpointClient;
    private final GatewayOAuthStore store;
    private final Duration stateTtl;
    private final Duration refreshSkew;
    private final GatewayOAuthClientResolver clientResolver;
    private final GatewayOAuthProtectedResourceResolver protectedResourceResolver;
    private final GatewayOAuthTokenExchangeCache tokenExchangeCache;
    private final OAuthRuntimeMetrics metrics;
    private final AtomicLong nextExchangeCleanupEpochSeconds = new AtomicLong();

    public GatewayOAuthTokenProvider(CleverConfig config) {
        this(config, null);
    }

    public GatewayOAuthTokenProvider(CleverConfig config, GatewayOAuthStore store) {
        this(config, store, new OAuthRuntimeMetrics());
    }

    public GatewayOAuthTokenProvider(CleverConfig config, GatewayOAuthStore store, OAuthRuntimeMetrics metrics) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(config.upstreamConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_2)
                .build();
        UpstreamTargetPolicy policy =
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        this.client = httpClient;
        this.requestTimeout = config.oauthRequestTimeout();
        this.maxResponseBytes = config.oauthMaxResponseBytes();
        this.maxRetries = config.oauthMaxRetries();
        this.targetPolicy = policy;
        this.tokenEndpointClient = new OAuthTokenEndpointClient(
                httpClient, this.requestTimeout, this.maxResponseBytes, this.maxRetries, policy);
        this.store = store;
        this.stateTtl = config.oauthStateTtl();
        this.refreshSkew = config.oauthRefreshSkew();
        this.clientResolver = new GatewayOAuthClientResolver(
                httpClient, requestTimeout, maxResponseBytes, maxRetries, policy, store, config);
        this.protectedResourceResolver = new GatewayOAuthProtectedResourceResolver(
                httpClient, requestTimeout, maxResponseBytes, maxRetries, policy, config);
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tokenExchangeCache = new GatewayOAuthTokenExchangeCache(
                config.oauthTokenExchangeNegativeTtl(), config.oauthTokenExchangeMaxCacheEntries(), this.metrics);
    }

    GatewayOAuthTokenProvider(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                null,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60));
    }

    GatewayOAuthTokenProvider(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            Duration stateTtl,
            Duration refreshSkew) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRetries = maxRetries;
        this.targetPolicy = targetPolicy;
        this.tokenEndpointClient =
                new OAuthTokenEndpointClient(client, requestTimeout, maxResponseBytes, maxRetries, targetPolicy);
        this.store = store;
        this.stateTtl = stateTtl;
        this.refreshSkew = refreshSkew;
        this.clientResolver = new GatewayOAuthClientResolver(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                true,
                true,
                true,
                List.of("mcp:read"),
                Set.of(),
                "client_secret_basic",
                false,
                Duration.ofSeconds(3600),
                "Clever ({gateway_name})");
        this.protectedResourceResolver = new GatewayOAuthProtectedResourceResolver(
                client, requestTimeout, maxResponseBytes, maxRetries, targetPolicy, true, Duration.ofSeconds(300));
        this.metrics = new OAuthRuntimeMetrics();
        this.tokenExchangeCache = new GatewayOAuthTokenExchangeCache(Duration.ofSeconds(5), 10_000, this.metrics);
    }

    /** Compatibility entry point for service credentials. Caller-scoped OAuth requires request context. */
    public String accessToken(GatewayRecord gateway) throws Exception {
        return accessToken(gateway, Principal.anonymous(), null);
    }

    public String accessToken(GatewayRecord gateway, Principal principal) throws Exception {
        return accessToken(gateway, principal, null);
    }

    /** Resolves an upstream OAuth credential. inboundAuthorization is consumed only by RFC 8693 token exchange. */
    public String accessToken(GatewayRecord gateway, Principal principal, String inboundAuthorization)
            throws Exception {
        return resolveAccessToken(gateway, principal, inboundAuthorization).accessToken();
    }

    /**
     * Internal request-scoped credential context. For token exchange it retains only the already-hashed trust key,
     * never the raw subject token, so a later 401 can invalidate exactly what this request sent without re-resolving
     * mutable user credentials.
     */
    ResolvedAccessToken resolveAccessToken(GatewayRecord gateway, Principal principal, String inboundAuthorization)
            throws Exception {
        return resolveAccessToken(gateway, principal, inboundAuthorization, null);
    }

    ResolvedAccessToken resolveAccessToken(
            GatewayRecord gateway,
            Principal principal,
            String inboundAuthorization,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        DispatchGuard guard = new DispatchGuard(beforeDispatch);
        guard.check();
        JsonNode config = oauthConfig(gateway);
        String grantType = text(config, "grant_type", "client_credentials").toLowerCase(Locale.ROOT);
        return switch (grantType) {
            case "client_credentials" ->
                new ResolvedAccessToken(
                        clientCredentials(gateway, clientResolver.resolve(gateway, config, false, guard::check), guard),
                        null);
            case "authorization_code" ->
                new ResolvedAccessToken(authorizationCodeToken(gateway, config, principal, guard), null);
            case "token-exchange" -> tokenExchange(gateway, config, principal, inboundAuthorization, guard);
            default -> throw new McpServiceException(-32001, "Unsupported Gateway OAuth grant_type");
        };
    }

    /** Configuration-only validation used before a caller-scoped token exchange can occur. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null || !"oauth".equalsIgnoreCase(gateway.authType())) return;
        JsonNode config = oauthConfig(gateway);
        String grantType = text(config, "grant_type", "client_credentials").toLowerCase(Locale.ROOT);
        switch (grantType) {
            case "client_credentials", "authorization_code" -> {}
            case "token-exchange" -> validateTokenExchangeConfig(config);
            default -> throw new McpServiceException(-32001, "Unsupported Gateway OAuth grant_type");
        }
    }

    /** Starts an interactive Authorization Code flow and persists a single-use PKCE transaction. */
    public AuthorizationStart beginAuthorization(GatewayRecord gateway, String userId) throws Exception {
        requireStore();
        if (userId == null || userId.isBlank()) {
            throw new McpServiceException(
                    -32001, "Authenticated user identity is required for OAuth authorization_code");
        }
        JsonNode config = oauthConfig(gateway);
        requireAuthorizationCode(config);
        config = protectedResourceResolver.resolveForAuthorization(gateway, config);
        config = clientResolver.resolve(gateway, config, true);

        URI authorizationUri = targetPolicy.validate(requiredText(
                config, "authorization_url", "OAuth authorization_url is required for authorization_code"));
        if (authorizationUri.getFragment() != null) {
            throw new McpServiceException(-32001, "OAuth authorization_url must not contain a fragment");
        }
        String redirectUri = validateRedirectUri(
                requiredText(config, "redirect_uri", "OAuth redirect_uri is required for authorization_code"));
        String clientId = requiredText(config, "client_id", "OAuth client_id is required");

        String state = randomUrlSafe(32);
        String verifier = randomUrlSafe(48);
        String challenge = base64Url(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        long now = Instant.now().getEpochSecond();
        long expiresAt = Math.addExact(now, stateTtl.toSeconds());
        store.deleteExpiredStates(now);
        String expectedIssuer = optionalText(config, "_clever_expected_issuer");
        if (expectedIssuer == null) expectedIssuer = optionalText(config, "issuer");
        boolean issuerRequired =
                config.path("_clever_authorization_response_iss_required").asBoolean(false);
        store.createState(new GatewayOAuthState(
                stateHash(state),
                gateway.id(),
                gateway.version(),
                userId,
                clientId,
                verifier,
                redirectUri,
                expectedIssuer,
                issuerRequired,
                expiresAt,
                now));

        List<FormField> fields = new ArrayList<>();
        fields.add(new FormField("response_type", "code"));
        fields.add(new FormField("client_id", clientId));
        fields.add(new FormField("redirect_uri", redirectUri));
        fields.add(new FormField("state", state));
        fields.add(new FormField("code_challenge", challenge));
        fields.add(new FormField("code_challenge_method", "S256"));
        String scope = scope(config.get("scopes"));
        if (!scope.isBlank()) fields.add(new FormField("scope", scope));
        addAudienceAndResources(fields, gateway, config);

        return new AuthorizationStart(appendQuery(authorizationUri, fields), expiresAt);
    }

    /**
     * Applies the MCP 2026-07-28/RFC 9207 authorization-response issuer matrix using simple string comparison.
     * This must run before acting on provider error fields as well as before redeeming an authorization code.
     */
    public void validateAuthorizationResponseIssuer(GatewayOAuthState state, String responseIssuer)
            throws McpServiceException {
        if (state == null) throw new McpServiceException(-32001, "OAuth state is required for issuer validation");
        String actual = responseIssuer == null || responseIssuer.isBlank() ? null : responseIssuer;
        String expected = state.expectedIssuer();
        if (actual == null) {
            if (state.authorizationResponseIssuerRequired()) {
                throw new McpServiceException(-32001, "OAuth authorization response omitted required iss parameter");
            }
            return;
        }
        if (expected == null || expected.isBlank()) {
            throw new McpServiceException(
                    -32001,
                    "OAuth authorization response included iss but the authorization transaction has no validated issuer");
        }
        if (!expected.equals(actual)) {
            throw new McpServiceException(
                    -32001, "OAuth authorization response issuer does not match the recorded issuer");
        }
    }

    /** Publishes a self-hosted Client ID Metadata Document when CLEVER_OAUTH_CLIENT_METADATA_BASE_URL is configured. */
    public ObjectNode clientMetadataDocument(GatewayRecord gateway) throws Exception {
        return clientResolver.selfHostedClientMetadataDocument(gateway);
    }

    /** Atomically consumes a callback state. A second callback using the same state always fails. */
    public GatewayOAuthState consumeAuthorizationState(String rawState) throws Exception {
        requireStore();
        if (rawState == null || rawState.isBlank() || rawState.length() > 1024) {
            throw new McpServiceException(-32001, "Invalid or expired OAuth state parameter");
        }
        return store.consumeState(stateHash(rawState), Instant.now().getEpochSecond())
                .orElseThrow(() -> new McpServiceException(
                        -32001,
                        "Invalid or expired OAuth state parameter; authorization may have expired or been replayed"));
    }

    /** Exchanges an authorization code and stores the resulting credential under gateway + Clever user. */
    public GatewayOAuthToken completeAuthorization(GatewayRecord gateway, GatewayOAuthState state, String code)
            throws Exception {
        return completeAuthorization(gateway, state, code, null);
    }

    /** RFC 9207 issuer-bound authorization response completion. */
    public GatewayOAuthToken completeAuthorization(
            GatewayRecord gateway, GatewayOAuthState state, String code, String responseIssuer) throws Exception {
        requireStore();
        validateAuthorizationResponseIssuer(state, responseIssuer);
        if (state == null || !gateway.id().equals(state.gatewayId())) {
            throw new McpServiceException(-32001, "OAuth state does not match the callback Gateway");
        }
        if (state.gatewayVersion() != gateway.version()) {
            throw new McpServiceException(
                    -32001,
                    "Gateway configuration changed while OAuth authorization was in progress; restart authorization");
        }
        if (code == null || code.isBlank() || code.length() > 64 * 1024) {
            throw new McpServiceException(-32001, "OAuth authorization code is missing or invalid");
        }
        JsonNode config = oauthConfig(gateway);
        requireAuthorizationCode(config);
        // A PRM-selected issuer is transaction-bound in state. Rehydrate it for callback processing rather than
        // rediscovering and potentially switching Authorization Servers between authorization and token exchange.
        if (optionalText(config, "issuer") == null && state.expectedIssuer() != null) {
            ObjectNode rebound = ((ObjectNode) config).deepCopy();
            rebound.put("issuer", state.expectedIssuer());
            if (rebound.get("resource") == null
                    && optionalText(rebound, "audience") == null
                    && !rebound.path("omit_resource").asBoolean(false)) {
                rebound.put(
                        "resource",
                        GatewayOAuthProtectedResourceResolver.resourceIdentifier(gateway)
                                .toString());
            }
            config = rebound;
        }
        config = clientResolver.resolve(gateway, config, false);
        String resolvedClientId = requiredText(config, "client_id", "OAuth client_id is required");
        if (!state.clientId().equals(resolvedClientId)) {
            throw new McpServiceException(
                    -32001,
                    "OAuth client registration changed while authorization was in progress; restart authorization");
        }
        List<FormField> fields = new ArrayList<>();
        fields.add(new FormField("grant_type", "authorization_code"));
        fields.add(new FormField("code", code));
        fields.add(new FormField("redirect_uri", state.redirectUri()));
        fields.add(new FormField("code_verifier", state.codeVerifier()));
        addAudienceAndResources(fields, gateway, config);

        TokenEndpointResponse response = tokenRequest(gateway, config, fields);
        if (!response.success()) throw tokenFailure(response, false);
        long now = Instant.now().getEpochSecond();
        GatewayOAuthToken token = tokenFromResponse(
                gateway.id(),
                state.userId(),
                GatewayOAuthProtectedResourceResolver.selectedIssuer(config),
                response.body(),
                null,
                now);
        if (!store.saveAuthorizedToken(token, state.stateHash())) {
            throw new McpServiceException(
                    -32001, "OAuth authorization was superseded before credential publication; restart authorization");
        }
        return token;
    }

    /**
     * Handles an RFC 9728 resource_metadata challenge after an upstream 401. The challenged credential is removed
     * before returning authorization-required so Clever never keeps replaying a token rejected by the resource.
     */
    public void handleUnauthorizedChallenge(GatewayRecord gateway, Principal principal, HttpHeaders headers)
            throws Exception {
        handleUnauthorizedChallenge(gateway, principal, headers, null);
    }

    /**
     * Handles a resource challenge while fencing invalidation to the exact bearer credential used by the rejected
     * request. A delayed 401 therefore cannot delete a newer token published by refresh or re-authorization.
     */
    public void handleUnauthorizedChallenge(
            GatewayRecord gateway, Principal principal, HttpHeaders headers, String rejectedAccessToken)
            throws Exception {
        handleUnauthorizedChallenge(gateway, principal, headers, rejectedAccessToken, null);
    }

    public void handleUnauthorizedChallenge(
            GatewayRecord gateway,
            Principal principal,
            HttpHeaders headers,
            String rejectedAccessToken,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        JsonNode config = oauthConfig(gateway);
        if (!"authorization_code".equalsIgnoreCase(text(config, "grant_type", "client_credentials"))) {
            // RFC 9728 metadata can also accompany a service-credential rejection. Clever has no interactive
            // principal for client_credentials, so never turn such a response into a per-user authorization flow.
            return;
        }
        Optional<GatewayOAuthProtectedResourceResolver.ResolvedChallenge> challenge =
                protectedResourceResolver.resolveChallenge(gateway, headers, beforeDispatch);
        if (challenge.isEmpty()) return;
        String configuredIssuer = GatewayOAuthProtectedResourceResolver.selectedIssuer(config);
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()) {
            if (configuredIssuer != null
                    && !sameIssuer(configuredIssuer, challenge.get().issuer())) {
                throw new McpServiceException(
                        -32001,
                        "OAuth Protected Resource Metadata issuer does not match configured oauth_config.issuer");
            }
            throw authorizationRequired(gateway);
        }
        GatewayOAuthToken current = store == null
                ? null
                : store.findToken(gateway.id(), principal.subject()).orElse(null);
        if (current != null) {
            // Product callers provide the exact bearer used by the rejected request. Compatibility callers that do
            // not have that context retain the historical invalidation behavior, while the normal upstream path is
            // protected from stale-response deletion of a successor credential.
            if (rejectedAccessToken == null || rejectedAccessToken.isBlank()) {
                store.deleteToken(gateway.id(), principal.subject());
            } else {
                store.deleteTokenIfAccessToken(gateway.id(), principal.subject(), rejectedAccessToken);
            }
        }
        if (configuredIssuer != null
                && !sameIssuer(configuredIssuer, challenge.get().issuer())) {
            // An explicit issuer is an operator trust pin. Never silently follow a resource-server challenge to a
            // different AS; doing so could reuse an operator-provisioned client at the wrong trust boundary.
            throw new McpServiceException(
                    -32001, "OAuth Protected Resource Metadata issuer does not match configured oauth_config.issuer");
        }
        throw authorizationRequired(gateway);
    }

    private static boolean sameIssuer(String expected, String actual) {
        if (expected == null) return actual == null;
        return expected.equals(actual);
    }

    public boolean revokeLocalAuthorization(String gatewayId, String userId) throws Exception {
        requireStore();
        return store.deleteToken(gatewayId, userId);
    }

    /** Returns the current user-specific Authorization Code status without exposing credential material. */
    public AuthorizationStatus authorizationStatus(GatewayRecord gateway, String userId) throws Exception {
        requireStore();
        if (userId == null || userId.isBlank()) {
            throw new McpServiceException(-32001, "Authenticated user identity is required for OAuth status");
        }
        JsonNode config = oauthConfig(gateway);
        requireAuthorizationCode(config);
        GatewayOAuthToken token = store.findToken(gateway.id(), userId).orElse(null);
        if (token == null) return new AuthorizationStatus(false, false, false, null, List.of());
        long now = Instant.now().getEpochSecond();
        boolean expired = token.expiresAt() != null && token.expiresAt() <= now;
        boolean refreshable =
                token.refreshToken() != null && !token.refreshToken().isBlank();
        return new AuthorizationStatus(true, expired, refreshable, token.expiresAt(), token.scopes());
    }

    private String clientCredentials(GatewayRecord gateway, JsonNode config, DispatchGuard guard) throws Exception {
        List<FormField> fields = new ArrayList<>();
        fields.add(new FormField("grant_type", "client_credentials"));
        String scope = scope(config.get("scopes"));
        if (!scope.isBlank()) fields.add(new FormField("scope", scope));
        addAudienceAndResources(fields, gateway, config);

        TokenEndpointResponse response = tokenRequest(gateway, config, fields, guard);
        if (!response.success()) throw tokenFailure(response, false);
        return requireAccessToken(response.body());
    }

    private ResolvedAccessToken tokenExchange(
            GatewayRecord gateway,
            JsonNode config,
            Principal principal,
            String inboundAuthorization,
            DispatchGuard guard)
            throws Exception {
        metrics.tokenExchangeAccess();
        validateTokenExchangeConfig(config);
        SubjectToken subject = resolveSubjectToken(gateway, config, principal, inboundAuthorization);
        String audience = requiredText(config, "target_audience", "OAuth token-exchange target_audience is required");
        GatewayOAuthTokenExchangeCache.Key key = GatewayOAuthTokenExchangeCache.key(
                gateway.id(), subject.userId(), audience, subject.token(), tokenExchangeConfiguration(config));
        GatewayOAuthTokenExchangeCache.Value value = tokenExchangeCache.getOrExchange(
                key,
                () -> exchangeSubjectTokenDistributed(gateway, config, subject, audience, key, guard),
                guard::rejected);
        return new ResolvedAccessToken(value.accessToken(), key);
    }

    /**
     * Request-path invalidation after a 401. The original hashed exchange key and exact rejected bearer are used so
     * a delayed response cannot evict a successor credential or a sibling trust fingerprint in the same audience.
     */
    boolean invalidateTokenExchange(ResolvedAccessToken rejected) throws Exception {
        if (rejected == null || rejected.exchangeKey() == null) return false;
        GatewayOAuthTokenExchangeCache.Key key = rejected.exchangeKey();
        tokenExchangeCache.invalidateIfAccessToken(key, rejected.accessToken());
        metrics.invalidation();
        if (distributedExchangeCacheAvailable()) {
            store.deleteExchangeTokenIfAccessToken(
                    key.gatewayId(),
                    key.userId(),
                    key.audienceFingerprint(),
                    key.exchangeKeyFingerprint(),
                    rejected.accessToken());
        }
        return true;
    }

    /** Broad compatibility/administrative invalidation for this user/Gateway/audience. */
    public boolean invalidateTokenExchange(GatewayRecord gateway, Principal principal) throws Exception {
        JsonNode config = oauthConfig(gateway);
        if (!"token-exchange".equalsIgnoreCase(text(config, "grant_type", "client_credentials"))) return false;
        validateTokenExchangeConfig(config);
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()) {
            return true;
        }
        String audience = requiredText(config, "target_audience", "OAuth token-exchange target_audience is required");
        tokenExchangeCache.invalidateScope(gateway.id(), principal.subject(), audience);
        metrics.invalidation();
        if (distributedExchangeCacheAvailable()) {
            store.deleteExchangeTokens(
                    gateway.id(), principal.subject(), GatewayOAuthTokenExchangeCache.audienceFingerprint(audience));
        }
        return true;
    }

    private GatewayOAuthTokenExchangeCache.Value exchangeSubjectTokenDistributed(
            GatewayRecord gateway,
            JsonNode config,
            SubjectToken subject,
            String audience,
            GatewayOAuthTokenExchangeCache.Key key,
            DispatchGuard guard)
            throws Exception {
        if (!distributedExchangeCacheAvailable()) {
            return exchangeSubjectToken(gateway, config, subject.token(), audience, guard);
        }

        long now = Instant.now().getEpochSecond();
        cleanupExpiredExchangeTokensBestEffort(now);
        GatewayOAuthTokenExchangeCache.Value existing =
                findDistributedExchangeToken(gateway.id(), subject.userId(), key, now);
        if (existing != null) return existing;

        String leaseId = randomUrlSafe(24);
        long leaseUntil = exchangeLeaseUntil(now);
        boolean leaseOwned = store.tryAcquireExchangeLease(
                gateway.id(),
                subject.userId(),
                key.audienceFingerprint(),
                key.exchangeKeyFingerprint(),
                leaseId,
                now,
                leaseUntil);
        if (leaseOwned) metrics.durableLeaseAcquired();
        if (!leaseOwned) {
            metrics.durableLeaseContended();
            GatewayOAuthTokenExchangeCache.Value peer = awaitPeerExchange(gateway.id(), subject.userId(), key);
            if (peer != null) return peer;
            throw new McpServiceException(
                    -32001, "OAuth token exchange is in progress on another Clever replica; retry the request");
        }

        try {
            existing = findDistributedExchangeToken(
                    gateway.id(), subject.userId(), key, Instant.now().getEpochSecond());
            if (existing != null) return existing;

            GatewayOAuthTokenExchangeCache.Value exchanged =
                    exchangeSubjectToken(gateway, config, subject.token(), audience, guard);
            long savedAt = Instant.now().getEpochSecond();
            if (!GatewayOAuthTokenExchangeCache.cacheable(exchanged, savedAt)) return exchanged;
            GatewayOAuthExchangeToken durable = new GatewayOAuthExchangeToken(
                    gateway.id(),
                    subject.userId(),
                    key.audienceFingerprint(),
                    key.exchangeKeyFingerprint(),
                    exchanged.accessToken(),
                    exchanged.expiresAtEpochSeconds(),
                    savedAt,
                    savedAt);
            if (store.saveExchangeTokenIfLease(durable, leaseId)) {
                leaseOwned = false;
                return exchanged;
            }
            GatewayOAuthTokenExchangeCache.Value successor = awaitPeerExchange(gateway.id(), subject.userId(), key);
            if (successor != null) return successor;
            throw new McpServiceException(
                    -32001,
                    "OAuth token-exchange lease changed before the credential could be stored; retry the request");
        } finally {
            if (leaseOwned) releaseExchangeLeaseBestEffort(gateway.id(), subject.userId(), key, leaseId);
        }
    }

    private boolean distributedExchangeCacheAvailable() {
        return store != null && store.available() && store.supportsTokenExchangeCache();
    }

    private void cleanupExpiredExchangeTokensBestEffort(long now) {
        long next = nextExchangeCleanupEpochSeconds.get();
        if (now < next) return;
        long scheduled;
        try {
            scheduled = Math.addExact(now, 60L);
        } catch (ArithmeticException e) {
            scheduled = Long.MAX_VALUE;
        }
        if (!nextExchangeCleanupEpochSeconds.compareAndSet(next, scheduled)) return;
        try {
            store.deleteExpiredExchangeTokens(now);
        } catch (Exception ignored) {
            // Cache maintenance is opportunistic. Lookup/lease operations still determine whether this request can
            // proceed.
        }
    }

    private GatewayOAuthTokenExchangeCache.Value findDistributedExchangeToken(
            String gatewayId, String userId, GatewayOAuthTokenExchangeCache.Key key, long now) throws Exception {
        GatewayOAuthExchangeToken token = store.findExchangeToken(
                        gatewayId, userId, key.audienceFingerprint(), key.exchangeKeyFingerprint())
                .orElse(null);
        if (token == null) return null;
        GatewayOAuthTokenExchangeCache.Value value =
                new GatewayOAuthTokenExchangeCache.Value(token.accessToken(), token.expiresAt());
        if (!GatewayOAuthTokenExchangeCache.cacheable(value, now)) return null;
        metrics.durableCacheHit();
        return value;
    }

    private GatewayOAuthTokenExchangeCache.Value awaitPeerExchange(
            String gatewayId, String userId, GatewayOAuthTokenExchangeCache.Key key) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            Thread.sleep(100L);
            GatewayOAuthTokenExchangeCache.Value value = findDistributedExchangeToken(
                    gatewayId, userId, key, Instant.now().getEpochSecond());
            if (value != null) return value;
        }
        return null;
    }

    private long exchangeLeaseUntil(long now) {
        long attempts = (long) maxRetries + 1L;
        long requestBudgetMillis;
        try {
            requestBudgetMillis = Math.multiplyExact(requestTimeout.toMillis(), attempts);
        } catch (ArithmeticException e) {
            requestBudgetMillis = Long.MAX_VALUE;
        }
        long backoffBudgetMillis = 1_000L * Math.max(0L, maxRetries);
        long totalMillis;
        try {
            totalMillis = Math.addExact(requestBudgetMillis, backoffBudgetMillis);
        } catch (ArithmeticException e) {
            totalMillis = Long.MAX_VALUE;
        }
        long leaseSeconds = Math.max(
                30L,
                totalMillis == Long.MAX_VALUE
                        ? Long.MAX_VALUE
                        : (totalMillis + Math.min(9_999L, Long.MAX_VALUE - totalMillis)) / 1_000L);
        try {
            return Math.addExact(now, leaseSeconds);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private void releaseExchangeLeaseBestEffort(
            String gatewayId, String userId, GatewayOAuthTokenExchangeCache.Key key, String leaseId) {
        try {
            store.releaseExchangeLease(
                    gatewayId, userId, key.audienceFingerprint(), key.exchangeKeyFingerprint(), leaseId);
        } catch (Exception ignored) {
            // Lease expiry/takeover is the crash-recovery path. Do not mask the primary token-exchange result.
        }
    }

    private String tokenExchangeConfiguration(JsonNode config) throws McpServiceException {
        // This material is immediately SHA-256 fingerprinted by the cache key. Keeping all values here, including the
        // client secret, ensures credential rotation cannot reuse a token minted under the previous configuration.
        // The raw material is never retained by the cache.
        return String.join(
                "\u0000",
                requiredText(config, "token_url", "OAuth token-exchange token_url is required"),
                requiredText(config, "client_id", "OAuth token-exchange client_id is required"),
                requiredText(config, "client_secret", "OAuth token-exchange client_secret is required"),
                text(config, "token_endpoint_auth_method", "client_secret_basic")
                        .toLowerCase(Locale.ROOT),
                text(config, "subject_token_source", "inbound_user_jwt").toLowerCase(Locale.ROOT),
                text(config, "subject_token_type", "urn:ietf:params:oauth:token-type:jwt"),
                text(config, "requested_token_type", "urn:ietf:params:oauth:token-type:access_token"),
                scope(config.get("scopes")));
    }

    private GatewayOAuthTokenExchangeCache.Value exchangeSubjectToken(
            GatewayRecord gateway, JsonNode config, String subjectToken, String audience, DispatchGuard guard)
            throws Exception {
        try {
            List<FormField> fields = new ArrayList<>();
            fields.add(new FormField("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange"));
            fields.add(new FormField("subject_token", subjectToken));
            fields.add(new FormField(
                    "subject_token_type", text(config, "subject_token_type", "urn:ietf:params:oauth:token-type:jwt")));
            fields.add(new FormField(
                    "requested_token_type",
                    text(config, "requested_token_type", "urn:ietf:params:oauth:token-type:access_token")));
            fields.add(new FormField("audience", audience));
            String scopes = scope(config.get("scopes"));
            if (!scopes.isBlank()) fields.add(new FormField("scope", scopes));

            TokenEndpointResponse response = tokenRequest(gateway, config, fields, guard);
            if (!response.success()) throw tokenExchangeFailure(response);
            String accessToken = requireAccessToken(response.body());
            String tokenType = optionalText(response.body(), "token_type");
            if (tokenType == null) tokenType = "Bearer";
            if (!"bearer".equalsIgnoreCase(tokenType)) {
                throw new McpServiceException(-32001, "OAuth token exchange returned unsupported token_type");
            }
            String issuedType = optionalText(response.body(), "issued_token_type");
            String requestedType =
                    text(config, "requested_token_type", "urn:ietf:params:oauth:token-type:access_token");
            if (issuedType != null && !requestedType.equals(issuedType)) {
                throw new McpServiceException(-32001, "OAuth token exchange returned an unexpected issued_token_type");
            }
            Long expiresAt =
                    expiresAt(response.body().get("expires_in"), Instant.now().getEpochSecond());
            GatewayOAuthTokenExchangeCache.Value value =
                    new GatewayOAuthTokenExchangeCache.Value(accessToken, expiresAt);
            metrics.exchangeSucceeded();
            return value;
        } catch (Exception e) {
            if (!guard.rejected(e)) metrics.exchangeFailed();
            throw e;
        }
    }

    OAuthRuntimeMetrics metrics() {
        return metrics;
    }

    private SubjectToken resolveSubjectToken(
            GatewayRecord gateway, JsonNode config, Principal principal, String inboundAuthorization) throws Exception {
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()
                || principal.credentialType() == CredentialType.BOOTSTRAP_SESSION) {
            throw tokenExchangeAuthenticationRequired(gateway);
        }
        String source = text(config, "subject_token_source", "inbound_user_jwt").toLowerCase(Locale.ROOT);
        return switch (source) {
            case "inbound_user_jwt" ->
                new SubjectToken(principal.subject(), requireInboundJwt(gateway, inboundAuthorization));
            case "user_oauth_token" -> {
                requireStoreForTokenExchangeUserToken();
                GatewayOAuthToken token =
                        store.findToken(gateway.id(), principal.subject()).orElse(null);
                long now = Instant.now().getEpochSecond();
                if (token == null
                        || token.accessToken() == null
                        || token.accessToken().isBlank()
                        || (token.expiresAt() != null && token.expiresAt() <= now)) {
                    throw new McpServiceException(
                            -32004, "A current user OAuth access token is required as the token-exchange subject");
                }
                yield new SubjectToken(principal.subject(), token.accessToken());
            }
            default ->
                throw new McpServiceException(
                        -32001, "OAuth subject_token_source must be inbound_user_jwt or user_oauth_token");
        };
    }

    private String requireInboundJwt(GatewayRecord gateway, String authorization) throws McpServiceException {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw tokenExchangeAuthenticationRequired(gateway);
        }
        String token = authorization.substring(7).trim();
        if (token.length() > MAX_TOKEN_CHARS || !structurallyJwt(token)) {
            throw tokenExchangeAuthenticationRequired(gateway);
        }
        return token;
    }

    private static boolean structurallyJwt(String token) {
        if (token == null || token.isBlank()) return false;
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) return false;
        for (String part : parts) {
            if (part.isEmpty() || !part.matches("[A-Za-z0-9_-]+")) return false;
            try {
                Base64.getUrlDecoder().decode(part);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return true;
    }

    private void validateTokenExchangeConfig(JsonNode config) throws Exception {
        targetPolicy.validate(requiredText(config, "token_url", "OAuth token-exchange token_url is required"));
        requiredText(config, "target_audience", "OAuth token-exchange target_audience is required");
        requiredText(config, "client_id", "OAuth token-exchange client_id is required");
        requiredText(config, "client_secret", "OAuth token-exchange client_secret is required");
        String authMethod = text(config, "token_endpoint_auth_method", "client_secret_basic")
                .toLowerCase(Locale.ROOT);
        if (!("client_secret_basic".equals(authMethod) || "client_secret_post".equals(authMethod))) {
            throw new McpServiceException(
                    -32001,
                    "OAuth token-exchange token_endpoint_auth_method must be client_secret_basic or client_secret_post");
        }
        String source = text(config, "subject_token_source", "inbound_user_jwt").toLowerCase(Locale.ROOT);
        if (!("inbound_user_jwt".equals(source) || "user_oauth_token".equals(source))) {
            throw new McpServiceException(
                    -32001, "OAuth subject_token_source must be inbound_user_jwt or user_oauth_token");
        }
        validateTokenTypeUri(
                text(config, "subject_token_type", "urn:ietf:params:oauth:token-type:jwt"), "subject_token_type");
        validateTokenTypeUri(
                text(config, "requested_token_type", "urn:ietf:params:oauth:token-type:access_token"),
                "requested_token_type");
        scope(config.get("scopes"));
    }

    private static void validateTokenTypeUri(String value, String field) throws McpServiceException {
        try {
            URI uri = URI.create(value);
            if (!uri.isAbsolute() || uri.getScheme() == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw new McpServiceException(-32001, "OAuth " + field + " must be an absolute URI");
        }
    }

    private void requireStoreForTokenExchangeUserToken() throws McpServiceException {
        if (store == null || !store.available()) {
            throw new McpServiceException(
                    -32001, "A durable OAuth store is required for subject_token_source=user_oauth_token");
        }
    }

    private String authorizationCodeToken(
            GatewayRecord gateway, JsonNode config, Principal principal, DispatchGuard guard) throws Exception {
        requireStore();
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()) {
            throw authorizationRequired(gateway);
        }
        String userId = principal.subject();
        config = protectedResourceResolver.resolveForAuthorization(gateway, config, guard::check);
        String expectedIssuer = GatewayOAuthProtectedResourceResolver.selectedIssuer(config);
        GatewayOAuthToken current = store.findToken(gateway.id(), userId).orElse(null);
        if (current == null) throw authorizationRequired(gateway);
        if (!sameIssuer(expectedIssuer, current.issuer())) {
            // Fence the invalidation to the exact stale credential we inspected. A concurrent authorization
            // callback may publish a correctly issuer-bound successor between this read and deletion.
            if (store.deleteTokenIfAccessToken(gateway.id(), userId, current.accessToken())) {
                throw authorizationRequired(gateway);
            }
            GatewayOAuthToken replacement = usableCurrentToken(gateway.id(), userId, expectedIssuer);
            if (replacement != null) return replacement.accessToken();
            throw new McpServiceException(
                    -32001, "OAuth credential changed while issuer validation was in progress; retry the request");
        }
        config = clientResolver.resolve(gateway, config, false, guard::check);

        long now = Instant.now().getEpochSecond();
        if (freshBeyondSkew(current, now)) return current.accessToken();

        String leaseId = randomUrlSafe(24);
        boolean leaseOwned = tryAcquireRefreshLease(gateway.id(), userId, leaseId, now);
        if (!leaseOwned) {
            // A still-valid token is preferable to making every request wait during proactive refresh.
            if (notExpired(current, now)) return current.accessToken();
            GatewayOAuthToken peerResult = awaitPeerRefresh(gateway, userId, expectedIssuer);
            if (peerResult != null) return peerResult.accessToken();
            throw new McpServiceException(-32001, "OAuth token refresh is in progress; retry the request");
        }

        try {
            // Re-read after claiming. A peer may have completed a refresh between our first read and lease claim.
            current = store.findToken(gateway.id(), userId).orElse(null);
            if (current == null) throw authorizationRequired(gateway);
            if (!sameIssuer(expectedIssuer, current.issuer())) {
                if (store.deleteTokenIfRefreshLease(
                        gateway.id(), userId, leaseId, Instant.now().getEpochSecond())) leaseOwned = false;
                throw authorizationRequired(gateway);
            }
            now = Instant.now().getEpochSecond();
            if (freshBeyondSkew(current, now)) return current.accessToken();

            if (current.refreshToken() == null || current.refreshToken().isBlank()) {
                // Do not force early re-authorization merely because the token entered refresh skew.
                if (notExpired(current, now)) return current.accessToken();
                if (store.deleteTokenIfRefreshLease(
                        gateway.id(), userId, leaseId, Instant.now().getEpochSecond())) {
                    leaseOwned = false;
                    throw authorizationRequired(gateway);
                }
                GatewayOAuthToken replacement = usableCurrentToken(gateway.id(), userId, expectedIssuer);
                if (replacement != null) return replacement.accessToken();
                throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
            }

            List<FormField> fields = new ArrayList<>();
            fields.add(new FormField("grant_type", "refresh_token"));
            fields.add(new FormField("refresh_token", current.refreshToken()));
            addAudienceAndResources(fields, gateway, config);
            TokenEndpointResponse response = tokenRequest(gateway, config, fields, guard);
            if (!response.success()) {
                if (isInvalidGrant(response.body())) {
                    if (store.deleteTokenIfRefreshLease(
                            gateway.id(), userId, leaseId, Instant.now().getEpochSecond())) {
                        leaseOwned = false;
                        throw authorizationRequired(gateway);
                    }
                    GatewayOAuthToken replacement = usableCurrentToken(gateway.id(), userId, expectedIssuer);
                    if (replacement != null) return replacement.accessToken();
                    throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
                }
                throw tokenFailure(response, true);
            }

            GatewayOAuthToken refreshed = tokenFromResponse(
                    gateway.id(),
                    userId,
                    current.issuer(),
                    response.body(),
                    current,
                    Instant.now().getEpochSecond());
            if (store.saveRefreshedToken(refreshed, leaseId)) {
                leaseOwned = false;
                return refreshed.accessToken();
            }
            GatewayOAuthToken replacement = usableCurrentToken(gateway.id(), userId, expectedIssuer);
            if (replacement != null) return replacement.accessToken();
            throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
        } finally {
            if (leaseOwned) releaseRefreshLeaseBestEffort(gateway.id(), userId, leaseId);
        }
    }

    private boolean tryAcquireRefreshLease(String gatewayId, String userId, String leaseId, long now) throws Exception {
        long attempts = (long) maxRetries + 1L;
        long requestBudgetMillis = requestTimeout.toMillis() * attempts;
        long backoffBudgetMillis = 1_000L * Math.max(0L, maxRetries);
        long leaseSeconds = Math.max(30L, (requestBudgetMillis + backoffBudgetMillis + 9_999L) / 1_000L);
        long leaseUntil;
        try {
            leaseUntil = Math.addExact(now, leaseSeconds);
        } catch (ArithmeticException e) {
            leaseUntil = Long.MAX_VALUE;
        }
        return store.tryAcquireRefreshLease(gatewayId, userId, leaseId, now, leaseUntil);
    }

    private GatewayOAuthToken awaitPeerRefresh(GatewayRecord gateway, String userId, String expectedIssuer)
            throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            Thread.sleep(100L);
            GatewayOAuthToken latest = store.findToken(gateway.id(), userId).orElse(null);
            if (latest == null) throw authorizationRequired(gateway);
            if (!sameIssuer(expectedIssuer, latest.issuer())) throw authorizationRequired(gateway);
            if (notExpired(latest, Instant.now().getEpochSecond())) return latest;
        }
        return null;
    }

    private GatewayOAuthToken usableCurrentToken(String gatewayId, String userId, String expectedIssuer)
            throws Exception {
        GatewayOAuthToken latest = store.findToken(gatewayId, userId).orElse(null);
        if (latest == null || !sameIssuer(expectedIssuer, latest.issuer())) return null;
        return notExpired(latest, Instant.now().getEpochSecond()) ? latest : null;
    }

    private void releaseRefreshLeaseBestEffort(String gatewayId, String userId, String leaseId) {
        try {
            store.releaseRefreshLease(gatewayId, userId, leaseId);
        } catch (Exception ignored) {
            // Lease expiry is the crash/recovery path. Do not mask the primary OAuth result with cleanup failure.
        }
    }

    private boolean freshBeyondSkew(GatewayOAuthToken token, long now) {
        return token.expiresAt() == null || token.expiresAt() > now + refreshSkew.toSeconds();
    }

    private static boolean notExpired(GatewayOAuthToken token, long now) {
        return token.expiresAt() == null || token.expiresAt() > now;
    }

    private TokenEndpointResponse tokenRequest(GatewayRecord gateway, JsonNode config, List<FormField> baseFields)
            throws Exception {
        return tokenRequest(gateway, config, baseFields, null);
    }

    private TokenEndpointResponse tokenRequest(
            GatewayRecord gateway, JsonNode config, List<FormField> baseFields, DispatchGuard guard) throws Exception {
        List<OAuthTokenEndpointClient.FormField> fields = new ArrayList<>(baseFields.size());
        for (FormField field : baseFields)
            fields.add(new OAuthTokenEndpointClient.FormField(field.name(), field.value()));
        OAuthTokenEndpointClient.Response response =
                tokenEndpointClient.request(config, fields, guard == null ? null : guard::check);
        return new TokenEndpointResponse(response.status(), response.body());
    }

    private static final class DispatchGuard {
        private final McpUpstreamClient.PreDispatchAuthorizationCheck check;
        private Exception rejection;

        private DispatchGuard(McpUpstreamClient.PreDispatchAuthorizationCheck check) {
            this.check = check;
        }

        private void check() throws Exception {
            if (check == null) return;
            try {
                check.check();
            } catch (Exception failure) {
                rejection = failure;
                throw failure;
            }
        }

        private boolean rejected(Throwable failure) {
            return rejection == failure;
        }
    }

    private GatewayOAuthToken tokenFromResponse(
            String gatewayId, String userId, String issuer, JsonNode envelope, GatewayOAuthToken previous, long now)
            throws McpServiceException {
        String accessToken = requireAccessToken(envelope);
        String refreshToken = optionalText(envelope, "refresh_token");
        if (refreshToken != null && refreshToken.length() > MAX_TOKEN_CHARS) {
            throw new McpServiceException(-32001, "OAuth refresh_token exceeds the maximum supported length");
        }
        if (refreshToken == null && previous != null) refreshToken = previous.refreshToken();
        String tokenType = optionalText(envelope, "token_type");
        if (tokenType == null) tokenType = "Bearer";
        if (!"bearer".equalsIgnoreCase(tokenType)) {
            throw new McpServiceException(-32001, "OAuth token endpoint returned unsupported token_type");
        }
        Long expiresAt = expiresAt(envelope.get("expires_in"), now);
        if (expiresAt == null && previous != null && !accessToken.equals(previous.accessToken())) {
            // A refreshed token without expires_in is treated as unspecified lifetime, not as inheriting stale expiry.
            expiresAt = null;
        } else if (expiresAt == null && previous != null && accessToken.equals(previous.accessToken())) {
            expiresAt = previous.expiresAt();
        }
        List<String> scopes = responseScopes(envelope.get("scope"));
        if (scopes.isEmpty() && previous != null) scopes = previous.scopes();
        long createdAt = previous == null ? now : previous.createdAt();
        return new GatewayOAuthToken(
                gatewayId, userId, issuer, accessToken, refreshToken, "Bearer", expiresAt, scopes, createdAt, now);
    }

    private static Long expiresAt(JsonNode value, long now) throws McpServiceException {
        if (value == null || value.isNull()) return null;
        long seconds;
        if (value.isIntegralNumber()) {
            seconds = value.longValue();
        } else if (value.isTextual() && value.asText().matches("[0-9]+")) {
            try {
                seconds = Long.parseLong(value.asText());
            } catch (NumberFormatException e) {
                throw new McpServiceException(-32001, "OAuth expires_in is invalid");
            }
        } else {
            throw new McpServiceException(-32001, "OAuth expires_in must be a non-negative integer");
        }
        if (seconds < 0 || seconds > 10L * 365 * 24 * 60 * 60) {
            throw new McpServiceException(-32001, "OAuth expires_in is outside the supported range");
        }
        try {
            return Math.addExact(now, seconds);
        } catch (ArithmeticException e) {
            throw new McpServiceException(-32001, "OAuth expires_in overflow");
        }
    }

    private static List<String> responseScopes(JsonNode value) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (value.isTextual()) {
            String raw = value.asText().trim();
            return raw.isEmpty() ? List.of() : List.of(raw.split("\\s+"));
        }
        if (value.isArray()) {
            List<String> result = new ArrayList<>();
            for (JsonNode item : value) {
                if (!item.isTextual() || item.asText().isBlank()) {
                    throw new McpServiceException(-32001, "OAuth scope response must contain strings");
                }
                result.add(item.asText().trim());
            }
            return List.copyOf(result);
        }
        throw new McpServiceException(-32001, "OAuth scope response must be a string or array");
    }

    private void addAudienceAndResources(List<FormField> fields, GatewayRecord gateway, JsonNode config)
            throws Exception {
        String audience = optionalText(config, "audience");
        if (audience != null) fields.add(new FormField("audience", audience));
        if (config.path("omit_resource").asBoolean(false)) return;
        List<String> configured = resources(config.get("resource"));
        // Preserve the 0.3.11/ContextForge compatibility rule: an explicit audience suppresses derived resource.
        if (!configured.isEmpty()) {
            for (String resource : configured) fields.add(new FormField("resource", resource));
        } else if (audience == null) {
            fields.add(new FormField("resource", origin(targetPolicy.validate(gateway.url()))));
        }
    }

    private static McpServiceException authorizationRequired(GatewayRecord gateway) {
        ObjectNode data = JSON.createObjectNode();
        data.put("oauth_authorization_required", true);
        data.put("gateway_id", gateway.id());
        data.put("authorize_url", "/oauth/authorize/" + gateway.id());
        return new McpServiceException(-32004, "OAuth authorization is required for this Gateway and user", data);
    }

    private static McpServiceException tokenExchangeAuthenticationRequired(GatewayRecord gateway) {
        ObjectNode data = JSON.createObjectNode();
        data.put("oauth_token_exchange_user_jwt_required", true);
        data.put("gateway_id", gateway.id());
        return new McpServiceException(
                -32004, "A verified inbound user JWT is required for OAuth token exchange", data);
    }

    private static McpServiceException tokenExchangeFailure(TokenEndpointResponse response) {
        String error = response.body() == null ? null : optionalTextUnchecked(response.body(), "error");
        String suffix = error == null ? "" : " (" + sanitizeError(error) + ")";
        return new McpServiceException(-32001, "OAuth token exchange failed with HTTP " + response.status() + suffix);
    }

    private static McpServiceException tokenFailure(TokenEndpointResponse response, boolean refresh) {
        String error = response.body() == null ? null : optionalTextUnchecked(response.body(), "error");
        String suffix = error == null ? "" : " (" + sanitizeError(error) + ")";
        return new McpServiceException(
                -32001,
                (refresh ? "OAuth token refresh" : "OAuth token request") + " failed with HTTP " + response.status()
                        + suffix);
    }

    private static boolean isInvalidGrant(JsonNode body) {
        return body != null && "invalid_grant".equals(optionalTextUnchecked(body, "error"));
    }

    private static String sanitizeError(String value) {
        String cleaned = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String requireAccessToken(JsonNode envelope) throws McpServiceException {
        String token = envelope == null ? null : optionalText(envelope, "access_token");
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_CHARS) {
            throw new McpServiceException(-32001, "OAuth token response has no valid access_token");
        }
        return token;
    }

    private static JsonNode oauthConfig(GatewayRecord gateway) throws McpServiceException {
        if (!"oauth".equals(gateway.authType())) {
            throw new IllegalArgumentException("Gateway does not use OAuth authentication");
        }
        JsonNode config = gateway.oauthConfig();
        if (config == null || !config.isObject()) {
            throw new McpServiceException(-32001, "OAuth Gateway has no oauth_config");
        }
        return config;
    }

    private static void requireAuthorizationCode(JsonNode config) throws McpServiceException {
        if (!"authorization_code".equalsIgnoreCase(text(config, "grant_type", "client_credentials"))) {
            throw new McpServiceException(-32001, "Gateway does not use OAuth authorization_code");
        }
    }

    private void requireStore() throws McpServiceException {
        if (store == null || !store.available()) {
            throw new McpServiceException(
                    -32001,
                    "CLEVER_ENCRYPTION_KEY and a durable OAuth store are required for authorization_code and DCR credentials");
        }
    }

    static String basic(String clientId, String clientSecret) {
        return OAuthTokenEndpointClient.basic(clientId, clientSecret);
    }

    static String origin(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port < 0
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        String host = uri.getHost();
        if (host.indexOf(':') >= 0 && !(host.startsWith("[") && host.endsWith("]"))) host = "[" + host + "]";
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + host + (defaultPort ? "" : ":" + port);
    }

    static String encodeForm(List<FormField> fields) {
        return fields.stream()
                .map(f -> percentEncode(f.name()) + "=" + percentEncode(f.value()))
                .collect(java.util.stream.Collectors.joining("&"));
    }

    private static URI appendQuery(URI uri, List<FormField> fields) throws McpServiceException {
        String encoded = encodeForm(fields);
        String value = uri.toString() + (uri.getRawQuery() == null ? "?" : "&") + encoded;
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new McpServiceException(-32001, "Unable to construct OAuth authorization URL");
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
            throw new McpServiceException(
                    -32001, "OAuth redirect_uri must be an absolute HTTP(S) URI without userinfo or fragment");
        }
    }

    private static List<String> resources(JsonNode value) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (value.isTextual()) {
            String text = value.asText().trim();
            return text.isEmpty() ? List.of() : List.of(text);
        }
        if (!value.isArray()) throw new McpServiceException(-32001, "OAuth resource must be a string or array");
        List<String> resources = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(-32001, "OAuth resource must contain non-empty strings");
            }
            resources.add(item.asText().trim());
        }
        return List.copyOf(resources);
    }

    private static String scope(JsonNode value) throws McpServiceException {
        if (value == null || value.isNull()) return "";
        if (value.isTextual()) return value.asText().trim();
        if (!value.isArray()) throw new McpServiceException(-32001, "OAuth scopes must be a string or array");
        List<String> scopes = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(-32001, "OAuth scopes must contain non-empty strings");
            }
            scopes.add(item.asText().trim());
        }
        return String.join(" ", scopes);
    }

    private static String requiredText(JsonNode node, String field, String message) throws McpServiceException {
        String value = optionalText(node, field);
        if (value == null || value.isBlank()) throw new McpServiceException(-32001, message);
        return value;
    }

    private static String text(JsonNode node, String field, String fallback) throws McpServiceException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new McpServiceException(-32001, "OAuth " + field + " must be a non-empty string");
        }
        return value.asText().trim();
    }

    private static String optionalText(JsonNode node, String field) throws McpServiceException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new McpServiceException(-32001, "OAuth " + field + " must be a string");
        String result = value.asText().trim();
        return result.isEmpty() ? null : result;
    }

    private static String optionalTextUnchecked(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String percentEncode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~') {
                encoded.append((char) c);
            } else {
                encoded.append('%');
                encoded.append(Character.toUpperCase(Character.forDigit((c >>> 4) & 0xf, 16)));
                encoded.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return encoded.toString();
    }

    private static String randomUrlSafe(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return base64Url(value);
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String stateHash(String state) {
        byte[] digest = sha256(state.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }

    public record AuthorizationStart(URI authorizationUri, long expiresAt) {}

    record ResolvedAccessToken(String accessToken, GatewayOAuthTokenExchangeCache.Key exchangeKey) {
        ResolvedAccessToken {
            if (accessToken == null || accessToken.isBlank()) {
                throw new IllegalArgumentException("OAuth access token must not be blank");
            }
        }
    }

    public record AuthorizationStatus(
            boolean authorized, boolean accessTokenExpired, boolean refreshable, Long expiresAt, List<String> scopes) {
        public AuthorizationStatus {
            scopes = List.copyOf(scopes == null ? List.of() : scopes);
        }
    }

    private record SubjectToken(String userId, String token) {}

    record FormField(String name, String value) {}

    private record TokenEndpointResponse(int status, JsonNode body) {
        boolean success() {
            return status >= 200 && status < 300;
        }
    }
}
