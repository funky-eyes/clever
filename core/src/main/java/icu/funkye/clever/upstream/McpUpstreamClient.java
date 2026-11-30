package icu.funkye.clever.upstream;

import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.localcatalog.SingleAttemptHttpClient;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpHeaderCodec;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.HttpMediaTypes;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Stateless MCP 2026-07-28 upstream client. No session affinity or Redis is required. */
public final class McpUpstreamClient implements AutoCloseable {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final Set<String> PROTECTED_HEADERS = Set.of(
            "host",
            "content-length",
            "content-type",
            "accept",
            "authorization",
            "clever-workload-authorization",
            "mcp-protocol-version",
            "mcp-method",
            "mcp-name",
            "mcp-session-id",
            "last-event-id");
    private static final Set<String> PASSTHROUGH_HEADERS = Set.of("traceparent", "tracestate", "baggage");

    private final HttpClient client;
    private final SingleAttemptHttpClient transport;
    private final ApacheMcpToolTransport toolCallTransport;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int cleverTcpPort;
    private final String warmupEndpoint;
    private final UpstreamTargetPolicy targetPolicy;
    private final GatewayOAuthTokenProvider oauthTokenProvider;
    private final PerUserCredentialProvider perUserCredentialProvider;
    private final IdentityPropagationSettings identityPropagation;
    private final IdentityPropagationSigner identitySigner;
    private final GatewayGovernanceService governance;
    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;
    private final AtomicLong ids = new AtomicLong();

    public McpUpstreamClient(CleverConfig config) {
        this(config, (GatewayOAuthStore) null);
    }

    public McpUpstreamClient(CleverConfig config, GatewayOAuthStore oauthStore) {
        this(config, new GatewayOAuthTokenProvider(config, oauthStore));
    }

    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider) {
        this(config, oauthTokenProvider, PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }

    public McpUpstreamClient(
            CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider, PlatformRuntimeMetrics metrics) {
        this(config, oauthTokenProvider, metrics, TelemetryTracer.disabled());
    }

    public McpUpstreamClient(
            CleverConfig config,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer) {
        this(config, oauthTokenProvider, metrics, tracer, null);
    }

    public McpUpstreamClient(
            CleverConfig config,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            GatewayGovernanceService governance) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(config.upstreamConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_2)
                .build();
        this.requestTimeout = config.upstreamRequestTimeout();
        this.maxResponseBytes = config.upstreamMaxResponseBytes();
        this.cleverTcpPort = config.tcpPort();
        this.warmupEndpoint = null;
        this.targetPolicy =
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider = VaultPerUserCredentialProvider.fromSystem();
        this.identityPropagation = IdentityPropagationSettings.fromSystem();
        this.identitySigner = IdentityPropagationSigner.fromSystem();
        this.governance = governance;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
        int networkThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        var proxy = client.proxy().orElseGet(java.net.ProxySelector::getDefault);
        var mode = ApacheMcpToolTransport.Mode.fromSettings();
        this.transport = new SingleAttemptHttpClient(
                networkThreads, config.upstreamConnectTimeout(), client.sslContext(), proxy);
        this.toolCallTransport = mode == ApacheMcpToolTransport.Mode.REACTOR
                ? null
                : new ApacheMcpToolTransport(
                        networkThreads,
                        config.upstreamConnectTimeout(),
                        client.sslContext(),
                        proxy,
                        mode == ApacheMcpToolTransport.Mode.APACHE_H2C);
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                TelemetryTracer.disabled());
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                PerUserCredentialProvider.disabled());
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                perUserCredentialProvider,
                IdentityPropagationSettings.disabled());
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider,
            IdentityPropagationSettings identityPropagation) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                perUserCredentialProvider,
                identityPropagation,
                IdentityPropagationSigner.disabled());
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider,
            IdentityPropagationSettings identityPropagation,
            IdentityPropagationSigner identitySigner) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                perUserCredentialProvider,
                identityPropagation,
                identitySigner,
                null);
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider,
            IdentityPropagationSettings identityPropagation,
            IdentityPropagationSigner identitySigner,
            GatewayGovernanceService governance) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                perUserCredentialProvider,
                identityPropagation,
                identitySigner,
                governance,
                null);
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider,
            IdentityPropagationSettings identityPropagation,
            IdentityPropagationSigner identitySigner,
            GatewayGovernanceService governance,
            SingleAttemptHttpClient transport) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                targetPolicy,
                oauthTokenProvider,
                metrics,
                tracer,
                perUserCredentialProvider,
                identityPropagation,
                identitySigner,
                governance,
                transport,
                null);
    }

    McpUpstreamClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            GatewayOAuthTokenProvider oauthTokenProvider,
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PerUserCredentialProvider perUserCredentialProvider,
            IdentityPropagationSettings identityPropagation,
            IdentityPropagationSigner identitySigner,
            GatewayGovernanceService governance,
            SingleAttemptHttpClient transport,
            ApacheMcpToolTransport toolCallTransport) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.transport = transport;
        this.toolCallTransport = toolCallTransport;
        this.requestTimeout = java.util.Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.maxResponseBytes = maxResponseBytes;
        this.cleverTcpPort = -1;
        this.warmupEndpoint = null;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider =
                java.util.Objects.requireNonNull(perUserCredentialProvider, "perUserCredentialProvider");
        this.identityPropagation = java.util.Objects.requireNonNull(identityPropagation, "identityPropagation");
        this.identitySigner = java.util.Objects.requireNonNull(identitySigner, "identitySigner");
        this.governance = governance;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }

    @Override
    public void close() {
        try {
            if (toolCallTransport != null) toolCallTransport.close();
        } finally {
            if (transport != null) transport.close();
        }
    }

    /** Single-response byte budget used by higher-level bounded aggregation. */
    public int maxResponseBytes() {
        return maxResponseBytes;
    }

    public GatewayGovernanceService governanceService() {
        return governance;
    }

    /** Isolated transport limited to the synthetic warmup registry's single loopback target. */
    public McpUpstreamClient forLoopbackWarmup(HttpClient loopbackClient, boolean tls, boolean h2c, int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Warmup requires a fixed TCP port");
        return new McpUpstreamClient(this, loopbackClient, tls, h2c, port);
    }

    private McpUpstreamClient(McpUpstreamClient normal, HttpClient loopbackClient, boolean tls, boolean h2c, int port) {
        client = loopbackClient;
        requestTimeout = loopbackClient.connectTimeout().orElseThrow();
        maxResponseBytes = normal.maxResponseBytes;
        cleverTcpPort = -1;
        warmupEndpoint =
                (tls ? "https" : "http") + "://127.0.0.1:" + port + icu.funkye.clever.mcp.McpWarmup.UPSTREAM_PATH;
        targetPolicy = new UpstreamTargetPolicy(Set.of(), false);
        oauthTokenProvider = normal.oauthTokenProvider;
        metrics = normal.metrics;
        tracer = TelemetryTracer.disabled();
        perUserCredentialProvider = PerUserCredentialProvider.disabled();
        identityPropagation = IdentityPropagationSettings.disabled();
        identitySigner = IdentityPropagationSigner.disabled();
        governance = null;
        int networkThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        transport = new SingleAttemptHttpClient(
                networkThreads,
                requestTimeout,
                loopbackClient.sslContext(),
                HttpClient.Builder.NO_PROXY,
                h2c ? reactor.netty.http.HttpProtocol.H2C : reactor.netty.http.HttpProtocol.HTTP11);
        toolCallTransport = normal.toolCallTransport == null
                ? null
                : new ApacheMcpToolTransport(
                        networkThreads, requestTimeout, loopbackClient.sslContext(), HttpClient.Builder.NO_PROXY, h2c);
    }

    /** Static credentials may use a coherent snapshot only without per-user overrides. */
    public boolean supportsDirectSnapshotAuthentication(GatewayRecord gateway) {
        return gateway != null
                && ("open".equals(gateway.authType())
                        || (GatewayCredentialResolver.isStaticCredential(gateway.authType())
                                && perUserCredentialProvider == PerUserCredentialProvider.disabled()));
    }

    /** Validates static Gateway/IdP egress boundaries without performing caller-scoped authentication. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        targetPolicy.validateMcpGatewayUrl(gateway.url(), cleverTcpPort);
        GatewayCredentialResolver.validate(gateway);
        oauthTokenProvider.validateConfiguration(gateway);
    }

    public JsonNode invoke(GatewayRecord gateway, String method, String name, JsonNode params, GatewayRequest inbound)
            throws Exception {
        return invoke(gateway, method, name, params, inbound, null);
    }

    /**
     * Invokes one MCP operation and optionally identifies the already-authorized team-scoped entity being invoked.
     * The team id is used only as identity context; it never performs or replaces the local authorization decision.
     */
    public JsonNode invoke(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId)
            throws Exception {
        return invoke(gateway, method, name, params, inbound, identityTeamId, null);
    }

    /**
     * Last possible authorization check before each upstream HTTP attempt.
     * The check runs after identity and credential preparation and before any
     * bytes are sent, including the one-off OAuth token-exchange retry.
     * Caller must resolve current authoritative Tool/Gateway/Server state.
     */
    @FunctionalInterface
    public interface PreDispatchAuthorizationCheck {
        void check() throws Exception;
    }

    @FunctionalInterface
    public interface GovernanceSnapshotLookup {
        JdbcGovernanceSnapshotLoader.Snapshot current() throws Exception;
    }

    /** Snapshot route with a separate replica policy cache when configured policies are allowed. */
    public record GovernanceFastPath(
            JdbcGovernanceSnapshotLoader.Snapshot snapshot,
            GovernanceSnapshotLookup freshLookup,
            boolean replicaGovernance) {
        public GovernanceFastPath(
                JdbcGovernanceSnapshotLoader.Snapshot snapshot, GovernanceSnapshotLookup freshLookup) {
            this(snapshot, freshLookup, false);
        }

        public GovernanceFastPath {
            if (snapshot == null || !snapshot.available() || (!replicaGovernance && !snapshot.globallyEmpty())) {
                throw new IllegalArgumentException("An available governance snapshot is required");
            }
            java.util.Objects.requireNonNull(freshLookup, "freshLookup");
        }

        private void checkBeforeDispatch() throws Exception {
            var current = freshLookup.current();
            if (current == null
                    || !current.available()
                    || (replicaGovernance ? !snapshot.equals(current) : !current.globallyEmpty())) {
                throw new McpServiceException(-32003, "Gateway governance changed during request");
            }
        }
    }

    public JsonNode invoke(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck)
            throws Exception {
        return invokeInternal(gateway, method, name, params, inbound, identityTeamId, authorizationCheck, true, null);
    }

    public JsonNode invoke(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck,
            GovernanceFastPath fastPath)
            throws Exception {
        return invokeInternal(
                gateway, method, name, params, inbound, identityTeamId, authorizationCheck, true, fastPath);
    }

    /**
     * An isolated Tool request snapshot whose mutable JSON is owned only by this client.
     * It can be transferred to one invocation, including that invocation's internal OAuth retry.
     */
    public static final class PreparedFederatedToolCall {
        private final java.util.concurrent.atomic.AtomicReference<ObjectNode> params;

        private PreparedFederatedToolCall(ObjectNode params) {
            this.params = new java.util.concurrent.atomic.AtomicReference<>(params);
        }

        private ObjectNode take() {
            ObjectNode value = params.getAndSet(null);
            if (value == null) throw new IllegalStateException("Prepared Tool call already consumed");
            return value;
        }
    }

    /** Copy the final arguments once, without copying the original arguments that they replace. */
    public static PreparedFederatedToolCall prepareFederatedToolCall(JsonNode params, JsonNode arguments) {
        if (params == null || !params.isObject() || arguments == null || !arguments.isObject()) {
            throw new IllegalArgumentException("Tool params and arguments must be objects");
        }
        ObjectNode isolated = JSON.createObjectNode();
        boolean hasArguments = false;
        for (var entry : params.properties()) {
            if ("arguments".equals(entry.getKey())) {
                isolated.set("arguments", arguments.deepCopy());
                hasArguments = true;
            } else {
                isolated.set(entry.getKey(), entry.getValue().deepCopy());
            }
        }
        if (!hasArguments) isolated.set("arguments", arguments.deepCopy());
        return new PreparedFederatedToolCall(isolated);
    }

    /** Transfers an isolated Tool request to one invocation; ordinary invoke methods remain defensive. */
    public JsonNode invokePreparedFederatedTool(
            GatewayRecord gateway,
            String name,
            PreparedFederatedToolCall prepared,
            GatewayRequest inbound,
            PreDispatchAuthorizationCheck authorizationCheck,
            GovernanceFastPath fastPath)
            throws Exception {
        ObjectNode owned =
                java.util.Objects.requireNonNull(prepared, "prepared").take();
        return invokeInternal(
                gateway, "tools/call", name, owned, inbound, null, authorizationCheck, true, fastPath, true);
    }

    /**
     * Resuming a consumed interactive requestState is not replayable. Even if an
     * OAuth exchange is rejected, do not send the same tools/call twice with
     * the same private upstream continuation. Return the 401 path to Clever
     * instead and require a new stateful interaction for any future attempt.
     */
    public JsonNode invokeSingleAttempt(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck)
            throws Exception {
        return invokeInternal(gateway, method, name, params, inbound, identityTeamId, authorizationCheck, false, null);
    }

    /** Read-only MCP diagnostic probe. Diagnostic protocol negotiation does not weaken production invocation. */
    public ProbeResult probe(
            GatewayRecord gateway,
            String method,
            JsonNode params,
            GatewayRequest inbound,
            String protocolVersion,
            boolean includeRequestMeta,
            String sessionId,
            Map<String, String> diagnosticHeaders)
            throws Exception {
        return probe(
                gateway,
                method,
                params,
                inbound,
                protocolVersion,
                includeRequestMeta,
                sessionId,
                diagnosticHeaders,
                null);
    }

    public ProbeResult probe(
            GatewayRecord gateway,
            String method,
            JsonNode params,
            GatewayRequest inbound,
            String protocolVersion,
            boolean includeRequestMeta,
            String sessionId,
            Map<String, String> diagnosticHeaders,
            String diagnosticTargetUrl)
            throws Exception {
        if (protocolVersion == null || protocolVersion.isBlank()) {
            throw new IllegalArgumentException("MCP probe protocolVersion is required");
        }
        AtomicReference<String> session = new AtomicReference<>();
        JsonNode result = invokeInternal(
                gateway,
                method,
                null,
                params,
                inbound,
                gateway == null ? null : gateway.teamId(),
                null,
                true,
                null,
                false,
                new DiagnosticOptions(
                        protocolVersion,
                        includeRequestMeta,
                        sessionId,
                        diagnosticHeaders == null ? Map.of() : diagnosticHeaders,
                        null,
                        null,
                        diagnosticTargetUrl),
                session);
        return new ProbeResult(result, session.get());
    }

    /** Performs a diagnostic MCP request with the caller's pinned stored OAuth token and no refresh path. */
    public ProbeResult probeWithStoredAuthorization(
            GatewayRecord gateway,
            String method,
            JsonNode params,
            GatewayRequest inbound,
            String protocolVersion,
            boolean includeRequestMeta,
            Duration timeout)
            throws Exception {
        return probeWithStoredAuthorization(
                gateway, method, params, inbound, protocolVersion, includeRequestMeta, timeout, null);
    }

    public ProbeResult probeWithStoredAuthorization(
            GatewayRecord gateway,
            String method,
            JsonNode params,
            GatewayRequest inbound,
            String protocolVersion,
            boolean includeRequestMeta,
            Duration timeout,
            String diagnosticTargetUrl)
            throws Exception {
        if (protocolVersion == null || protocolVersion.isBlank()) {
            throw new IllegalArgumentException("MCP probe protocolVersion is required");
        }
        GatewayOAuthTokenProvider.ResolvedAccessToken stored = oauthTokenProvider.readStoredAuthorizationCodeToken(
                gateway, inbound == null ? null : inbound.principal());
        AtomicReference<String> session = new AtomicReference<>();
        try (stored) {
            JsonNode result = invokeInternal(
                    gateway,
                    method,
                    null,
                    params,
                    inbound,
                    gateway == null ? null : gateway.teamId(),
                    null,
                    false,
                    null,
                    false,
                    new DiagnosticOptions(
                            protocolVersion, includeRequestMeta, null, Map.of(), stored, timeout, diagnosticTargetUrl),
                    session);
            return new ProbeResult(result, session.get());
        }
    }

    /** Checks stored authorization without dispatching and without triggering refresh or persistence. */
    public void validateStoredAuthorizationToken(GatewayRecord gateway, GatewayRequest inbound) throws Exception {
        try (GatewayOAuthTokenProvider.ResolvedAccessToken ignored =
                oauthTokenProvider.readStoredAuthorizationCodeToken(
                        gateway, inbound == null ? null : inbound.principal())) {
            // Reading and pinning the current token is the token-validation stage; no upstream request is sent here.
        }
    }

    /** ContextForge-compatible raw HTTP connectivity probe with the same egress and body-size limits. */
    public ConnectivityResult connectivityProbe(
            GatewayRecord gateway,
            String method,
            JsonNode requestBody,
            GatewayRequest inbound,
            Map<String, String> diagnosticHeaders)
            throws Exception {
        return connectivityProbe(gateway, method, requestBody, "application/json", inbound, diagnosticHeaders, null);
    }

    public ConnectivityResult connectivityProbe(
            GatewayRecord gateway,
            String method,
            JsonNode requestBody,
            String contentType,
            GatewayRequest inbound,
            Map<String, String> diagnosticHeaders)
            throws Exception {
        return connectivityProbe(gateway, method, requestBody, contentType, inbound, diagnosticHeaders, null);
    }

    public ConnectivityResult connectivityProbe(
            GatewayRecord gateway,
            String method,
            JsonNode requestBody,
            String contentType,
            GatewayRequest inbound,
            Map<String, String> diagnosticHeaders,
            String diagnosticTargetUrl)
            throws Exception {
        URI uri = targetPolicy.validate(diagnosticTargetUrl == null ? gateway.url() : diagnosticTargetUrl);
        String httpMethod = normalizeConnectivityMethod(method);
        String requestContentType = contentType == null || contentType.isBlank() ? "application/json" : contentType;
        requestContentType = McpHeaderCodec.encodeHeaderValue(requestContentType);
        Principal upstreamPrincipal =
                inbound == null || inbound.principal() == null ? Principal.anonymous() : inbound.principal();
        Map<String, String> explicitHeaders = diagnosticHeaders == null ? Map.of() : diagnosticHeaders;
        Set<String> removed = governance == null
                ? lowerSet(gateway.removeHeaders())
                : governance.headerRules(gateway.id(), gateway.removeHeaders()).removedHeaders();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header(
                        "accept",
                        "GET".equals(httpMethod) ? "text/event-stream" : "application/json, text/event-stream");
        if (requestBody != null && !requestBody.isNull() && !"GET".equals(httpMethod) && !"HEAD".equals(httpMethod)) {
            builder.header("content-type", requestContentType);
        }

        boolean oauth = "oauth".equalsIgnoreCase(gateway.authType());
        String explicitAuthorization = headerIgnoreCase(explicitHeaders, "authorization");
        Map<String, String> perUserCredentials = Map.of();
        if (!oauth && inbound != null && upstreamPrincipal.authenticated()) {
            try {
                perUserCredentials = perUserCredentialProvider.resolve(gateway, upstreamPrincipal);
            } catch (Exception ignored) {
                perUserCredentials = Map.of();
            }
        }
        GatewayCredentialResolver.apply(builder, gateway, perUserCredentials);
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {
            String lower = entry.getKey().toLowerCase(Locale.ROOT);
            if (removed.contains(lower)
                    || PROTECTED_HEADERS.contains(lower)
                    || IdentityPropagationCodec.reservedHeader(lower)) continue;
            builder.header(entry.getKey(), entry.getValue());
        }
        GatewayOAuthTokenProvider.ResolvedAccessToken oauthCredential = null;
        try {
            if (oauth && explicitAuthorization == null) {
                String inboundAuthorization = inbound == null ? null : inbound.header("authorization");
                oauthCredential =
                        oauthTokenProvider.resolveAccessToken(gateway, upstreamPrincipal, inboundAuthorization);
                builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
            }
            applyConnectivityHeaders(builder, explicitHeaders, removed);

            long started = System.nanoTime();
            HttpRequest request;
            if ("GET".equals(httpMethod)) {
                request = builder.GET().build();
            } else if ("HEAD".equals(httpMethod)) {
                request = builder.method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build();
            } else if (requestBody == null || requestBody.isNull()) {
                request = builder.method(httpMethod, HttpRequest.BodyPublishers.noBody())
                        .build();
            } else {
                String payload = requestBody.isTextual() ? requestBody.asText() : JSON.writeValueAsString(requestBody);
                request = builder.method(
                                httpMethod, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
            }
            HttpResponse<byte[]> response;
            try {
                response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
            } catch (IOException failure) {
                if (hasUnknownHostCause(failure)) {
                    throw UpstreamResolutionException.forUri(uri, failure);
                }
                if (BoundedHttpClient.isResponseLimitFailure(failure)) {
                    throw new McpServiceException(
                            -32001, "Gateway test response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
                }
                throw failure;
            }
            String body = new String(response.body(), StandardCharsets.UTF_8);
            int latencyMs = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
            return new ConnectivityResult(response.statusCode(), body, latencyMs);
        } finally {
            if (oauthCredential != null) oauthCredential.close();
        }
    }

    private JsonNode invokeInternal(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck,
            boolean allowExchange401Retry,
            GovernanceFastPath fastPath)
            throws Exception {
        return invokeInternal(
                gateway,
                method,
                name,
                params,
                inbound,
                identityTeamId,
                authorizationCheck,
                allowExchange401Retry,
                fastPath,
                false);
    }

    private JsonNode invokeInternal(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck,
            boolean allowExchange401Retry,
            GovernanceFastPath fastPath,
            boolean ownedParams)
            throws Exception {
        return invokeInternal(
                gateway,
                method,
                name,
                params,
                inbound,
                identityTeamId,
                authorizationCheck,
                allowExchange401Retry,
                fastPath,
                ownedParams,
                null,
                null);
    }

    private JsonNode invokeInternal(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck,
            boolean allowExchange401Retry,
            GovernanceFastPath fastPath,
            boolean ownedParams,
            DiagnosticOptions diagnosticOptions,
            AtomicReference<String> sessionIdOut)
            throws Exception {
        if (fastPath != null && governance == null) {
            throw new IllegalStateException("Governance fast path requires the matching governance service");
        }
        if (fastPath != null && fastPath.replicaGovernance() && !governance.localEnabled()) {
            throw new IllegalStateException("Configured governance requires replica policy snapshots");
        }
        String target = diagnosticOptions != null && diagnosticOptions.targetUrl() != null
                ? diagnosticOptions.targetUrl()
                : gateway.url();
        if (warmupEndpoint != null && !warmupEndpoint.equals(target)) {
            throw new IllegalArgumentException("Warmup upstream target differs from the configured loopback endpoint");
        }
        URI uri = targetPolicy.validateMcpGatewayUrl(target, cleverTcpPort);
        Principal upstreamPrincipal =
                inbound == null || inbound.principal() == null ? Principal.anonymous() : inbound.principal();
        boolean identityDisclosureAllowed = identitySigner.disclosureAllowed(uri);
        String requestId = Long.toString(ids.incrementAndGet());
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", requestId);
        body.put("method", method);
        ObjectNode requestParams = ownedParams
                ? (ObjectNode) params
                : params != null && params.isObject() ? ((ObjectNode) params).deepCopy() : JSON.createObjectNode();
        String protocolVersion =
                diagnosticOptions == null ? McpGatewayHandler.PROTOCOL_VERSION : diagnosticOptions.protocolVersion();
        Duration dispatchTimeout = diagnosticOptions == null || diagnosticOptions.timeout() == null
                ? requestTimeout
                : requestTimeout.compareTo(diagnosticOptions.timeout()) <= 0
                        ? requestTimeout
                        : diagnosticOptions.timeout();
        if (dispatchTimeout.isZero() || dispatchTimeout.isNegative()) {
            throw new IllegalArgumentException("MCP probe deadline must be positive");
        }
        if (diagnosticOptions == null || diagnosticOptions.includeRequestMeta()) {
            ObjectNode meta = requestParams.withObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", protocolVersion);
            if (!meta.path("io.modelcontextprotocol/clientInfo").isObject()) {
                ObjectNode clientInfo = meta.putObject("io.modelcontextprotocol/clientInfo");
                clientInfo.put("name", "clever");
                clientInfo.put("version", CleverVersion.VERSION);
            }
            if (!meta.path("io.modelcontextprotocol/clientCapabilities").isObject()) {
                meta.putObject("io.modelcontextprotocol/clientCapabilities");
            }
            // Diagnostics never disclose caller identity, even when ordinary MCP forwarding is configured to do so.
            IdentityPropagationCodec.applyMcpMeta(
                    meta,
                    diagnosticOptions == null && identityPropagation.mcpMetaEnabled() && identityDisclosureAllowed
                            ? upstreamPrincipal
                            : null,
                    identityTeamId);
        }
        body.set("params", requestParams);

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(dispatchTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", McpHeaderCodec.encodeHeaderValue(protocolVersion))
                .header("Mcp-Method", method);
        if (name != null && !name.isBlank()) {
            builder.header("Mcp-Name", McpHeaderCodec.encodeHeaderValue(name));
        }
        if (diagnosticOptions != null
                && diagnosticOptions.sessionId() != null
                && !diagnosticOptions.sessionId().isBlank()) {
            builder.header("Mcp-Session-Id", McpHeaderCodec.encodeHeaderValue(diagnosticOptions.sessionId()));
        }

        var localGovernance =
                governance != null && governance.localEnabled() ? governance.localView(gateway.id()) : null;
        if (fastPath != null
                && fastPath.replicaGovernance()
                && (localGovernance == null
                        || fastPath.snapshot().headerPoliciesPresent()
                                != !localGovernance.headers().isEmpty()
                        || fastPath.snapshot().circuitPoliciesPresent()
                                != !localGovernance.circuits().isEmpty())) {
            throw new McpServiceException(-32003, "Gateway governance snapshot is not synchronized");
        }
        GatewayGovernanceService.HeaderRules governanceHeaders = governance == null
                ? null
                : localGovernance != null
                        ? governance.localHeaderRules(gateway.id(), gateway.removeHeaders(), localGovernance)
                        : governance.headerRules(
                                gateway.id(), gateway.removeHeaders(), fastPath == null ? null : fastPath.snapshot());
        Set<String> removed =
                governanceHeaders == null ? lowerSet(gateway.removeHeaders()) : governanceHeaders.removedHeaders();
        boolean appBridgeInbound = inbound != null
                && inbound.path() != null
                && ("/appbridge/sessions".equals(inbound.path())
                        || inbound.path().startsWith("/appbridge/sessions/"));
        if (inbound != null) {
            inbound.headers().forEach((header, values) -> {
                String lower = header.toLowerCase(Locale.ROOT);
                if (removed.contains(lower) || "x-forwarded-for".equals(lower)) return;
                // AppBridge is a View-to-Host JSON-RPC boundary, not a raw MCP HTTP transport. Parameter headers have
                // no legitimate source on non-tool operations. For tools/call RegistryMcpGatewayService strips all
                // caller values and supplies only the schema-derived trusted set after TOOL_PRE_INVOKE transforms.
                if (appBridgeInbound && lower.startsWith("mcp-param-") && !"tools/call".equals(method)) return;
                if (governanceHeaders != null) {
                    if (!governance.allowCallerHeader(governanceHeaders, lower, tracer.enabled())) return;
                } else {
                    if (PROTECTED_HEADERS.contains(lower) || IdentityPropagationCodec.reservedHeader(lower)) return;
                    if (!(lower.startsWith("mcp-param-") || PASSTHROUGH_HEADERS.contains(lower))) return;
                    if (tracer.enabled() && ("traceparent".equals(lower) || "tracestate".equals(lower))) return;
                }
                for (String value : values) builder.header(header, value);
            });
        }
        boolean oauth = "oauth".equals(gateway.authType());
        // Authentication credentials are injected only through the typed credential resolver. Generic
        // addHeaders remains subject to PROTECTED_HEADERS and therefore cannot spoof Authorization.
        Map<String, String> perUserCredentials = Map.of();
        if (!oauth && !"open".equals(gateway.authType()) && inbound != null && upstreamPrincipal.authenticated()) {
            try {
                perUserCredentials = perUserCredentialProvider.resolve(gateway, upstreamPrincipal);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:637", ignored);
                // Context Forge #5651 semantics: Vault lookup failure must not make an otherwise valid static
                // gateway credential unavailable. Never log request-scoped credential material.
                perUserCredentials = Map.of();
            }
        }
        GatewayCredentialResolver.apply(builder, gateway, perUserCredentials);
        for (Map.Entry<String, String> entry : gateway.addHeaders().entrySet()) {
            String lower = entry.getKey().toLowerCase(Locale.ROOT);
            if (removed.contains(lower)
                    || PROTECTED_HEADERS.contains(lower)
                    || IdentityPropagationCodec.reservedHeader(lower)) continue;
            // OAuth owns the upstream Authorization header. Never let a stale static credential
            // override the freshly acquired token.
            if (oauth && "authorization".equals(lower)) continue;
            builder.header(entry.getKey(), entry.getValue());
        }
        if (diagnosticOptions == null && inbound != null && !removed.contains("x-forwarded-for")) {
            String forwardedFor = icu.funkye.clever.routing.ForwardedForContext.current();
            if (forwardedFor != null) builder.setHeader("X-Forwarded-For", forwardedFor);
        }
        if (diagnosticOptions == null
                && identityPropagation.headerMode() != IdentityPropagationCodec.HeaderMode.NONE
                && identityDisclosureAllowed) {
            java.util.LinkedHashMap<String, String> identityHeaders = new java.util.LinkedHashMap<>();
            IdentityPropagationCodec.headers(upstreamPrincipal, identityPropagation.headerMode(), identityTeamId)
                    .forEach((header, value) -> {
                        if (!removed.contains(header.toLowerCase(Locale.ROOT))) identityHeaders.put(header, value);
                    });
            // Apply Gateway removals before signing so the HMAC always authenticates the exact identity
            // header set that will be emitted. Signature metadata itself cannot be selectively stripped.
            identitySigner.authenticate(uri, identityHeaders).forEach(builder::setHeader);
        }

        String inboundAuthorization = inbound == null ? null : inbound.header("authorization");
        GatewayOAuthTokenProvider.ResolvedAccessToken oauthCredential = null;
        String diagnosticAuthorization =
                diagnosticOptions == null ? null : headerIgnoreCase(diagnosticOptions.headers(), "authorization");
        boolean readOnlyStoredOAuth = diagnosticOptions != null && diagnosticOptions.storedCredential() != null;
        try {
            if (diagnosticOptions != null && diagnosticOptions.storedCredential() != null) {
                oauthCredential = diagnosticOptions.storedCredential();
                builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
            } else if (oauth && diagnosticAuthorization == null) {
                oauthCredential = oauthTokenProvider.resolveAccessToken(
                        gateway, upstreamPrincipal, inboundAuthorization, authorizationCheck);
                builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
            }
            if (diagnosticOptions != null) {
                applyDiagnosticHeaders(builder, diagnosticOptions.headers(), removed);
            }
            var fenceCredential = new java.util.concurrent.atomic.AtomicReference<>(oauthCredential);

            String outboundBody = JSON.writeValueAsString(body);
            var localAdmission =
                    localGovernance == null ? null : governance.localAdmission(localGovernance, gateway.id());
            GatewayGovernanceStore.CircuitPermit circuitPermit = localAdmission != null
                    ? new GatewayGovernanceStore.CircuitPermit(
                            localAdmission.allowed(), localAdmission.state(), localAdmission.retryAtEpochMillis())
                    : governance == null || fastPath != null
                            ? GatewayGovernanceStore.CircuitPermit.closed()
                            : governance.beforeCall(gateway.id());
            if (!circuitPermit.allowed()) {
                throw new McpServiceException(-32001, "Upstream Gateway circuit breaker is open");
            }
            CircuitSettlement circuit = new CircuitSettlement(governance, gateway.id(), fastPath, localAdmission);
            PreDispatchAuthorizationCheck finalFence = () -> {
                if (authorizationCheck != null) authorizationCheck.check();
                if (fastPath != null) fastPath.checkBeforeDispatch();
                if (localGovernance != null) governance.checkLocalView(localGovernance, gateway.id());
                GatewayOAuthTokenProvider.ResolvedAccessToken credential = fenceCredential.get();
                if (credential != null) credential.check();
            };
            try {
                if (authorizationCheck != null) authorizationCheck.check();
                if (fastPath != null) fastPath.checkBeforeDispatch();
                UpstreamResponse response = sendGoverned(
                        gateway.id(),
                        builder,
                        outboundBody,
                        method,
                        circuit::markDispatch,
                        finalFence,
                        dispatchTimeout);
                circuit.markResponseReceived();
                if (oauth && diagnosticAuthorization == null && !readOnlyStoredOAuth && response.statusCode() == 401) {
                    // AISIX clears a rejected client-credentials token without replaying this request.
                    oauthTokenProvider.invalidateClientCredentials(oauthCredential);
                }
                boolean tokenExchangeRetried = false;
                boolean exchangeInvalidated = false;
                if (!readOnlyStoredOAuth
                        && diagnosticAuthorization == null
                        && allowExchange401Retry
                        && oauth
                        && response.statusCode() == 401) {
                    try {
                        exchangeInvalidated = oauthTokenProvider.invalidateTokenExchange(oauthCredential);
                    } catch (Exception invalidationFailure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:712",
                                invalidationFailure);
                        if ("tools/call".equals(method)) {
                            finishResponseObservation(response, true);
                            if (invalidationFailure instanceof InterruptedException)
                                Thread.currentThread().interrupt();
                            throw oauthRetryPreparationOutcome();
                        }
                        throw invalidationFailure;
                    }
                }
                if (exchangeInvalidated) {
                    finishResponseObservation(response, true);
                    // A 401 means the exchanged credential was rejected before the MCP request could be authorized.
                    // Evict the cache and perform exactly one fresh exchange/retry; never forward the original user
                    // JWT.
                    tokenExchangeRetried = true;
                    oauthTokenProvider.metrics().upstream401Retry();
                    AtomicBoolean secondAttemptStarted = new AtomicBoolean();
                    try {
                        oauthCredential.close();
                        oauthCredential = null;
                        oauthCredential = oauthTokenProvider.resolveAccessToken(
                                gateway, upstreamPrincipal, inboundAuthorization, authorizationCheck);
                        fenceCredential.set(oauthCredential);
                        builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
                        if (authorizationCheck != null) authorizationCheck.check();
                        if (fastPath != null) fastPath.checkBeforeDispatch();
                        response = sendGoverned(
                                gateway.id(),
                                builder,
                                outboundBody,
                                method,
                                Map.of("retry.reason", "oauth_token_exchange_401", "retry.attempt", 2),
                                () -> {
                                    secondAttemptStarted.set(true);
                                    circuit.markDispatch();
                                },
                                finalFence);
                    } catch (Exception retryFailure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:753",
                                retryFailure);
                        if ("tools/call".equals(method) && !secondAttemptStarted.get()) {
                            if (retryFailure instanceof InterruptedException)
                                Thread.currentThread().interrupt();
                            throw oauthRetryPreparationOutcome();
                        }
                        throw retryFailure;
                    }
                    circuit.markResponseReceived();
                }
                if (!readOnlyStoredOAuth
                        && diagnosticAuthorization == null
                        && tokenExchangeRetried
                        && response.statusCode() == 401) {
                    finishResponseObservation(response, true);
                    oauthTokenProvider.metrics().upstream401Failure();
                    try {
                        oauthTokenProvider.invalidateTokenExchange(oauthCredential);
                    } catch (Exception invalidationFailure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:771",
                                invalidationFailure);
                        if ("tools/call".equals(method)) {
                            if (invalidationFailure instanceof InterruptedException)
                                Thread.currentThread().interrupt();
                            throw oauthSecondResponseOutcome();
                        }
                        throw invalidationFailure;
                    }
                    throw new McpServiceException(
                            -32001, "Upstream Gateway rejected a freshly exchanged OAuth token with HTTP 401");
                }
                if (allowExchange401Retry
                        && !tokenExchangeRetried
                        && oauth
                        && !readOnlyStoredOAuth
                        && diagnosticAuthorization == null
                        && response.statusCode() == 401
                        && oauthTokenProvider.isUserAuthorizationCode(gateway)) {
                    finishResponseObservation(response, true);
                    String rejected = oauthCredential.accessToken();
                    AtomicBoolean secondAttemptStarted = new AtomicBoolean();
                    try {
                        oauthCredential.close();
                        oauthCredential = null;
                        fenceCredential.set(null);
                        oauthCredential = oauthTokenProvider.resolveUserAfterUnauthorized(
                                gateway, upstreamPrincipal, rejected, authorizationCheck);
                        fenceCredential.set(oauthCredential);
                        builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
                        if (authorizationCheck != null) authorizationCheck.check();
                        if (fastPath != null) fastPath.checkBeforeDispatch();
                        response = sendGoverned(
                                gateway.id(),
                                builder,
                                outboundBody,
                                method,
                                Map.of("retry.reason", "oauth_user_401", "retry.attempt", 2),
                                () -> {
                                    secondAttemptStarted.set(true);
                                    circuit.markDispatch();
                                },
                                finalFence);
                    } catch (Exception retryFailure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:814",
                                retryFailure);
                        if ("tools/call".equals(method) && !secondAttemptStarted.get()) {
                            if (retryFailure instanceof InterruptedException)
                                Thread.currentThread().interrupt();
                            throw oauthRetryPreparationOutcome();
                        }
                        throw retryFailure;
                    }
                    circuit.markResponseReceived();
                    if (response.statusCode() == 401) {
                        finishResponseObservation(response, true);
                        try {
                            oauthTokenProvider.discardRejectedUserToken(
                                    gateway, upstreamPrincipal, oauthCredential.accessToken());
                        } catch (Exception invalidationFailure) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:831",
                                    invalidationFailure);
                            if ("tools/call".equals(method)) {
                                if (invalidationFailure instanceof InterruptedException)
                                    Thread.currentThread().interrupt();
                                throw oauthSecondResponseOutcome();
                            }
                            throw invalidationFailure;
                        }
                        throw new McpServiceException(
                                -32001, "Upstream Gateway rejected a refreshed user OAuth token with HTTP 401");
                    }
                }
                if (oauth && diagnosticAuthorization == null && !readOnlyStoredOAuth && response.statusCode() == 401) {
                    finishResponseObservation(response, true);
                    // RFC 9728 challenges must be processed before JSON-RPC parsing because an OAuth 401 body need not
                    // be
                    // a JSON-RPC envelope. A resource_metadata challenge also invalidates the rejected local
                    // credential.
                    oauthTokenProvider.handleUnauthorizedChallenge(
                            gateway,
                            upstreamPrincipal,
                            response.headers(),
                            oauthCredential == null ? null : oauthCredential.accessToken(),
                            authorizationCheck);
                }

                if (diagnosticOptions != null && (response.statusCode() == 401 || response.statusCode() == 403)) {
                    finishResponseObservation(response, true);
                    throw new McpServiceException(
                            -32004, "Upstream Gateway rejected credentials with HTTP " + response.statusCode());
                }

                JsonNode envelope;
                JsonNode result = null;
                try {
                    envelope = parseResponseEnvelope(response, response.body(), requestId);
                    if (envelope.has("result")) {
                        result = envelope.get("result");
                        if (diagnosticOptions == null) {
                            validateResultShape(method, requestParams, result);
                        } else if (!result.isObject()) {
                            throw new McpServiceException(-32603, "Upstream MCP result is not an object");
                        }
                    }
                } catch (McpServiceException protocolFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:868",
                            protocolFailure);
                    finishResponseObservation(response, false);
                    if ("tools/call".equals(method)) throw invalidToolResponse(protocolFailure);
                    throw protocolFailure;
                }

                finishResponseObservation(response, true);
                circuit.settle(circuitSuccessStatus(response.statusCode()));
                if (sessionIdOut != null) {
                    sessionIdOut.set(
                            response.headers().firstValue("mcp-session-id").orElse(null));
                }

                JsonNode error = envelope.path("error");
                if (error.isObject()) {
                    int code = error.path("code").asInt();
                    String message = error.path("message").asText();
                    throw new McpServiceException(code, message, error.get("data"));
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new McpServiceException(-32001, "Upstream gateway returned HTTP " + response.statusCode());
                }
                return readOnlyStoredOAuth && result != null
                        ? redactDiagnosticCredential(result, oauthCredential.accessToken())
                        : result;
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:890", failure);
                McpServiceException uncertain = circuit.failIfOpen(failure);
                if (uncertain != null
                        && !(failure instanceof Error)
                        && !(failure instanceof McpServiceException mcp
                                && mcp.data() != null
                                && (mcp.data()
                                                .path("second_attempt_not_dispatched")
                                                .asBoolean(false)
                                        || mcp.data()
                                                .path("second_response_received")
                                                .asBoolean(false)))) throw uncertain;
                throw failure;
            }
        } finally {
            if (oauthCredential != null) oauthCredential.close();
        }
    }

    private static boolean circuitSuccessStatus(int status) {
        return status != 401 && status != 403 && !GatewayGovernanceService.circuitFailureStatus(status);
    }

    private static void validateResultShape(String method, JsonNode requestParams, JsonNode result)
            throws McpServiceException {
        if (!result.path("resultType").isTextual()) {
            throw new McpServiceException(-32603, "Upstream MCP 2026-07-28 result has no resultType");
        }
        McpResultSemantics.validateResultMeta(result);
        McpResultSemantics.validateCacheableResult(method, result);
        McpResultSemantics.validateMethodResultShape(method, result);
        McpResultSemantics.requireResultCapabilities(method, requestParams, result);
    }

    /** Wait for a newly inserted Gateway to enter the background governance view before discovery. */
    public void awaitNewGatewayGovernance(String gatewayId) throws InterruptedException {
        if (governance == null || !governance.localEnabled()) return;
        long started = System.nanoTime();
        long timeout = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (true) {
            try {
                governance.localView(gatewayId);
                return;
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:932", unavailable);
                if (System.nanoTime() - started >= timeout) throw unavailable;
                Thread.sleep(10);
            }
        }
    }

    public JsonNode invoke(GatewayRecord gateway, String method) throws Exception {
        return invoke(gateway, method, null, JSON.createObjectNode(), null, null);
    }

    /** Invokes a discovery/list method while preserving the authenticated Clever caller for user-scoped OAuth. */
    public JsonNode invoke(GatewayRecord gateway, String method, GatewayRequest inbound) throws Exception {
        return invoke(
                gateway, method, null, JSON.createObjectNode(), inbound, gateway == null ? null : gateway.teamId());
    }

    private UpstreamResponse sendGoverned(
            String gatewayId,
            HttpRequest.Builder builder,
            String body,
            String method,
            Runnable onDispatchAttempt,
            PreDispatchAuthorizationCheck finalFence)
            throws Exception {
        return sendGoverned(gatewayId, builder, body, method, null, onDispatchAttempt, finalFence);
    }

    private UpstreamResponse sendGoverned(
            String gatewayId,
            HttpRequest.Builder builder,
            String body,
            String method,
            Runnable onDispatchAttempt,
            PreDispatchAuthorizationCheck finalFence,
            Duration timeout)
            throws Exception {
        return send(builder, body, method, null, onDispatchAttempt, finalFence, timeout);
    }

    private UpstreamResponse sendGoverned(
            String gatewayId,
            HttpRequest.Builder builder,
            String body,
            String method,
            java.util.Map<String, ?> retryEventAttributes,
            Runnable onDispatchAttempt,
            PreDispatchAuthorizationCheck finalFence)
            throws Exception {
        return send(builder, body, method, retryEventAttributes, onDispatchAttempt, finalFence);
    }

    private UpstreamResponse send(
            HttpRequest.Builder builder,
            String body,
            String method,
            Map<String, ?> retryEventAttributes,
            Runnable onDispatchAttempt,
            PreDispatchAuthorizationCheck finalFence)
            throws Exception {
        return send(builder, body, method, retryEventAttributes, onDispatchAttempt, finalFence, requestTimeout);
    }

    private UpstreamResponse send(
            HttpRequest.Builder builder,
            String body,
            String method,
            Map<String, ?> retryEventAttributes,
            Runnable onDispatchAttempt,
            PreDispatchAuthorizationCheck finalFence,
            Duration timeout)
            throws Exception {
        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeMcpMethod(method);
        TelemetryTracer.SpanScope span = tracer.startClientSpan(
                "MCP " + metricMethod,
                Map.of("rpc.system", "mcp", "rpc.method", metricMethod, "http.request.method", "POST"));
        var fenceFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var dispatched = new AtomicBoolean();
        var fenceNanos = new AtomicLong();
        boolean apacheToolCall = toolCallTransport != null && "tools/call".equals(method);
        PreDispatchAuthorizationCheck check = () -> {
            long fenceStarted = metrics.startTimer();
            try {
                finalFence.check();
            } catch (Exception | Error denied) {
                fenceFailure.set(denied);
                throw denied;
            } finally {
                if (fenceStarted != 0) fenceNanos.set(System.nanoTime() - fenceStarted);
            }
        };
        Runnable markDispatch = () -> {
            onDispatchAttempt.run();
            dispatched.set(true);
        };
        try {
            if (retryEventAttributes != null && !retryEventAttributes.isEmpty()) {
                span.addEvent("retry", retryEventAttributes);
            }
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());
            byte[] apacheBody = apacheToolCall ? body.getBytes(StandardCharsets.UTF_8) : null;
            HttpRequest request = builder.POST(
                            apacheToolCall
                                    ? HttpRequest.BodyPublishers.ofByteArray(apacheBody)
                                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            // Validate arguments before marking an actual transport attempt.
            if (timeout.isZero() || timeout.isNegative())
                throw new IllegalArgumentException("deadline must be positive");
            if (maxResponseBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
            int status;
            HttpHeaders responseHeaders;
            byte[] responseBytes;
            try {
                long roundTripStarted = metrics.startTimer();
                try {
                    if (apacheToolCall) {
                        var response = toolCallTransport.send(
                                request, apacheBody, timeout, maxResponseBytes, check::check, markDispatch);
                        status = response.statusCode();
                        responseHeaders = response.headers();
                        responseBytes = response.body();
                    } else if (transport == null) {
                        check.check();
                        markDispatch.run();
                        HttpResponse<byte[]> response =
                                BoundedHttpClient.send(client, request, timeout, maxResponseBytes);
                        status = response.statusCode();
                        responseHeaders = response.headers();
                        responseBytes = response.body();
                    } else {
                        var response = transport.send(request, timeout, maxResponseBytes, () -> {
                            check.check();
                            markDispatch.run();
                        });
                        status = response.statusCode();
                        responseHeaders = response.headers();
                        responseBytes = response.body();
                    }
                } finally {
                    if (roundTripStarted != 0 && fenceFailure.get() == null)
                        metrics.observeUpstreamRoundTrip(
                                PlatformRuntimeMetrics.UpstreamKind.MCP, roundTripStarted, fenceNanos.get());
                }
            } catch (IOException failure) {
                if (fenceFailure.get() == null && hasUnknownHostCause(failure)) {
                    throw UpstreamResolutionException.forUri(request.uri(), failure);
                }
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1054", failure);
                if (fenceFailure.get() != null) throw failure;
                boolean tooLarge = apacheToolCall
                        ? ApacheMcpToolTransport.isResponseLimitFailure(failure)
                        : transport == null
                                ? BoundedHttpClient.isResponseLimitFailure(failure)
                                : SingleAttemptHttpClient.isResponseLimitFailure(failure);
                if ("tools/call".equals(method) && dispatched.get()) throw transportOutcomeUnknown(false, tooLarge);
                if (tooLarge) {
                    throw new McpServiceException(
                            -32001, "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
                }
                throw failure;
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1067", interrupted);
                Thread.currentThread().interrupt();
                if (fenceFailure.get() == null && "tools/call".equals(method) && dispatched.get())
                    throw transportOutcomeUnknown(false, false);
                throw interrupted;
            } catch (RuntimeException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1074", failure);
                if (fenceFailure.get() == null && "tools/call".equals(method) && dispatched.get())
                    throw transportOutcomeUnknown(false, false);
                throw failure;
            }
            String responseBody = new String(responseBytes, StandardCharsets.UTF_8);
            return new UpstreamResponse(
                    status, responseHeaders, responseBody, method, started, span, new AtomicBoolean());
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1084", failure);
            if (fenceFailure.get() != null) {
                span.close();
                throw failure;
            }
            span.addEvent(
                    "exception", Map.of("exception.type", failure.getClass().getName()));
            span.markError();
            metrics.observeUpstreamMcp(method, 0, "upstream_error", started);
            span.close();
            throw failure;
        }
    }

    private static boolean hasUnknownHostCause(Throwable failure) {
        Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof UnknownHostException) return true;
        }
        return false;
    }

    private static McpServiceException transportOutcomeUnknown(boolean responseReceived, boolean oversized) {
        var data = JSON.createObjectNode();
        data.put("dispatch_attempted", true);
        if (responseReceived) data.put("response_received", true);
        data.put("outcome", "unknown");
        data.put("retryable", false);
        return new McpServiceException(
                oversized ? -32001 : -32003,
                oversized
                        ? "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES"
                        : "Upstream request attempted; outcome unknown. Do not retry automatically.",
                data);
    }

    private static McpServiceException invalidToolResponse(McpServiceException failure) {
        var data = JSON.createObjectNode();
        data.put("dispatch_attempted", true);
        data.put("response_received", true);
        data.put("outcome", "unknown");
        data.put("retryable", false);
        String message = "Upstream Tool response is invalid; outcome unknown. Do not retry automatically.";
        if (failure.code() == McpResultSemantics.MISSING_REQUIRED_CLIENT_CAPABILITY) {
            if (failure.data() != null
                    && failure.data().path("requiredCapabilities").isObject())
                data.set(
                        "requiredCapabilities",
                        failure.data().path("requiredCapabilities").deepCopy());
            message = "Client did not declare capabilities required by result";
        } else if ("tools/call content image block mimeType must be a string".equals(failure.getMessage())
                || "tools/call content audio block mimeType must be a string".equals(failure.getMessage())) {
            // Both strings are generated locally from an exact known block type, not from upstream text.
            message = failure.getMessage();
        }
        return new McpServiceException(failure.code(), message, data);
    }

    private static McpServiceException oauthRetryPreparationOutcome() {
        var data = JSON.createObjectNode();
        data.put("first_response_received", true);
        data.put("second_attempt_not_dispatched", true);
        data.put("outcome", "unknown");
        data.put("retryable", false);
        return new McpServiceException(
                -32003,
                "First upstream response received; second Tool attempt not dispatched. Do not retry automatically.",
                data);
    }

    private static McpServiceException oauthSecondResponseOutcome() {
        var data = JSON.createObjectNode();
        data.put("first_response_received", true);
        data.put("second_response_received", true);
        data.put("outcome", "unknown");
        data.put("retryable", false);
        return new McpServiceException(
                -32003, "Both upstream responses received; outcome unknown. Do not retry automatically.", data);
    }

    private void finishResponseObservation(UpstreamResponse response, boolean protocolValid) {
        if (response == null || !response.observed().compareAndSet(false, true)) return;
        boolean httpSuccess = response.statusCode() >= 200 && response.statusCode() < 300;
        String outcome = protocolValid && httpSuccess ? "success" : "upstream_error";
        metrics.observeUpstreamMcp(response.method(), response.statusCode(), outcome, response.startedNanos());
        response.span().setHttpStatus(response.statusCode(), true);
        if (!protocolValid) {
            response.span().addEvent("exception", Map.of("exception.type", McpServiceException.class.getName()));
            response.span().markError();
        }
        response.span().close();
    }

    private static JsonNode parseResponseEnvelope(UpstreamResponse response, String responseBody, String requestId)
            throws McpServiceException {
        List<String> contentTypes = response.headers().allValues("content-type");
        if (contentTypes.size() != 1) {
            String problem = contentTypes.isEmpty() ? "missing" : "ambiguous";
            throw new McpServiceException(-32603, "Upstream returned " + problem + " Content-Type");
        }
        String contentType = contentTypes.getFirst();
        JsonNode envelope;
        try {
            if (HttpMediaTypes.isTextEventStream(contentType)) {
                envelope = finalSseResponse(responseBody, requestId);
            } else if (HttpMediaTypes.isApplicationJson(contentType)) {
                envelope = JSON.readTree(responseBody);
            } else {
                throw new McpServiceException(
                        -32603, "Upstream returned unsupported or malformed Content-Type " + contentType);
            }
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1189", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1193", e);
            throw new McpServiceException(-32603, "Upstream returned invalid MCP response");
        }
        if (envelope == null
                || !envelope.isObject()
                || !envelope.path("jsonrpc").isTextual()
                || !"2.0".equals(envelope.path("jsonrpc").asText())) {
            throw new McpServiceException(-32603, "Upstream returned invalid JSON-RPC envelope");
        }
        JsonNode id = envelope.get("id");
        // Clever sends a JSON string id. JSON-RPC requires the response id to be the same value; a numeric 1 is not
        // interchangeable with string "1" even though JsonNode.asText() would make them look equal.
        if (id == null || !id.isTextual() || !requestId.equals(id.asText())) {
            throw new McpServiceException(-32603, "Upstream JSON-RPC response id mismatch");
        }
        boolean hasResult = envelope.has("result");
        boolean hasError = envelope.has("error");
        if (hasResult == hasError) {
            throw new McpServiceException(
                    -32603, "Upstream JSON-RPC response must contain exactly one of result or error");
        }
        if (hasError) {
            JsonNode error = envelope.get("error");
            if (error == null
                    || !error.isObject()
                    || !error.path("code").isIntegralNumber()
                    || !error.path("code").canConvertToInt()
                    || !error.path("message").isTextual()) {
                throw new McpServiceException(-32603, "Upstream JSON-RPC error object is invalid");
            }
        }
        return envelope;
    }

    static String readBounded(InputStream stream, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024));
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        while (true) {
            int read = stream.read(buffer);
            if (read < 0) break;
            total += read;
            if (total > maxBytes) {
                throw new McpServiceException(
                        -32001, "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Extract the final JSON-RPC response from a finite request-scoped SSE body. */
    private static JsonNode finalSseResponse(String body, String requestId) throws Exception {
        StringBuilder data = new StringBuilder();
        JsonNode finalResponse = null;
        String normalized = body.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        for (int i = 0; i <= lines.length; i++) {
            String line = i == lines.length ? "" : lines[i];
            if (line.isEmpty()) {
                if (data.length() != 0) {
                    JsonNode event = JSON.readTree(data.toString());
                    validateSseJsonRpcMessage(event);
                    if (event.has("id")) {
                        JsonNode eventId = event.get("id");
                        if (!eventId.isTextual() || !requestId.equals(eventId.asText())) {
                            throw new McpServiceException(-32603, "Upstream request-scoped SSE response id mismatch");
                        }
                        if (finalResponse != null) {
                            throw new McpServiceException(
                                    -32603, "Upstream SSE stream returned multiple final JSON-RPC responses");
                        }
                        finalResponse = event;
                    }
                    data.setLength(0);
                }
                continue;
            }
            if (line.startsWith(":")) continue;
            if (line.startsWith("data:")) {
                String value = line.length() > 5 && line.charAt(5) == ' ' ? line.substring(6) : line.substring(5);
                if (data.length() != 0) data.append('\n');
                data.append(value);
            }
        }
        if (finalResponse == null) {
            throw new McpServiceException(-32603, "Upstream SSE stream ended without final JSON-RPC response");
        }
        return finalResponse;
    }

    private static void validateSseJsonRpcMessage(JsonNode event) throws McpServiceException {
        if (event == null
                || !event.isObject()
                || !event.path("jsonrpc").isTextual()
                || !"2.0".equals(event.path("jsonrpc").asText())) {
            throw new McpServiceException(-32603, "Upstream SSE data is not a JSON-RPC 2.0 message");
        }
        JsonNode method = event.get("method");
        JsonNode id = event.get("id");
        boolean hasResult = event.has("result");
        boolean hasError = event.has("error");
        if (method != null) {
            // MCP 2026-07-28 has no server-to-client request channel. Related messages emitted before the terminal
            // response may be notifications, but any method-bearing message with an id is a protocol-era violation.
            if (!method.isTextual() || method.asText().isBlank() || id != null || hasResult || hasError) {
                throw new McpServiceException(-32603, "Upstream SSE data is not a valid JSON-RPC notification");
            }
            JsonNode params = event.get("params");
            if (params != null && !params.isObject()) {
                throw new McpServiceException(-32603, "Upstream SSE JSON-RPC params must be an object");
            }
            return;
        }
        if (id == null || !(id.isTextual() || id.isNumber()) || hasResult == hasError) {
            throw new McpServiceException(-32603, "Upstream SSE data is not a valid JSON-RPC response");
        }
    }

    private static String headerIgnoreCase(Map<String, String> headers, String name) {
        String found = null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!entry.getKey().equalsIgnoreCase(name)) continue;
            if (found != null) throw new IllegalArgumentException("Duplicate diagnostic header: " + name);
            found = entry.getValue();
        }
        return found;
    }

    private static JsonNode redactDiagnosticCredential(JsonNode value, String credential) {
        if (value == null || credential == null || credential.isEmpty()) return value;
        if (value.isTextual()) return JSON.valueToTree(value.asText().replace(credential, "[REDACTED]"));
        if (value.isObject()) {
            ObjectNode sanitized = JSON.createObjectNode();
            value.properties()
                    .forEach(entry -> sanitized.set(
                            entry.getKey().replace(credential, "[REDACTED]"),
                            redactDiagnosticCredential(entry.getValue(), credential)));
            return sanitized;
        }
        if (value.isArray()) {
            ArrayNode sanitized = JSON.createArrayNode();
            value.forEach(item -> sanitized.add(redactDiagnosticCredential(item, credential)));
            return sanitized;
        }
        return value.deepCopy();
    }

    private static void applyDiagnosticHeaders(
            HttpRequest.Builder builder, Map<String, String> headers, Set<String> removed) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) throw new IllegalArgumentException("Diagnostic header name is required");
            String lower = key.toLowerCase(Locale.ROOT);
            if (removed.contains(lower)) continue;
            if ("authorization".equals(lower)) {
                builder.setHeader("authorization", McpHeaderCodec.encodeHeaderValue(entry.getValue()));
                continue;
            }
            if (PROTECTED_HEADERS.contains(lower) || IdentityPropagationCodec.reservedHeader(lower)) continue;
            builder.setHeader(key, McpHeaderCodec.encodeHeaderValue(entry.getValue()));
        }
    }

    private static void applyConnectivityHeaders(
            HttpRequest.Builder builder, Map<String, String> headers, Set<String> removed) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) throw new IllegalArgumentException("Diagnostic header name is required");
            String lower = key.toLowerCase(Locale.ROOT);
            if (removed.contains(lower)
                    || "host".equals(lower)
                    || "content-length".equals(lower)
                    || "clever-workload-authorization".equals(lower)
                    || lower.startsWith("mcp-")
                    || IdentityPropagationCodec.reservedHeader(lower)) continue;
            builder.setHeader(key, McpHeaderCodec.encodeHeaderValue(entry.getValue()));
        }
    }

    private static String normalizeConnectivityMethod(String method) {
        String normalized = method == null ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(normalized)) {
            throw new IllegalArgumentException("Gateway connectivity test method is not supported");
        }
        return normalized;
    }

    private record DiagnosticOptions(
            String protocolVersion,
            boolean includeRequestMeta,
            String sessionId,
            Map<String, String> headers,
            GatewayOAuthTokenProvider.ResolvedAccessToken storedCredential,
            Duration timeout,
            String targetUrl) {
        private DiagnosticOptions(
                String protocolVersion, boolean includeRequestMeta, String sessionId, Map<String, String> headers) {
            this(protocolVersion, includeRequestMeta, sessionId, headers, null, null, null);
        }
    }

    public record ProbeResult(JsonNode result, String sessionId) {}

    public record ConnectivityResult(int statusCode, String body, int latencyMs) {}

    private static Set<String> lowerSet(Iterable<String> values) {
        Set<String> result = new HashSet<>();
        for (String value : values) result.add(value.toLowerCase(Locale.ROOT));
        return result;
    }

    private static final class CircuitSettlement {
        private final GatewayGovernanceService governance;
        private final String gatewayId;
        private final GovernanceFastPath fastPath;
        private final icu.funkye.clever.governance.ReplicaCircuitBreaker.Admission localAdmission;
        private boolean settled;
        private boolean dispatched;
        private boolean responseReceived;

        private CircuitSettlement(
                GatewayGovernanceService governance,
                String gatewayId,
                GovernanceFastPath fastPath,
                icu.funkye.clever.governance.ReplicaCircuitBreaker.Admission localAdmission) {
            this.governance = governance;
            this.gatewayId = gatewayId;
            this.fastPath = fastPath;
            this.localAdmission = localAdmission;
            this.settled = governance == null;
        }

        private void markDispatch() {
            dispatched = true;
            responseReceived = false;
        }

        private void markResponseReceived() {
            responseReceived = true;
        }

        private void settle(boolean success) throws Exception {
            if (settled) return;
            // Mark first: recordCall may persist the transition and then throw. Retrying from a catch/finally path
            // could otherwise consume the same HALF_OPEN probe twice.
            settled = true;
            if (localAdmission != null) {
                localAdmission.complete(dispatched, success, System.currentTimeMillis());
                if (fastPath == null || !dispatched) return;
            }
            if (fastPath != null) {
                if (!dispatched) return;
                try {
                    var current = fastPath.freshLookup().current();
                    if (current == null || !current.available()) throw new IllegalStateException();
                    // Admission was fenced against an empty policy immediately before dispatch.
                    // A policy appearing after that point governs later attempts, not this one;
                    // retroactively writing it would add JDBC to the data plane and settle an
                    // attempt that never acquired a permit under that policy.
                } catch (Exception failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1368", failure);
                    // The remote tool may already have side effects. Never expose policy,
                    // credential, or JDBC exception details, and never suggest a safe retry.
                    throw dispatchedOutcomeUnknown(responseReceived);
                }
                return;
            }
            governance.recordCall(gatewayId, success);
        }

        private McpServiceException failIfOpen(Throwable failure) {
            if (settled) return null;
            try {
                settle(false);
            } catch (Exception governanceFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java:1384", governanceFailure);
                if (fastPath != null && dispatched) return dispatchedOutcomeUnknown(responseReceived);
                // Transport uncertainty is a sanitized public result; attaching a
                // storage exception can expose JDBC addresses or credentials.
                if (!(failure instanceof McpServiceException mcp
                        && mcp.data() != null
                        && (mcp.data().path("dispatch_attempted").asBoolean(false)
                                || mcp.data()
                                        .path("second_attempt_not_dispatched")
                                        .asBoolean(false)
                                || mcp.data().path("second_response_received").asBoolean(false)))) {
                    failure.addSuppressed(governanceFailure);
                }
            }
            return null;
        }

        private static McpServiceException dispatchedOutcomeUnknown(boolean responseReceived) {
            var data = JSON.createObjectNode();
            data.put("dispatch_attempted", true);
            if (responseReceived) data.put("response_received", true);
            data.put("outcome", "unknown");
            data.put("retryable", false);
            return new McpServiceException(
                    -32003, "Upstream request attempted; outcome unknown. Do not retry automatically.", data);
        }
    }

    private record UpstreamResponse(
            int statusCode,
            HttpHeaders headers,
            String body,
            String method,
            long startedNanos,
            TelemetryTracer.SpanScope span,
            AtomicBoolean observed) {}
}
