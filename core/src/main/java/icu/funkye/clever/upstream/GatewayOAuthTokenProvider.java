package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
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
import java.util.concurrent.locks.ReentrantLock;

/** Runtime OAuth acquisition, Authorization Code lifecycle, and RFC 8693 token exchange for Gateway upstream authentication. */
public final class GatewayOAuthTokenProvider implements OAuthCacheMaintenance.Periodic, AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_TOKEN_CHARS = 64 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final BoundedHttpClient client;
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
    private final GatewayOAuthClientCredentialsCache clientCredentialsCache = new GatewayOAuthClientCredentialsCache();
    private final GatewayOAuthCredentialCache<UserTokenSnapshot> userTokenCache;
    private final java.util.concurrent.ConcurrentHashMap<UserRefreshKey, java.util.concurrent.CompletableFuture<String>>
            userRefreshes = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<UserCredentialKey, SnapshotRefreshState> snapshotRefreshes =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<UserCredentialKey, RejectedRevision> rejectedRevisions =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<RejectedUserKey, RejectedUser> rejectedUserTokens =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore snapshotRefreshSlots = new java.util.concurrent.Semaphore(64);
    private final java.util.concurrent.Semaphore snapshotRefreshStateSlots;
    private final java.util.concurrent.Semaphore rejectedReloadSlots = new java.util.concurrent.Semaphore(64);
    private final java.util.concurrent.ExecutorService snapshotWorkers =
            java.util.concurrent.Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("clever-oauth-snapshot-", 0).factory());
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    // Reserve a denial slot before dispatching a refresh: an invalid_grant must never be forgotten on saturation.
    private final java.util.concurrent.Semaphore rejectedRevisionSlots;
    private final OAuthRuntimeMetrics metrics;
    private java.util.Iterator<java.util.Map.Entry<UserCredentialKey, RejectedRevision>> rejectedSweep;
    private java.util.Iterator<java.util.Map.Entry<UserCredentialKey, SnapshotRefreshState>> refreshSweep;
    private java.util.Iterator<java.util.Map.Entry<RejectedUserKey, RejectedUser>> rejectedUserSweep;

    private record UserRefreshKey(
            String gatewayId, String userId, String endpointBinding, String rejectedFingerprint) {}

    private record UserCredentialKey(String gatewayId, String userId) {}

    private record RejectedUserKey(UserCredentialKey credential, String revision) {}

    private static final class RejectedUser {
        private final ReentrantLock lock = new ReentrantLock();

        final GatewayOAuthToken token;
        final java.util.concurrent.atomic.AtomicBoolean deleting = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean loading = new java.util.concurrent.atomic.AtomicBoolean();
        volatile boolean denied;
        int owners;
        volatile long retryAt;

        RejectedUser(GatewayOAuthToken token) {
            this.token = token;
        }
    }

    private record UserTokenSnapshot(GatewayOAuthToken token, boolean refreshable) {}

    private static final class RejectedRevision {
        final String revision;
        final java.util.concurrent.atomic.AtomicBoolean loading = new java.util.concurrent.atomic.AtomicBoolean();
        volatile long retryAt;

        RejectedRevision(String revision) {
            this.revision = revision;
        }
    }

    private static final class SnapshotRefreshState {
        private final ReentrantLock lock = new ReentrantLock();

        boolean running;
        String revision;
        long retryAt;
        PendingSnapshotRefresh pending;
    }

    private record PendingSnapshotRefresh(
            GatewayRecord gateway,
            JsonNode config,
            String userId,
            String expectedIssuer,
            GatewayOAuthToken initial,
            GatewayOAuthToken rejected,
            McpUpstreamClient.PreDispatchAuthorizationCheck authorizationCheck) {}

    private record AuthorizationCodeCredential(String accessToken, String issuer, String revision) {}

    public GatewayOAuthTokenProvider(CleverConfig config) {
        this(config, null);
    }

    public GatewayOAuthTokenProvider(CleverConfig config, GatewayOAuthStore store) {
        this(config, store, new OAuthRuntimeMetrics());
    }

    public GatewayOAuthTokenProvider(CleverConfig config, GatewayOAuthStore store, OAuthRuntimeMetrics metrics) {
        this(config, store, metrics, null);
    }

    public GatewayOAuthTokenProvider(
            CleverConfig config, GatewayOAuthStore store, OAuthRuntimeMetrics metrics, ApacheHttpRuntime runtime) {
        BoundedHttpClient httpClient = BoundedHttpClient.open(runtime, config.upstreamConnectTimeout());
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
        this.rejectedRevisionSlots = new java.util.concurrent.Semaphore(10_000);
        this.snapshotRefreshStateSlots = new java.util.concurrent.Semaphore(10_000);
        this.stateTtl = config.oauthStateTtl();
        this.refreshSkew = config.oauthRefreshSkew();
        this.clientResolver = new GatewayOAuthClientResolver(
                httpClient, requestTimeout, maxResponseBytes, maxRetries, policy, store, config);
        this.protectedResourceResolver = new GatewayOAuthProtectedResourceResolver(
                httpClient, requestTimeout, maxResponseBytes, maxRetries, policy, config);
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tokenExchangeCache =
                new GatewayOAuthTokenExchangeCache(config.oauthTokenExchangeMaxCacheEntries(), this.metrics);
        GatewayOAuthCredentialCacheSettings cacheSettings = GatewayOAuthCredentialCacheSettings.userFromSystem();
        this.userTokenCache = store == null
                ? null
                : new GatewayOAuthCredentialCache<>(
                        (gatewayId, userId) ->
                                store.findToken(gatewayId, userId).map(GatewayOAuthTokenProvider::userTokenSnapshot),
                        cacheSettings.maxAge(),
                        cacheSettings.maxEntries(),
                        value -> notExpired(value.token(), Instant.now().getEpochSecond()),
                        value -> hasExpired(value.token(), Instant.now().getEpochSecond()));
        if (store != null) OAuthCacheMaintenance.registerPeriodic(this);
    }

    GatewayOAuthTokenProvider(
            BoundedHttpClient client,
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
            BoundedHttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            Duration stateTtl,
            Duration refreshSkew) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                stateTtl,
                refreshSkew,
                Duration.ofSeconds(300));
    }

    GatewayOAuthTokenProvider(
            BoundedHttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            Duration stateTtl,
            Duration refreshSkew,
            Duration userTokenCacheTtl) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                stateTtl,
                refreshSkew,
                userTokenCacheTtl,
                10_000);
    }

    GatewayOAuthTokenProvider(
            BoundedHttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            Duration stateTtl,
            Duration refreshSkew,
            Duration userTokenCacheTtl,
            int rejectedRevisionCapacity) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                store,
                stateTtl,
                refreshSkew,
                userTokenCacheTtl,
                rejectedRevisionCapacity,
                10_000);
    }

    GatewayOAuthTokenProvider(
            BoundedHttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthStore store,
            Duration stateTtl,
            Duration refreshSkew,
            Duration userTokenCacheTtl,
            int rejectedRevisionCapacity,
            int refreshStateCapacity) {
        if (rejectedRevisionCapacity <= 0)
            throw new IllegalArgumentException("OAuth rejection capacity must be positive");
        if (refreshStateCapacity <= 0)
            throw new IllegalArgumentException("OAuth refresh state capacity must be positive");
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRetries = maxRetries;
        this.targetPolicy = targetPolicy;
        this.tokenEndpointClient =
                new OAuthTokenEndpointClient(client, requestTimeout, maxResponseBytes, maxRetries, targetPolicy);
        this.store = store;
        this.rejectedRevisionSlots = new java.util.concurrent.Semaphore(rejectedRevisionCapacity);
        this.snapshotRefreshStateSlots = new java.util.concurrent.Semaphore(refreshStateCapacity);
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
        this.tokenExchangeCache = new GatewayOAuthTokenExchangeCache(10_000, this.metrics);
        this.userTokenCache = store == null
                ? null
                : new GatewayOAuthCredentialCache<>(
                        (gatewayId, userId) ->
                                store.findToken(gatewayId, userId).map(GatewayOAuthTokenProvider::userTokenSnapshot),
                        userTokenCacheTtl,
                        10_000,
                        value -> notExpired(value.token(), Instant.now().getEpochSecond()),
                        value -> hasExpired(value.token(), Instant.now().getEpochSecond()));
        if (store != null) OAuthCacheMaintenance.registerPeriodic(this);
    }

    // As in AISIX, retain the access token locally; read refresh credentials from the store when needed.
    static GatewayOAuthToken accessTokenSnapshot(GatewayOAuthToken token) {
        return new GatewayOAuthToken(
                token.gatewayId(),
                token.userId(),
                token.issuer(),
                token.accessToken(),
                null,
                token.tokenType(),
                token.expiresAt(),
                token.scopes(),
                token.createdAt(),
                token.updatedAt(),
                token.endpointBinding(),
                token.storageRevision());
    }

    private static UserTokenSnapshot userTokenSnapshot(GatewayOAuthToken token) {
        return new UserTokenSnapshot(
                accessTokenSnapshot(token),
                token.refreshToken() != null && !token.refreshToken().isBlank());
    }

    /** AISIX-style binding to the configured upstream and token endpoint, without retaining either in the key. */
    static String endpointBinding(GatewayRecord gateway) throws McpServiceException {
        String url = gateway.url();
        if (url == null || url.isBlank()) throw new McpServiceException(-32001, "OAuth Gateway URL is invalid");
        String tokenUrl = optionalText(oauthConfig(gateway), "token_url");
        if (tokenUrl == null) tokenUrl = "";
        String material = "clever-oauth-endpoint-v1:" + url.length() + ":" + url + tokenUrl.length() + ":" + tokenUrl;
        return icu.funkye.clever.persistence.StableKeyHash.sha256(material);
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
        try (ResolvedAccessToken token = resolveAccessToken(gateway, principal, inboundAuthorization)) {
            return token.accessToken();
        }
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
        return resolveAccessToken(gateway, principal, inboundAuthorization, beforeDispatch, null, false);
    }

    /** Resolve request credentials without waiting for a stored user-token cache load. */
    ResolvedAccessToken resolveDataPlaneAccessToken(
            GatewayRecord gateway,
            Principal principal,
            String inboundAuthorization,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        return resolveAccessToken(gateway, principal, inboundAuthorization, beforeDispatch, null, true);
    }

    ResolvedAccessToken resolveUserAfterUnauthorized(
            GatewayRecord gateway,
            Principal principal,
            ResolvedAccessToken rejected,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (rejected == null || !hasStorageRevision(rejected.userToken())) {
            throw new McpServiceException(
                    -32001, "OAuth credential revision is unavailable; reauthorization is required");
        }
        return resolveAccessToken(gateway, principal, null, beforeDispatch, rejected.userToken(), false);
    }

    /** The production snapshot route never waits for a user-token refresh after a 401. */
    ResolvedAccessToken resolveDataPlaneUserAfterUnauthorized(
            GatewayRecord gateway,
            Principal principal,
            ResolvedAccessToken rejected,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (rejected == null || rejected.userToken() == null || principal == null || principal.subject() == null)
            throw new McpServiceException(
                    -32001, "OAuth credential revision is unavailable; reauthorization is required");
        recordRejectedUserToken(rejected, false);
        if (!hasStorageRevision(rejected.userToken()))
            throw new McpServiceException(
                    -32001, "OAuth credential revision is unavailable; reauthorization is required");
        return resolveAccessToken(gateway, principal, null, beforeDispatch, rejected.userToken(), true);
    }

    void discardDataPlaneRejectedUserToken(ResolvedAccessToken rejected) throws McpServiceException {
        if (rejected == null || rejected.userToken() == null)
            throw new McpServiceException(
                    -32001, "OAuth credential revision is unavailable; reauthorization is required");
        recordRejectedUserToken(rejected, true);
    }

    void markDataPlaneRejectedUserToken(ResolvedAccessToken rejected) throws McpServiceException {
        recordRejectedUserToken(rejected, false);
    }

    boolean isUserAuthorizationCode(GatewayRecord gateway) throws McpServiceException {
        JsonNode config = oauthConfig(gateway);
        return "authorization_code".equalsIgnoreCase(text(config, "grant_type", "client_credentials"));
    }

    void discardRejectedUserToken(GatewayRecord gateway, Principal principal, ResolvedAccessToken rejected)
            throws Exception {
        if (principal == null || principal.subject() == null || rejected == null || rejected.userToken() == null)
            return;
        invalidateUserToken(gateway.id(), principal.subject());
        if (!hasStorageRevision(rejected.userToken())) return;
        try {
            OAuthBackgroundWork.call(() -> store.deleteTokenIfCurrent(rejected.userToken()));
        } finally {
            invalidateUserToken(gateway.id(), principal.subject());
        }
    }

    private ResolvedAccessToken resolveAccessToken(
            GatewayRecord gateway,
            Principal principal,
            String inboundAuthorization,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch,
            GatewayOAuthToken rejected,
            boolean nonBlockingUserLookup)
            throws Exception {
        DispatchGuard guard = new DispatchGuard(beforeDispatch);
        guard.addCheck(this::requireOpen);
        try {
            guard.check();
            JsonNode config = oauthConfig(gateway);
            String grantType = text(config, "grant_type", "client_credentials").toLowerCase(Locale.ROOT);
            return switch (grantType) {
                case "client_credentials" -> {
                    var credential = clientCredentials(
                            gateway, clientResolver.resolve(gateway, config, false, guard::check, guard::add), guard);
                    yield new ResolvedAccessToken(credential.accessToken(), null, guard, credential.cacheKey());
                }
                case "authorization_code" -> {
                    AuthorizationCodeCredential credential =
                            authorizationCodeToken(gateway, config, principal, guard, rejected, nonBlockingUserLookup);
                    if (rejected != null) guard.check();
                    String expectedEndpoint = endpointBinding(gateway);
                    var pinned = pinUserToken(
                                    gateway.id(),
                                    principal.subject(),
                                    token -> expectedEndpoint.equals(token.endpointBinding())
                                            && sameIssuer(credential.issuer(), token.issuer())
                                            && notExpired(token, Instant.now().getEpochSecond()),
                                    nonBlockingUserLookup)
                            .orElseThrow(() -> authorizationRequired(gateway));
                    try {
                        if (nonBlockingUserLookup && !hasStorageRevision(pinned.value())) {
                            userTokenCache.refreshNonBlocking(gateway.id(), principal.subject());
                            throw new McpServiceException(-32001, "OAuth credential revision is unavailable");
                        }
                        requireKnownSuccessorRevision(rejected, pinned.value());
                        if ((rejected != null || nonBlockingUserLookup)
                                && !java.util.Objects.equals(
                                        credential.revision(), pinned.value().storageRevision()))
                            throw new McpServiceException(-32001, "OAuth credential changed before dispatch");
                    } catch (McpServiceException failure) {
                        pinned.lease().close();
                        throw failure;
                    }
                    if (!MessageDigest.isEqual(
                            credential.accessToken().getBytes(StandardCharsets.UTF_8),
                            pinned.value().accessToken().getBytes(StandardCharsets.UTF_8))) {
                        pinned.lease().close();
                        throw new McpServiceException(-32001, "OAuth credential changed before dispatch");
                    }
                    guard.add(pinned.lease());
                    UserCredentialKey key = new UserCredentialKey(gateway.id(), principal.subject());
                    observeRejectedRevision(key);
                    guard.addCheck(() -> requireNotRejected(key));
                    RejectedUser rejectedUser = null;
                    if (nonBlockingUserLookup) {
                        rejectedUser = reserveRejectedUserToken(pinned.value(), guard);
                    }
                    if (!sameIssuer(credential.issuer(), pinned.value().issuer())) {
                        pinned.lease().close();
                        throw new McpServiceException(-32001, "OAuth credential issuer changed before dispatch");
                    }
                    yield new ResolvedAccessToken(
                            credential.accessToken(), null, guard, null, pinned.value(), rejectedUser);
                }
                case "token-exchange" ->
                    tokenExchange(gateway, config, principal, inboundAuthorization, guard, nonBlockingUserLookup);
                default -> throw new McpServiceException(-32001, "Unsupported Gateway OAuth grant_type");
            };
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:298", failure);
            guard.close();
            throw failure;
        }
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
                now,
                endpointBinding(gateway));
        boolean saved;
        try {
            saved = store.saveAuthorizedToken(token, state.stateHash());
        } finally {
            invalidateUserToken(gateway.id(), state.userId());
        }
        if (!saved) {
            throw new McpServiceException(
                    -32001, "OAuth authorization was superseded before credential publication; restart authorization");
        }
        return token;
    }

    /**
     * Handles an RFC 9728 resource_metadata challenge after an upstream 401. This compatibility overload has no
     * credential revision, so it cannot safely remove a concurrently re-authorized credential. It rejects the
     * current request but does not prevent a later request from loading that credential again.
     */
    public void handleUnauthorizedChallenge(GatewayRecord gateway, Principal principal, HttpHeaders headers)
            throws Exception {
        handleUnauthorizedChallenge(gateway, principal, headers, null);
    }

    /**
     * Compatibility overload for callers that know only the bearer string. Reused token strings do not establish
     * credential identity, so the credential is not deleted and this overload cannot fence a later request.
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
        handleUnauthorizedChallengeForRevision(gateway, principal, headers, null, beforeDispatch);
    }

    void handleUnauthorizedChallenge(
            GatewayRecord gateway,
            Principal principal,
            HttpHeaders headers,
            ResolvedAccessToken rejected,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        handleUnauthorizedChallengeForRevision(
                gateway, principal, headers, rejected == null ? null : rejected.userToken(), beforeDispatch);
    }

    private void handleUnauthorizedChallengeForRevision(
            GatewayRecord gateway,
            Principal principal,
            HttpHeaders headers,
            GatewayOAuthToken rejectedRevision,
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
        invalidateUserToken(gateway.id(), principal.subject());
        if (store != null && hasStorageRevision(rejectedRevision)) {
            // Only a revision captured before dispatch can distinguish a successor that reused the same token.
            try {
                OAuthBackgroundWork.call(() -> store.deleteTokenIfCurrent(rejectedRevision));
            } finally {
                invalidateUserToken(gateway.id(), principal.subject());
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
        invalidateUserToken(gatewayId, userId);
        try {
            return store.deleteToken(gatewayId, userId);
        } finally {
            invalidateUserToken(gatewayId, userId);
        }
    }

    /** Invalidates this process's DCR snapshot around an administrative deletion. */
    public void invalidateRegisteredClient(String gatewayId, String issuer) {
        clientResolver.invalidateRegisteredClient(gatewayId, issuer);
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
        if (token == null || !endpointBinding(gateway).equals(token.endpointBinding()))
            return new AuthorizationStatus(false, false, false, null, List.of());
        long now = Instant.now().getEpochSecond();
        boolean expired = token.expiresAt() != null && token.expiresAt() <= now;
        boolean refreshable =
                token.refreshToken() != null && !token.refreshToken().isBlank();
        return new AuthorizationStatus(true, expired, refreshable, token.expiresAt(), token.scopes());
    }

    /**
     * Pins the caller's current, gateway-bound authorization-code token without refreshing or writing it.
     * Used only by post-authorization diagnostics, which must observe stored consent as-is.
     */
    ResolvedAccessToken readStoredAuthorizationCodeToken(GatewayRecord gateway, Principal principal) throws Exception {
        requireStore();
        JsonNode config = oauthConfig(gateway);
        requireAuthorizationCode(config);
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()
                || userTokenCache == null) {
            throw new McpServiceException(-32004, "A stored OAuth authorization is required");
        }
        String userId = principal.subject();
        UserCredentialKey key = new UserCredentialKey(gateway.id(), userId);
        observeRejectedRevision(key);
        String expectedEndpoint = endpointBinding(gateway);
        GatewayOAuthToken current = store.findToken(gateway.id(), userId).orElse(null);
        long now = Instant.now().getEpochSecond();
        if (current == null || !expectedEndpoint.equals(current.endpointBinding())) {
            throw new McpServiceException(-32004, "A stored OAuth authorization is required for this Gateway");
        }
        if (current.accessToken() == null || current.accessToken().isBlank() || !notExpired(current, now)) {
            throw new McpServiceException(-32004, "The stored OAuth authorization token is expired or invalid");
        }
        var pinned = pinUserToken(
                        gateway.id(),
                        userId,
                        token -> expectedEndpoint.equals(token.endpointBinding())
                                && current.accessToken().equals(token.accessToken())
                                && notExpired(token, Instant.now().getEpochSecond()),
                        false)
                .orElseThrow(() ->
                        new McpServiceException(-32004, "The stored OAuth authorization changed during validation"));
        DispatchGuard guard = new DispatchGuard(null);
        guard.add(pinned.lease());
        guard.addCheck(() -> requireNotRejected(key));
        return new ResolvedAccessToken(current.accessToken(), null, guard);
    }

    private ClientCredentialsToken clientCredentials(GatewayRecord gateway, JsonNode config, DispatchGuard guard)
            throws Exception {
        // Include the whole effective configuration and destination because Clever can derive a resource
        // from the Gateway URL. Only the digest, never the secret or URL, is retained as the cache key.
        String key =
                icu.funkye.clever.persistence.StableKeyHash.composite(gateway.url(), JSON.writeValueAsString(config));
        long now = System.nanoTime();
        var reservation = clientCredentialsCache.reserve(key, now);
        String cached = reservation.cached(now);
        if (cached != null) return new ClientCredentialsToken(cached, key);
        List<FormField> fields = new ArrayList<>();
        fields.add(new FormField("grant_type", "client_credentials"));
        String scope = scope(config.get("scopes"));
        if (!scope.isBlank()) fields.add(new FormField("scope", scope));
        addAudienceAndResources(fields, gateway, config);

        TokenEndpointResponse response = tokenRequest(gateway, config, fields, guard);
        if (!response.success()) throw tokenFailure(response, false);
        String token = requireAccessToken(response.body());
        clientCredentialsCache.publish(
                reservation, token, System.nanoTime(), clientCredentialsLifetime(response.body()));
        return new ClientCredentialsToken(token, key);
    }

    private static long clientCredentialsLifetime(JsonNode body) throws McpServiceException {
        JsonNode value = body.get("expires_in");
        if (value == null || value.isNull()) return 3600;
        java.math.BigInteger seconds;
        if (!value.isIntegralNumber()) {
            throw new McpServiceException(-32001, "OAuth expires_in must be a non-negative integer");
        }
        seconds = value.bigIntegerValue();
        if (seconds.signum() < 0 || seconds.bitLength() > 64)
            throw new McpServiceException(-32001, "OAuth expires_in must be a non-negative integer");
        return seconds.min(java.math.BigInteger.valueOf(30L * 24 * 3600)).longValue();
    }

    void invalidateClientCredentials(ResolvedAccessToken rejected) {
        if (rejected != null)
            clientCredentialsCache.invalidate(rejected.clientCredentialsKey(), rejected.accessToken());
    }

    private record ClientCredentialsToken(String accessToken, String cacheKey) {
        @Override
        public String toString() {
            return "ClientCredentialsToken[redacted]";
        }
    }

    private ResolvedAccessToken tokenExchange(
            GatewayRecord gateway,
            JsonNode config,
            Principal principal,
            String inboundAuthorization,
            DispatchGuard guard,
            boolean nonBlockingUserLookup)
            throws Exception {
        metrics.tokenExchangeAccess();
        validateTokenExchangeConfig(config);
        SubjectToken subject =
                resolveSubjectToken(gateway, config, principal, inboundAuthorization, guard, nonBlockingUserLookup);
        String audience = requiredText(config, "target_audience", "OAuth token-exchange target_audience is required");
        String cacheConfiguration = tokenExchangeConfiguration(config);
        // Preserve the established cache key for legacy and inbound-JWT exchanges.
        if (subject.revision() != null) cacheConfiguration += "\u0000" + subject.revision();
        GatewayOAuthTokenExchangeCache.Key key = GatewayOAuthTokenExchangeCache.key(
                gateway.id(), subject.userId(), audience, subject.token(), cacheConfiguration);
        GatewayOAuthTokenExchangeCache.Value value = tokenExchangeCache.getOrExchange(
                key, () -> exchangeSubjectToken(gateway, config, subject.token(), audience, guard), guard::retain);
        if (value.expiresAtEpochSeconds() != null) {
            guard.addCheck(() -> {
                if (value.expiresAtEpochSeconds() <= Instant.now().getEpochSecond()) {
                    throw new McpServiceException(-32001, "Exchanged OAuth credential expired before dispatch");
                }
            });
        }
        return new ResolvedAccessToken(value.accessToken(), key, guard);
    }

    /**
     * Request-path invalidation after a 401. The original hashed exchange key and exact rejected bearer are used so
     * a delayed response cannot evict a successor credential or a sibling trust fingerprint in the same audience.
     */
    boolean invalidateTokenExchange(ResolvedAccessToken rejected) throws Exception {
        if (rejected == null || rejected.exchangeKey() == null) return false;
        GatewayOAuthTokenExchangeCache.Key key = rejected.exchangeKey();
        OAuthBackgroundWork.call(() -> tokenExchangeCache.invalidateIfAccessToken(key, rejected.accessToken()));
        metrics.invalidation();
        return true;
    }

    /** Invalidate this replica's cached exchanges for the user/Gateway/audience. */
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
        OAuthBackgroundWork.call(() -> {
            tokenExchangeCache.invalidateScope(gateway.id(), principal.subject(), audience);
            return null;
        });
        metrics.invalidation();
        return true;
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
            long expiresAt = exchangeTokenExpiresAt(
                    response.body().get("expires_in"), Instant.now().getEpochSecond());
            GatewayOAuthTokenExchangeCache.Value value =
                    new GatewayOAuthTokenExchangeCache.Value(accessToken, expiresAt);
            metrics.exchangeSucceeded();
            return value;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:768", e);
            if (!guard.rejected(e)) metrics.exchangeFailed();
            throw e;
        }
    }

    /** AISIX accepts an unsigned integer or numeric string; absent/invalid values default to one hour. */
    static long exchangeTokenExpiresAt(JsonNode value, long now) {
        java.math.BigInteger seconds = null;
        try {
            if (value != null && value.isIntegralNumber()) seconds = value.bigIntegerValue();
            else if (value != null && value.isTextual()) {
                String text = value.asText().strip();
                int digits = text.startsWith("+") ? 1 : 0;
                int firstNonzero = -1;
                boolean valid = digits < text.length();
                for (int i = digits; i < text.length() && valid; i++) {
                    char c = text.charAt(i);
                    if (c < '0' || c > '9') valid = false;
                    else if (c != '0' && firstNonzero < 0) firstNonzero = i;
                }
                if (valid && firstNonzero < 0) seconds = java.math.BigInteger.ZERO;
                else if (valid && text.length() - firstNonzero <= 20)
                    seconds = new java.math.BigInteger(text.substring(firstNonzero));
            }
        } catch (NumberFormatException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:795", ignored);
            // AISIX treats a malformed expires_in as an unspecified lifetime.
        }
        if (seconds == null || seconds.signum() < 0 || seconds.bitLength() > 64) {
            seconds = java.math.BigInteger.valueOf(3600);
        }
        return now + seconds.min(java.math.BigInteger.valueOf(30L * 24 * 3600)).longValue();
    }

    OAuthRuntimeMetrics metrics() {
        return metrics;
    }

    private SubjectToken resolveSubjectToken(
            GatewayRecord gateway,
            JsonNode config,
            Principal principal,
            String inboundAuthorization,
            DispatchGuard guard,
            boolean nonBlockingUserLookup)
            throws Exception {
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
                new SubjectToken(principal.subject(), requireInboundJwt(gateway, inboundAuthorization), null);
            case "user_oauth_token" -> {
                requireStoreForTokenExchangeUserToken();
                UserCredentialKey key = new UserCredentialKey(gateway.id(), principal.subject());
                observeRejectedRevision(key);
                String expectedEndpoint = endpointBinding(gateway);
                var pinned = pinUserToken(
                                gateway.id(),
                                principal.subject(),
                                token -> expectedEndpoint.equals(token.endpointBinding())
                                        && notExpired(token, Instant.now().getEpochSecond()),
                                nonBlockingUserLookup)
                        .orElse(null);
                GatewayOAuthToken token = pinned == null ? null : pinned.value();
                long now = Instant.now().getEpochSecond();
                if (token == null
                        || !expectedEndpoint.equals(token.endpointBinding())
                        || token.accessToken() == null
                        || token.accessToken().isBlank()
                        || (token.expiresAt() != null && token.expiresAt() <= now)) {
                    if (pinned != null) pinned.lease().close();
                    throw new McpServiceException(
                            -32004, "A current user OAuth access token is required as the token-exchange subject");
                }
                if (nonBlockingUserLookup && !hasStorageRevision(token)) {
                    pinned.lease().close();
                    userTokenCache.refreshNonBlocking(gateway.id(), principal.subject());
                    throw new McpServiceException(-32001, "OAuth credential revision is unavailable");
                }
                guard.add(pinned.lease());
                guard.addCheck(() -> requireNotRejected(key));
                if (nonBlockingUserLookup) reserveRejectedUserToken(token, guard);
                yield new SubjectToken(
                        principal.subject(),
                        token.accessToken(),
                        nonBlockingUserLookup ? token.storageRevision() : null);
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:877", e);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:915", e);
            throw new McpServiceException(-32001, "OAuth " + field + " must be an absolute URI");
        }
    }

    private void requireStoreForTokenExchangeUserToken() throws McpServiceException {
        if (store == null || !store.available()) {
            throw new McpServiceException(
                    -32001, "A durable OAuth store is required for subject_token_source=user_oauth_token");
        }
    }

    private Optional<GatewayOAuthCredentialCache.Pinned<GatewayOAuthToken>> pinUserToken(
            String gatewayId, String userId, java.util.function.Predicate<GatewayOAuthToken> valid, boolean nonBlocking)
            throws Exception {
        var pinned = nonBlocking
                ? userTokenCache.findAndPinNonBlocking(gatewayId, userId, value -> valid.test(value.token()))
                : userTokenCache.findAndPin(gatewayId, userId, value -> valid.test(value.token()));
        return pinned.map(
                value -> new GatewayOAuthCredentialCache.Pinned<>(value.value().token(), value.lease()));
    }

    private AuthorizationCodeCredential authorizationCodeToken(
            GatewayRecord gateway,
            JsonNode config,
            Principal principal,
            DispatchGuard guard,
            GatewayOAuthToken rejected,
            boolean nonBlockingUserLookup)
            throws Exception {
        requireStore();
        if (principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()) {
            throw authorizationRequired(gateway);
        }
        String userId = principal.subject();
        observeRejectedRevision(new UserCredentialKey(gateway.id(), userId));
        if (rejected != null && !nonBlockingUserLookup) invalidateUserToken(gateway.id(), userId);
        config = protectedResourceResolver.resolveForAuthorization(gateway, config, guard::check);
        String expectedIssuer = GatewayOAuthProtectedResourceResolver.selectedIssuer(config);
        UserTokenSnapshot cached = (nonBlockingUserLookup
                        ? userTokenCache.findNonBlocking(gateway.id(), userId)
                        : userTokenCache.find(gateway.id(), userId))
                .orElse(null);
        if (cached == null) throw authorizationRequired(gateway);
        GatewayOAuthToken current = cached.token();
        if (nonBlockingUserLookup && !hasStorageRevision(current)) {
            // A 401 cannot be fenced safely without the identity of the dispatched row.
            // Do not send it; re-read asynchronously so a new authorization can recover.
            userTokenCache.refreshNonBlocking(gateway.id(), userId);
            throw new McpServiceException(-32001, "OAuth credential revision is unavailable");
        }
        requireKnownSuccessorRevision(rejected, current);
        if (!endpointBinding(gateway).equals(current.endpointBinding())) throw authorizationRequired(gateway);
        observeRejectedRevision(new UserCredentialKey(gateway.id(), userId));
        if (revisionChanged(rejected, current) && !sameIssuer(expectedIssuer, current.issuer()))
            throw authorizationRequired(gateway);
        if (!sameIssuer(expectedIssuer, current.issuer())) {
            if (nonBlockingUserLookup) {
                // Never delete here: a concurrent callback can publish a successor with the same access token.
                // The wrong issuer remains unusable; a bounded background read observes a replacement without
                // invalidating any newer local callback's cache cell.
                userTokenCache.refreshNonBlocking(gateway.id(), userId);
                throw authorizationRequired(gateway);
            }
            invalidateUserToken(gateway.id(), userId);
            if (!hasStorageRevision(current)) throw authorizationRequired(gateway);
            // Fence the invalidation to the exact stale credential we inspected. A concurrent authorization
            // callback may publish a correctly issuer-bound successor between this read and deletion.
            if (OAuthBackgroundWork.call(() -> store.deleteTokenIfCurrent(current))) {
                throw authorizationRequired(gateway);
            }
            GatewayOAuthToken replacement = usableCurrentToken(gateway, userId, expectedIssuer, rejected);
            if (replacement != null)
                return new AuthorizationCodeCredential(
                        replacement.accessToken(), expectedIssuer, replacement.storageRevision());
            throw new McpServiceException(
                    -32001, "OAuth credential changed while issuer validation was in progress; retry the request");
        }
        long now = Instant.now().getEpochSecond();
        boolean rejectedCurrent = isRejectedRevision(rejected, current);
        if (nonBlockingUserLookup && rejected == null && isRejectedUserToken(current)) {
            if (!rejectedUserDeletionPending(current))
                scheduleSnapshotRefresh(gateway, config, userId, expectedIssuer, current, current, guard.check);
            throw new McpServiceException(-32001, "OAuth credential was rejected; retry the request");
        }
        if (rejected != null && !rejectedCurrent && notExpired(current, now))
            return new AuthorizationCodeCredential(current.accessToken(), expectedIssuer, current.storageRevision());
        if (!rejectedCurrent && freshBeyondSkew(current, now))
            return new AuthorizationCodeCredential(current.accessToken(), expectedIssuer, current.storageRevision());
        if (nonBlockingUserLookup) {
            if (rejectedCurrent) {
                scheduleSnapshotRefresh(gateway, config, userId, expectedIssuer, current, rejected, guard.check);
                throw new McpServiceException(-32001, "OAuth token refresh is in progress; retry the request");
            }
            if (!cached.refreshable()) {
                if (notExpired(current, now))
                    return new AuthorizationCodeCredential(
                            current.accessToken(), expectedIssuer, current.storageRevision());
                userTokenCache.refreshNonBlocking(gateway.id(), userId);
                throw new McpServiceException(-32001, "OAuth access token expired; reauthorization is required");
            }
            if (current.storageRevision() == null) {
                throw new McpServiceException(-32001, "OAuth credential revision is unavailable");
            }
            scheduleSnapshotRefresh(gateway, config, userId, expectedIssuer, current, null, guard.check);
            if (notExpired(current, now))
                return new AuthorizationCodeCredential(
                        current.accessToken(), expectedIssuer, current.storageRevision());
            throw new McpServiceException(-32001, "OAuth token refresh is in progress; retry the request");
        }
        if (rejected == null
                && notExpired(current, now)
                && userTokenCache.servedDuringStoreFailure(gateway.id(), userId, cached, nonBlockingUserLookup)) {
            return new AuthorizationCodeCredential(current.accessToken(), expectedIssuer, current.storageRevision());
        }

        JsonNode resolvedConfig = clientResolver.resolve(gateway, config, false, guard::check, guard::add);
        GatewayOAuthToken initial = current;
        AutoCloseable workerGuard = guard.retain();
        var key = new UserRefreshKey(
                gateway.id(),
                userId,
                endpointBinding(gateway),
                rejected == null
                        ? ""
                        : icu.funkye.clever.persistence.StableKeyHash.sha256(
                                rejected.accessToken() + ":" + rejected.storageRevision()));
        var candidate = new java.util.concurrent.CompletableFuture<String>();
        var workerOwnsGuard = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CompletableFuture<String> result;
        try {
            result = OAuthBackgroundWork.call(() -> {
                var existing = userRefreshes.putIfAbsent(key, candidate);
                if (existing != null) {
                    workerGuard.close();
                    return existing;
                }
                workerOwnsGuard.set(true);
                try {
                    Thread.ofVirtual().name("clever-oauth-refresh").start(() -> {
                        try {
                            String refreshed = performAuthorizationCodeRefresh(
                                    gateway, resolvedConfig, userId, expectedIssuer, initial, rejected, guard);
                            userRefreshes.remove(key, candidate);
                            candidate.complete(refreshed);
                        } catch (Throwable failure) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:995",
                                    failure);
                            userRefreshes.remove(key, candidate);
                            candidate.completeExceptionally(failure);
                        } finally {
                            try {
                                workerGuard.close();
                            } catch (Exception ignored) {
                                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1004",
                                        ignored);
                                // This guard release does not throw.
                            }
                        }
                    });
                } catch (RuntimeException | Error failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1012",
                            failure);
                    userRefreshes.remove(key, candidate);
                    workerOwnsGuard.set(false);
                    workerGuard.close();
                    candidate.completeExceptionally(failure);
                    throw failure;
                }
                return candidate;
            });
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1024", failure);
            if (!workerOwnsGuard.get()) workerGuard.close();
            throw failure;
        }
        try {
            String access = result.get(requestTimeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            if (rejected != null) {
                GatewayOAuthToken selected = usableCurrentToken(gateway, userId, expectedIssuer, rejected);
                if (selected == null
                        || !MessageDigest.isEqual(
                                access.getBytes(StandardCharsets.UTF_8),
                                selected.accessToken().getBytes(StandardCharsets.UTF_8)))
                    throw new McpServiceException(-32001, "OAuth credential changed before dispatch");
                return new AuthorizationCodeCredential(access, expectedIssuer, selected.storageRevision());
            }
            return new AuthorizationCodeCredential(access, expectedIssuer, null);
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1032", interrupted);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (java.util.concurrent.TimeoutException timedOut) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1037", timedOut);
            if (rejected == null && notExpired(initial, Instant.now().getEpochSecond()))
                return new AuthorizationCodeCredential(
                        initial.accessToken(), expectedIssuer, initial.storageRevision());
            throw new McpServiceException(-32001, "OAuth token refresh is in progress; retry the request");
        } catch (java.util.concurrent.ExecutionException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1042", failed);
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("OAuth token refresh failed");
        }
    }

    private void observeRejectedRevision(UserCredentialKey key) throws McpServiceException {
        requireOpen();
        RejectedRevision blocked = rejectedRevisions.get(key);
        if (blocked == null) return;
        scheduleRejectedRevisionReload(key, blocked);
        throw new McpServiceException(-32001, "OAuth credential was rejected; reauthorization is required");
    }

    private void requireNotRejected(UserCredentialKey key) throws McpServiceException {
        requireOpen();
        if (rejectedRevisions.containsKey(key)) {
            throw new McpServiceException(-32001, "OAuth credential was rejected; reauthorization is required");
        }
    }

    private RejectedUserKey rejectedUserKey(GatewayOAuthToken token) {
        return new RejectedUserKey(
                new UserCredentialKey(token.gatewayId(), token.userId()),
                hasStorageRevision(token) ? token.storageRevision() : "");
    }

    private boolean isRejectedUserToken(GatewayOAuthToken token) {
        RejectedUserKey key = rejectedUserKey(token);
        RejectedUser exact = rejectedUserTokens.get(key);
        RejectedUser unknown = rejectedUserTokens.get(new RejectedUserKey(key.credential(), ""));
        return (exact != null && exact.denied) || (unknown != null && unknown.denied);
    }

    private boolean rejectedUserDeletionPending(GatewayOAuthToken token) {
        RejectedUserKey key = rejectedUserKey(token);
        RejectedUser exact = rejectedUserTokens.get(key);
        RejectedUser unknown = rejectedUserTokens.get(new RejectedUserKey(key.credential(), ""));
        return (exact != null && exact.denied && exact.deleting.get())
                || (unknown != null && unknown.denied && unknown.deleting.get());
    }

    private void requireNotRejectedUserToken(GatewayOAuthToken token) throws McpServiceException {
        requireOpen();
        if (isRejectedUserToken(token))
            throw new McpServiceException(-32001, "OAuth credential was rejected; reauthorization is required");
    }

    private RejectedUser reserveRejectedUserToken(GatewayOAuthToken token, DispatchGuard guard)
            throws McpServiceException {
        requireOpen();
        RejectedUserKey key = rejectedUserKey(token);
        for (; ; ) {
            requireNotRejectedUserToken(token);
            RejectedUser state = rejectedUserTokens.get(key);
            if (state == null) {
                RejectedUser candidate = new RejectedUser(token);
                RejectedUser previous = rejectedUserTokens.putIfAbsent(key, candidate);
                if (previous == null) state = candidate;
                else state = previous;
            }
            state.lock.lock();
            try {
                if (rejectedUserTokens.get(key) != state) continue;
                if (state.denied) throw new McpServiceException(-32001, "OAuth credential was rejected");
                state.owners++;
            } finally {
                state.lock.unlock();
            }
            RejectedUser selected = state;
            guard.add(new GatewayOAuthCredentialCache.Lease() {
                private final java.util.concurrent.atomic.AtomicBoolean released =
                        new java.util.concurrent.atomic.AtomicBoolean();

                @Override
                public void check() throws McpServiceException {
                    if (released.get() || selected.denied)
                        throw new McpServiceException(-32001, "OAuth credential was rejected");
                    requireNotRejectedUserToken(token);
                }

                @Override
                public void close() {
                    if (!released.compareAndSet(false, true)) return;
                    selected.lock.lock();
                    try {
                        selected.owners--;
                        if (selected.owners == 0 && !selected.denied) rejectedUserTokens.remove(key, selected);
                    } finally {
                        selected.lock.unlock();
                    }
                }
            });
            requireNotRejectedUserToken(token);
            return selected;
        }
    }

    private void recordRejectedUserToken(ResolvedAccessToken rejected, boolean delete) throws McpServiceException {
        requireOpen();
        if (rejected == null || rejected.userToken() == null || rejected.rejectedUser() == null)
            throw new McpServiceException(-32001, "OAuth credential rejection cannot be recorded");
        RejectedUserKey key = rejectedUserKey(rejected.userToken());
        RejectedUser blocked = rejected.rejectedUser();
        blocked.lock.lock();
        try {
            blocked.denied = true;
            if (delete) blocked.deleting.set(true);
        } finally {
            blocked.lock.unlock();
        }
        if (rejectedUserTokens.get(key) == blocked) scheduleRejectedUserReload(key, blocked);
    }

    private void scheduleRejectedUserReload(RejectedUserKey key, RejectedUser blocked) {
        if (closed.get()) return;
        long now = System.nanoTime();
        if ((blocked.retryAt != 0 && now - blocked.retryAt < 0) || !blocked.loading.compareAndSet(false, true)) return;
        if (!rejectedReloadSlots.tryAcquire()) {
            blocked.loading.set(false);
            return;
        }
        try {
            snapshotWorkers.execute(() -> {
                try {
                    requireOpen();
                    if (blocked.deleting.get() && hasStorageRevision(blocked.token))
                        store.deleteTokenIfCurrent(blocked.token);
                    GatewayOAuthToken latest = store.findToken(
                                    key.credential().gatewayId(),
                                    key.credential().userId())
                            .orElse(null);
                    if (latest == null
                            || (!key.revision().isEmpty()
                                    && hasStorageRevision(latest)
                                    && !key.revision().equals(latest.storageRevision()))) {
                        userTokenCache.invalidate(
                                key.credential().gatewayId(), key.credential().userId());
                        rejectedUserTokens.remove(key, blocked);
                    }
                } catch (Exception failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "OAuth rejected user credential reload", failure);
                } finally {
                    blocked.retryAt = System.nanoTime() + Duration.ofSeconds(1).toNanos();
                    blocked.loading.set(false);
                    rejectedReloadSlots.release();
                }
            });
        } catch (RuntimeException | Error failure) {
            blocked.loading.set(false);
            rejectedReloadSlots.release();
            if (closed.get() && failure instanceof java.util.concurrent.RejectedExecutionException) return;
            throw failure;
        }
    }

    /** Only schedules bounded background reads; the shared maintenance thread never waits on JDBC. */
    @Override
    public void maintain() {
        lock.lock();
        try {
            if (closed.get()) return;
            if (rejectedSweep == null || !rejectedSweep.hasNext())
                rejectedSweep = rejectedRevisions.entrySet().iterator();
            for (int i = 0; i < 256 && rejectedSweep.hasNext(); i++) {
                var entry = rejectedSweep.next();
                if (rejectedRevisions.get(entry.getKey()) == entry.getValue())
                    scheduleRejectedRevisionReload(entry.getKey(), entry.getValue());
            }
            if (rejectedUserSweep == null || !rejectedUserSweep.hasNext())
                rejectedUserSweep = rejectedUserTokens.entrySet().iterator();
            for (int i = 0; i < 256 && rejectedUserSweep.hasNext(); i++) {
                var entry = rejectedUserSweep.next();
                if (entry.getValue().denied && rejectedUserTokens.get(entry.getKey()) == entry.getValue())
                    scheduleRejectedUserReload(entry.getKey(), entry.getValue());
            }
            if (refreshSweep == null || !refreshSweep.hasNext())
                refreshSweep = snapshotRefreshes.entrySet().iterator();
            long now = System.nanoTime();
            for (int i = 0; i < 1024 && refreshSweep.hasNext(); i++) {
                var entry = refreshSweep.next();
                SnapshotRefreshState state = entry.getValue();
                state.lock.lock();
                try {
                    if (!state.running && now - state.retryAt >= 0 && snapshotRefreshes.remove(entry.getKey(), state))
                        snapshotRefreshStateSlots.release();
                } finally {
                    state.lock.unlock();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void scheduleRejectedRevisionReload(UserCredentialKey key, RejectedRevision blocked) {
        if (closed.get()) return;
        long now = System.nanoTime();
        if ((blocked.retryAt != 0 && now - blocked.retryAt < 0) || !blocked.loading.compareAndSet(false, true)) return;
        if (!rejectedReloadSlots.tryAcquire()) {
            blocked.loading.set(false);
            return;
        }
        try {
            snapshotWorkers.execute(() -> {
                try {
                    requireOpen();
                    // The read starts after denial was recorded; an older cached value is not evidence of a successor.
                    GatewayOAuthToken latest = findAuthoritativeToken(key.gatewayId(), key.userId());
                    if (latest == null
                            || (latest.storageRevision() != null
                                    && (!blocked.revision.equals(latest.storageRevision())
                                            || (!closed.get() && store.deleteTokenIfCurrent(latest))))) {
                        userTokenCache.invalidate(key.gatewayId(), key.userId());
                        if (rejectedRevisions.remove(key, blocked)) rejectedRevisionSlots.release();
                    }
                } catch (Exception failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error("OAuth rejected credential reload", failure);
                } finally {
                    blocked.retryAt = System.nanoTime() + Duration.ofSeconds(1).toNanos();
                    blocked.loading.set(false);
                    rejectedReloadSlots.release();
                }
            });
        } catch (RuntimeException | Error failure) {
            blocked.loading.set(false);
            rejectedReloadSlots.release();
            if (closed.get() && failure instanceof java.util.concurrent.RejectedExecutionException) return;
            throw failure;
        }
    }

    private void scheduleSnapshotRefresh(
            GatewayRecord gateway,
            JsonNode config,
            String userId,
            String expectedIssuer,
            GatewayOAuthToken initial,
            GatewayOAuthToken rejected,
            McpUpstreamClient.PreDispatchAuthorizationCheck authorizationCheck) {
        if (closed.get()) return;
        var key = new UserCredentialKey(gateway.id(), userId);
        SnapshotRefreshState state = snapshotRefreshes.get(key);
        if (state == null) {
            if (!snapshotRefreshStateSlots.tryAcquire()) return;
            SnapshotRefreshState candidate = new SnapshotRefreshState();
            SnapshotRefreshState existing = snapshotRefreshes.putIfAbsent(key, candidate);
            if (existing == null) state = candidate;
            else {
                snapshotRefreshStateSlots.release();
                state = existing;
            }
        }
        state.lock.lock();
        try {
            if (snapshotRefreshes.get(key) != state) return;
            if (state.running) {
                if (rejected != null)
                    state.pending = new PendingSnapshotRefresh(
                            gateway, config, userId, expectedIssuer, initial, rejected, authorizationCheck);
                return;
            }
            if (java.util.Objects.equals(state.revision, initial.storageRevision())
                    && System.nanoTime() - state.retryAt < 0) return;
            state.running = true;
            state.revision = initial.storageRevision();
        } finally {
            state.lock.unlock();
        }
        if (!snapshotRefreshSlots.tryAcquire()) {
            state.lock.lock();
            try {
                state.running = false;
                state.retryAt = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            } finally {
                state.lock.unlock();
            }
            return;
        }
        if (!rejectedRevisionSlots.tryAcquire()) {
            snapshotRefreshSlots.release();
            state.lock.lock();
            try {
                state.running = false;
                state.retryAt = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            } finally {
                state.lock.unlock();
            }
            return;
        }
        SnapshotRefreshState selectedState = state;
        try {
            snapshotWorkers.execute(() -> {
                var denialRetainsSlot = new java.util.concurrent.atomic.AtomicBoolean();
                try (var backgroundGuard = new DispatchGuard(() -> {
                    requireOpen();
                    if (authorizationCheck != null) authorizationCheck.check();
                })) {
                    backgroundGuard.check();
                    JsonNode resolved = clientResolver.resolve(
                            gateway, config, false, backgroundGuard::check, backgroundGuard::add);
                    performAuthorizationCodeRefresh(
                            gateway, resolved, userId, expectedIssuer, initial, rejected, backgroundGuard, invalid -> {
                                var credentialKey = new UserCredentialKey(gateway.id(), userId);
                                if (rejectedRevisions.putIfAbsent(
                                                credentialKey, new RejectedRevision(invalid.storageRevision()))
                                        == null) {
                                    denialRetainsSlot.set(true);
                                }
                            });
                } catch (Throwable failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error("OAuth snapshot background refresh", failure);
                } finally {
                    PendingSnapshotRefresh pending;
                    selectedState.lock.lock();
                    try {
                        pending = selectedState.pending;
                        selectedState.pending = null;
                        selectedState.retryAt = pending == null
                                ? System.nanoTime() + Duration.ofSeconds(1).toNanos()
                                : 0;
                        selectedState.running = false;
                    } finally {
                        selectedState.lock.unlock();
                    }
                    if (!denialRetainsSlot.get()) rejectedRevisionSlots.release();
                    snapshotRefreshSlots.release();
                    if (denialRetainsSlot.get()) {
                        RejectedRevision blocked = rejectedRevisions.get(key);
                        if (blocked != null) scheduleRejectedRevisionReload(key, blocked);
                    }
                    if (pending != null && !closed.get())
                        scheduleSnapshotRefresh(
                                pending.gateway(),
                                pending.config(),
                                pending.userId(),
                                pending.expectedIssuer(),
                                pending.initial(),
                                pending.rejected(),
                                pending.authorizationCheck());
                }
            });
        } catch (RuntimeException | Error failure) {
            selectedState.lock.lock();
            try {
                selectedState.running = false;
                selectedState.retryAt =
                        System.nanoTime() + Duration.ofSeconds(1).toNanos();
            } finally {
                selectedState.lock.unlock();
            }
            rejectedRevisionSlots.release();
            snapshotRefreshSlots.release();
            if (closed.get() && failure instanceof java.util.concurrent.RejectedExecutionException) return;
            throw failure;
        }
    }

    private void requireOpen() throws McpServiceException {
        if (closed.get()) throw new McpServiceException(-32001, "OAuth provider is shutting down");
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        OAuthCacheMaintenance.unregisterPeriodic(this);
        snapshotWorkers.shutdownNow();
        try {
            snapshotWorkers.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private String performAuthorizationCodeRefresh(
            GatewayRecord gateway,
            JsonNode config,
            String userId,
            String expectedIssuer,
            GatewayOAuthToken current,
            GatewayOAuthToken rejected,
            DispatchGuard guard)
            throws Exception {
        return performAuthorizationCodeRefresh(gateway, config, userId, expectedIssuer, current, rejected, guard, null);
    }

    private String performAuthorizationCodeRefresh(
            GatewayRecord gateway,
            JsonNode config,
            String userId,
            String expectedIssuer,
            GatewayOAuthToken current,
            GatewayOAuthToken rejected,
            DispatchGuard guard,
            java.util.function.Consumer<GatewayOAuthToken> invalidGrant)
            throws Exception {
        long now;
        String leaseId = OAuthBackgroundWork.call(() -> randomUrlSafe(24));
        long refreshStarted = System.nanoTime();
        boolean leaseOwned;
        try {
            leaseOwned = tryAcquireRefreshLease(
                    gateway.id(), userId, leaseId, Instant.now().getEpochSecond());
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1068", interrupted);
            throw interrupted;
        } catch (Exception storeFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1072", storeFailure);
            if (rejected == null && notExpired(current, Instant.now().getEpochSecond())) return current.accessToken();
            throw storeFailure;
        }
        if (!leaseOwned) {
            GatewayOAuthToken peerResult;
            try {
                peerResult = awaitPeerRefresh(gateway, userId, expectedIssuer, current, rejected);
            } catch (McpServiceException | InterruptedException rejectedOrInterrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1082",
                        rejectedOrInterrupted);
                throw rejectedOrInterrupted;
            } catch (Exception storageFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1087",
                        storageFailure);
                if (rejected == null && notExpired(current, Instant.now().getEpochSecond()))
                    return current.accessToken();
                throw storageFailure;
            }
            if (peerResult != null) {
                if (invalidGrant == null
                        || !java.util.Objects.equals(current.storageRevision(), peerResult.storageRevision()))
                    invalidateUserToken(gateway.id(), userId);
                return peerResult.accessToken();
            }
            if (rejected == null && notExpired(current, Instant.now().getEpochSecond())) return current.accessToken();
            throw new McpServiceException(-32001, "OAuth token refresh is in progress; retry the request");
        }

        boolean invalidateAfter = invalidGrant == null;
        String initialRevision = current.storageRevision();
        try {
            // Re-read after claiming. A peer may have completed a refresh between our first read and lease claim.
            current = findAuthoritativeToken(gateway.id(), userId);
            if (current == null) {
                if (invalidGrant != null) userTokenCache.invalidate(gateway.id(), userId);
                throw authorizationRequired(gateway);
            }
            requireKnownSuccessorRevision(rejected, current);
            if (invalidGrant != null && current.storageRevision() == null)
                throw new McpServiceException(-32001, "OAuth credential revision is unavailable");
            if (invalidGrant != null && !java.util.Objects.equals(initialRevision, current.storageRevision())) {
                userTokenCache.invalidate(gateway.id(), userId);
                invalidateAfter = true;
                throw new McpServiceException(-32001, "OAuth credential changed before background refresh");
            }
            if (!endpointBinding(gateway).equals(current.endpointBinding())) throw authorizationRequired(gateway);
            if (revisionChanged(rejected, current) && !sameIssuer(expectedIssuer, current.issuer()))
                throw authorizationRequired(gateway);
            if (!sameIssuer(expectedIssuer, current.issuer())) {
                if (deleteTokenWithRefreshLease(gateway.id(), userId, leaseId)) leaseOwned = false;
                throw authorizationRequired(gateway);
            }
            now = Instant.now().getEpochSecond();
            if (rejected != null && !isRejectedRevision(rejected, current) && notExpired(current, now))
                return current.accessToken();
            if (freshBeyondSkew(current, now) && (rejected == null || !isRejectedRevision(rejected, current)))
                return current.accessToken();

            if (current.refreshToken() == null || current.refreshToken().isBlank()) {
                // Do not force early re-authorization merely because the token entered refresh skew.
                if (rejected == null && notExpired(current, now)) return current.accessToken();
                if (deleteTokenWithRefreshLease(gateway.id(), userId, leaseId)) {
                    leaseOwned = false;
                    throw authorizationRequired(gateway);
                }
                GatewayOAuthToken replacement = usableCurrentToken(gateway, userId, expectedIssuer, rejected);
                if (replacement != null) return replacement.accessToken();
                throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
            }

            List<FormField> fields = new ArrayList<>();
            fields.add(new FormField("grant_type", "refresh_token"));
            fields.add(new FormField("refresh_token", current.refreshToken()));
            addAudienceAndResources(fields, gateway, config);
            long refreshRemaining = Duration.ofSeconds(55).toNanos() - (System.nanoTime() - refreshStarted);
            if (refreshRemaining <= 0) {
                if (rejected == null && notExpired(current, Instant.now().getEpochSecond()))
                    return current.accessToken();
                throw new McpServiceException(-32001, "OAuth refresh lease deadline exceeded");
            }
            Duration refreshTimeout = Duration.ofNanos(Math.min(requestTimeout.toNanos(), refreshRemaining));
            TokenEndpointResponse response;
            try {
                response = tokenRequest(gateway, config, fields, guard, refreshTimeout);
            } catch (OAuthFenceDenied denied) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1142", denied);
                throw denied.failure;
            } catch (java.io.IOException transportFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1146",
                        transportFailure);
                if (rejected == null && notExpired(current, Instant.now().getEpochSecond()))
                    return current.accessToken();
                throw transportFailure;
            }
            if (!response.success()) {
                if (isInvalidGrant(response.body())) {
                    if (invalidGrant != null) {
                        invalidGrant.accept(current);
                        invalidateAfter = true;
                    }
                    if (deleteTokenWithRefreshLease(gateway.id(), userId, leaseId)) {
                        leaseOwned = false;
                        throw authorizationRequired(gateway);
                    }
                    GatewayOAuthToken replacement = usableCurrentToken(gateway, userId, expectedIssuer, rejected);
                    if (replacement != null) return replacement.accessToken();
                    throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
                }
                if (rejected == null && notExpired(current, Instant.now().getEpochSecond())) {
                    return current.accessToken();
                }
                throw tokenFailure(response, true);
            }

            GatewayOAuthToken refreshed = tokenFromResponse(
                    gateway.id(),
                    userId,
                    current.issuer(),
                    response.body(),
                    current,
                    Instant.now().getEpochSecond(),
                    current.endpointBinding());
            if (OAuthBackgroundWork.call(() -> store.saveRefreshedToken(refreshed, leaseId))) {
                leaseOwned = false;
                invalidateAfter = true;
                return refreshed.accessToken();
            }
            GatewayOAuthToken replacement = usableCurrentToken(gateway, userId, expectedIssuer, rejected);
            if (invalidGrant != null
                    && (replacement == null
                            || !java.util.Objects.equals(initialRevision, replacement.storageRevision()))) {
                userTokenCache.invalidate(gateway.id(), userId);
                invalidateAfter = true;
            }
            if (replacement != null) return replacement.accessToken();
            throw new McpServiceException(-32001, "OAuth token refresh ownership changed; retry the request");
        } finally {
            if (leaseOwned) releaseRefreshLeaseBestEffort(gateway.id(), userId, leaseId);
            if (invalidateAfter) invalidateUserToken(gateway.id(), userId);
        }
    }

    private boolean tryAcquireRefreshLease(String gatewayId, String userId, String leaseId, long now) throws Exception {
        long leaseUntil;
        try {
            leaseUntil = Math.addExact(now, 60L);
        } catch (ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1195", e);
            leaseUntil = Long.MAX_VALUE;
        }
        long deadline = leaseUntil;
        return OAuthBackgroundWork.call(() -> store.tryAcquireRefreshLease(gatewayId, userId, leaseId, now, deadline));
    }

    private GatewayOAuthToken awaitPeerRefresh(
            GatewayRecord gateway,
            String userId,
            String expectedIssuer,
            GatewayOAuthToken initial,
            GatewayOAuthToken rejected)
            throws Exception {
        long started = System.nanoTime();
        long timeout = requestTimeout.toNanos();
        while (System.nanoTime() - started < timeout) {
            boolean leaseActive = rejected != null
                    || OAuthBackgroundWork.call(() -> store.refreshLeaseActive(
                            gateway.id(), userId, Instant.now().getEpochSecond()));
            GatewayOAuthToken latest = findAuthoritativeToken(gateway.id(), userId);
            if (latest == null) throw authorizationRequired(gateway);
            requireKnownSuccessorRevision(rejected, latest);
            if (!endpointBinding(gateway).equals(latest.endpointBinding())) throw authorizationRequired(gateway);
            if (!sameIssuer(expectedIssuer, latest.issuer())) throw authorizationRequired(gateway);
            boolean changed = !java.util.Objects.equals(initial.accessToken(), latest.accessToken())
                    || initial.updatedAt() != latest.updatedAt();
            if (notExpired(latest, Instant.now().getEpochSecond())
                    && (rejected != null
                            ? !isRejectedRevision(rejected, latest)
                            : changed
                                    || !leaseActive
                                    || System.nanoTime() - started
                                            >= Duration.ofSeconds(5).toNanos())) return latest;
            Thread.sleep(200L);
        }
        return null;
    }

    private static boolean isRejectedRevision(GatewayOAuthToken rejected, GatewayOAuthToken current) {
        if (rejected == null || !rejected.accessToken().equals(current.accessToken())) return false;
        // Stores without revision support must conservatively treat an equal token as rejected.
        return !hasStorageRevision(rejected)
                || !hasStorageRevision(current)
                || rejected.storageRevision().equals(current.storageRevision());
    }

    private static boolean revisionChanged(GatewayOAuthToken rejected, GatewayOAuthToken current) {
        return hasStorageRevision(rejected)
                && hasStorageRevision(current)
                && !rejected.storageRevision().equals(current.storageRevision());
    }

    private static boolean hasStorageRevision(GatewayOAuthToken token) {
        return token != null && token.storageRevision() != null;
    }

    private static void requireKnownSuccessorRevision(GatewayOAuthToken rejected, GatewayOAuthToken candidate)
            throws McpServiceException {
        if (rejected != null && !hasStorageRevision(candidate)) {
            throw new McpServiceException(
                    -32001, "OAuth credential revision is unavailable; reauthorization is required");
        }
    }

    private GatewayOAuthToken usableCurrentToken(
            GatewayRecord gateway, String userId, String expectedIssuer, GatewayOAuthToken rejected) throws Exception {
        GatewayOAuthToken latest = findAuthoritativeToken(gateway.id(), userId);
        if (latest != null) requireKnownSuccessorRevision(rejected, latest);
        if (latest != null && rejected != null && isRejectedRevision(rejected, latest)) {
            throw new McpServiceException(-32001, "OAuth credential is still the rejected revision");
        }
        if (latest == null
                || !endpointBinding(gateway).equals(latest.endpointBinding())
                || !sameIssuer(expectedIssuer, latest.issuer())) return null;
        return notExpired(latest, Instant.now().getEpochSecond()) ? latest : null;
    }

    private void releaseRefreshLeaseBestEffort(String gatewayId, String userId, String leaseId) {
        try {
            OAuthBackgroundWork.call(() -> {
                store.releaseRefreshLease(gatewayId, userId, leaseId);
                return null;
            });
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1246", ignored);
            // Lease expiry is the crash/recovery path. Do not mask the primary OAuth result with cleanup failure.
        }
    }

    private GatewayOAuthToken findAuthoritativeToken(String gatewayId, String userId) throws Exception {
        return OAuthBackgroundWork.call(() -> store.findToken(gatewayId, userId))
                .orElse(null);
    }

    private void invalidateUserToken(String gatewayId, String userId) throws Exception {
        if (userTokenCache == null) return;
        OAuthBackgroundWork.call(() -> {
            userTokenCache.invalidate(gatewayId, userId);
            return null;
        });
    }

    private boolean deleteTokenWithRefreshLease(String gatewayId, String userId, String leaseId) throws Exception {
        return OAuthBackgroundWork.call(() -> store.deleteTokenIfRefreshLease(
                gatewayId, userId, leaseId, Instant.now().getEpochSecond()));
    }

    private boolean freshBeyondSkew(GatewayOAuthToken token, long now) {
        return token.expiresAt() == null || token.expiresAt() > now + refreshSkew.toSeconds();
    }

    private static boolean notExpired(GatewayOAuthToken token, long now) {
        return token.expiresAt() == null || token.expiresAt() > now;
    }

    static boolean hasExpired(GatewayOAuthToken token, long now) {
        return token.expiresAt() != null && token.expiresAt() <= now;
    }

    private TokenEndpointResponse tokenRequest(GatewayRecord gateway, JsonNode config, List<FormField> baseFields)
            throws Exception {
        return tokenRequest(gateway, config, baseFields, null);
    }

    private TokenEndpointResponse tokenRequest(
            GatewayRecord gateway, JsonNode config, List<FormField> baseFields, DispatchGuard guard) throws Exception {
        return tokenRequest(gateway, config, baseFields, guard, null);
    }

    private TokenEndpointResponse tokenRequest(
            GatewayRecord gateway, JsonNode config, List<FormField> baseFields, DispatchGuard guard, Duration timeout)
            throws Exception {
        List<OAuthTokenEndpointClient.FormField> fields = new ArrayList<>(baseFields.size());
        for (FormField field : baseFields)
            fields.add(new OAuthTokenEndpointClient.FormField(field.name(), field.value()));
        OAuthTokenEndpointClient endpoint = timeout == null
                ? tokenEndpointClient
                : new OAuthTokenEndpointClient(client, timeout, maxResponseBytes, 0, targetPolicy);
        McpUpstreamClient.PreDispatchAuthorizationCheck fence = guard == null
                ? null
                : timeout == null
                        ? guard::check
                        : () -> {
                            try {
                                guard.check();
                            } catch (Exception denied) {
                                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1309",
                                        denied);
                                throw new OAuthFenceDenied(denied);
                            }
                        };
        OAuthTokenEndpointClient.Response response = endpoint.request(config, fields, fence);
        return new TokenEndpointResponse(response.status(), response.body());
    }

    private static final class OAuthFenceDenied extends Exception {
        private final Exception failure;

        private OAuthFenceDenied(Exception failure) {
            super(null, null, false, false);
            this.failure = failure;
        }
    }

    private static final class DispatchGuard implements AutoCloseable {
        private final McpUpstreamClient.PreDispatchAuthorizationCheck check;
        private final java.util.concurrent.atomic.AtomicReference<List<GatewayOAuthCredentialCache.Lease>> leases =
                new java.util.concurrent.atomic.AtomicReference<>(List.of());
        private final java.util.concurrent.atomic.AtomicReference<List<McpUpstreamClient.PreDispatchAuthorizationCheck>>
                checks = new java.util.concurrent.atomic.AtomicReference<>(List.of());
        private final java.util.concurrent.atomic.AtomicInteger owners =
                new java.util.concurrent.atomic.AtomicInteger(1);
        private final java.util.concurrent.atomic.AtomicBoolean ownerClosed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private volatile Exception rejection;

        private DispatchGuard(McpUpstreamClient.PreDispatchAuthorizationCheck check) {
            this.check = check;
        }

        private void check() throws Exception {
            verify(true);
        }

        private void checkLeases() throws Exception {
            verify(false);
        }

        private void verify(boolean includeAuthorization) throws Exception {
            try {
                if (includeAuthorization && check != null) check.check();
                for (GatewayOAuthCredentialCache.Lease lease : leases.get()) lease.check();
                for (McpUpstreamClient.PreDispatchAuthorizationCheck added : checks.get()) added.check();
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1358", failure);
                rejection = failure;
                throw failure;
            }
        }

        private void add(GatewayOAuthCredentialCache.Lease lease) {
            try {
                leases.updateAndGet(current -> appended(current, lease));
            } catch (RuntimeException | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1369", failure);
                lease.close();
                throw failure;
            }
        }

        private void addCheck(McpUpstreamClient.PreDispatchAuthorizationCheck added) {
            checks.updateAndGet(current -> appended(current, added));
        }

        private static <T> List<T> appended(List<T> current, T value) {
            var next = new ArrayList<>(current);
            next.add(value);
            return List.copyOf(next);
        }

        private AutoCloseable retain() {
            owners.incrementAndGet();
            var closed = new java.util.concurrent.atomic.AtomicBoolean();
            return () -> {
                if (closed.compareAndSet(false, true)) release();
            };
        }

        private void release() {
            if (owners.decrementAndGet() != 0) return;
            for (GatewayOAuthCredentialCache.Lease lease : leases.getAndSet(List.of())) lease.close();
            checks.set(List.of());
        }

        @Override
        public void close() {
            if (ownerClosed.compareAndSet(false, true)) release();
        }

        private boolean rejected(Throwable failure) {
            return rejection == failure;
        }
    }

    private GatewayOAuthToken tokenFromResponse(
            String gatewayId,
            String userId,
            String issuer,
            JsonNode envelope,
            GatewayOAuthToken previous,
            long now,
            String endpointBinding)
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
                gatewayId,
                userId,
                issuer,
                accessToken,
                refreshToken,
                "Bearer",
                expiresAt,
                scopes,
                createdAt,
                now,
                endpointBinding);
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1463", e);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1476", e);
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
        if (body == null) return false;
        String error = optionalTextUnchecked(body, "error");
        return "invalid_grant".equals(error) || "invalid_token".equals(error) || "unauthorized_client".equals(error);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1616", e);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1634", e);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenProvider.java:1735", e);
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

    record ResolvedAccessToken(
            String accessToken,
            GatewayOAuthTokenExchangeCache.Key exchangeKey,
            DispatchGuard guard,
            String clientCredentialsKey,
            GatewayOAuthToken userToken,
            RejectedUser rejectedUser)
            implements AutoCloseable {
        ResolvedAccessToken(String accessToken, GatewayOAuthTokenExchangeCache.Key exchangeKey, DispatchGuard guard) {
            this(accessToken, exchangeKey, guard, null, null, null);
        }

        ResolvedAccessToken(
                String accessToken,
                GatewayOAuthTokenExchangeCache.Key exchangeKey,
                DispatchGuard guard,
                String clientCredentialsKey) {
            this(accessToken, exchangeKey, guard, clientCredentialsKey, null, null);
        }

        ResolvedAccessToken(
                String accessToken,
                GatewayOAuthTokenExchangeCache.Key exchangeKey,
                DispatchGuard guard,
                String clientCredentialsKey,
                GatewayOAuthToken userToken) {
            this(accessToken, exchangeKey, guard, clientCredentialsKey, userToken, null);
        }

        ResolvedAccessToken {
            if (accessToken == null || accessToken.isBlank()) {
                throw new IllegalArgumentException("OAuth access token must not be blank");
            }
        }

        void check() throws Exception {
            guard.checkLeases();
        }

        @Override
        public String toString() {
            return "ResolvedAccessToken[redacted]";
        }

        @Override
        public void close() {
            guard.close();
        }
    }

    public record AuthorizationStatus(
            boolean authorized, boolean accessTokenExpired, boolean refreshable, Long expiresAt, List<String> scopes) {
        public AuthorizationStatus {
            scopes = List.copyOf(scopes == null ? List.of() : scopes);
        }
    }

    private record SubjectToken(String userId, String token, String revision) {}

    record FormField(String name, String value) {}

    private record TokenEndpointResponse(int status, JsonNode body) {
        boolean success() {
            return status >= 200 && status < 300;
        }
    }
}
