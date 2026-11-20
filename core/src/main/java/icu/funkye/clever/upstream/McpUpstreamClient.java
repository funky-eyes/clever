package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpHeaderCodec;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.HttpMediaTypes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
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

/** Stateless MCP 2026-07-28 upstream client. No session affinity or Redis is required. */
public final class McpUpstreamClient {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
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
    private final Duration requestTimeout;
    private final int maxResponseBytes;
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
        this.targetPolicy =
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider = VaultPerUserCredentialProvider.fromSystem();
        this.identityPropagation = IdentityPropagationSettings.fromSystem();
        this.identitySigner = IdentityPropagationSigner.fromSystem();
        this.governance = governance;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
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
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.requestTimeout = java.util.Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.maxResponseBytes = maxResponseBytes;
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

    /** Single-response byte budget used by higher-level bounded aggregation. */
    public int maxResponseBytes() {
        return maxResponseBytes;
    }

    /** Validates static Gateway/IdP egress boundaries without performing caller-scoped authentication. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        targetPolicy.validate(gateway.url());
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

    public JsonNode invoke(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck)
            throws Exception {
        return invokeInternal(gateway, method, name, params, inbound, identityTeamId, authorizationCheck, true);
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
        return invokeInternal(gateway, method, name, params, inbound, identityTeamId, authorizationCheck, false);
    }

    private JsonNode invokeInternal(
            GatewayRecord gateway,
            String method,
            String name,
            JsonNode params,
            GatewayRequest inbound,
            String identityTeamId,
            PreDispatchAuthorizationCheck authorizationCheck,
            boolean allowExchange401Retry)
            throws Exception {
        URI uri = targetPolicy.validate(gateway.url());
        Principal upstreamPrincipal =
                inbound == null || inbound.principal() == null ? Principal.anonymous() : inbound.principal();
        boolean identityDisclosureAllowed = identitySigner.disclosureAllowed(uri);
        String requestId = Long.toString(ids.incrementAndGet());
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", requestId);
        body.put("method", method);
        ObjectNode requestParams =
                params != null && params.isObject() ? ((ObjectNode) params).deepCopy() : JSON.createObjectNode();
        ObjectNode meta = requestParams.withObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        if (!meta.path("io.modelcontextprotocol/clientInfo").isObject()) {
            ObjectNode clientInfo = meta.putObject("io.modelcontextprotocol/clientInfo");
            clientInfo.put("name", "clever");
            clientInfo.put("version", CleverVersion.VERSION);
        }
        // Per-request capabilities are security-sensitive extension opt-ins. Preserve the caller's
        // declaration; only synthesize an empty object when absent.
        if (!meta.path("io.modelcontextprotocol/clientCapabilities").isObject()) {
            meta.putObject("io.modelcontextprotocol/clientCapabilities");
        }
        // io.clever/identity is a reserved trust-boundary field. Caller-provided values are removed even when
        // propagation is disabled, and enabled values are rebuilt solely from the authenticated Principal.
        IdentityPropagationCodec.applyMcpMeta(
                meta,
                identityPropagation.mcpMetaEnabled() && identityDisclosureAllowed ? upstreamPrincipal : null,
                identityTeamId);
        body.set("params", requestParams);

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", McpGatewayHandler.PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null && !name.isBlank()) {
            builder.header("Mcp-Name", McpHeaderCodec.encodeHeaderValue(name));
        }

        GatewayGovernanceService.HeaderRules governanceHeaders =
                governance == null ? null : governance.headerRules(gateway.id(), gateway.removeHeaders());
        Set<String> removed =
                governanceHeaders == null ? lowerSet(gateway.removeHeaders()) : governanceHeaders.removedHeaders();
        boolean appBridgeInbound = inbound != null
                && inbound.path() != null
                && ("/appbridge/sessions".equals(inbound.path())
                        || inbound.path().startsWith("/appbridge/sessions/"));
        if (inbound != null) {
            inbound.headers().forEach((header, values) -> {
                String lower = header.toLowerCase(Locale.ROOT);
                if (removed.contains(lower)) return;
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
        if (!oauth && inbound != null && upstreamPrincipal.authenticated()) {
            try {
                perUserCredentials = perUserCredentialProvider.resolve(gateway, upstreamPrincipal);
            } catch (Exception ignored) {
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
        if (identityPropagation.headerMode() != IdentityPropagationCodec.HeaderMode.NONE && identityDisclosureAllowed) {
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
        if (oauth) {
            oauthCredential = oauthTokenProvider.resolveAccessToken(
                    gateway, upstreamPrincipal, inboundAuthorization, authorizationCheck);
            builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
        }

        String outboundBody = JSON.writeValueAsString(body);
        GatewayGovernanceStore.CircuitPermit circuitPermit = governance == null
                ? GatewayGovernanceStore.CircuitPermit.closed()
                : governance.beforeCall(gateway.id());
        if (!circuitPermit.allowed()) {
            throw new McpServiceException(-32001, "Upstream Gateway circuit breaker is open");
        }
        CircuitSettlement circuit = new CircuitSettlement(governance, gateway.id());
        try {
            if (authorizationCheck != null) authorizationCheck.check();
            UpstreamResponse response = sendGoverned(gateway.id(), builder, outboundBody, method);
            boolean tokenExchangeRetried = false;
            if (allowExchange401Retry
                    && oauth
                    && response.statusCode() == 401
                    && oauthTokenProvider.invalidateTokenExchange(oauthCredential)) {
                finishResponseObservation(response, true);
                // A 401 means the exchanged credential was rejected before the MCP request could be authorized.
                // Evict the cache and perform exactly one fresh exchange/retry; never forward the original user JWT.
                tokenExchangeRetried = true;
                oauthTokenProvider.metrics().upstream401Retry();
                oauthCredential = oauthTokenProvider.resolveAccessToken(
                        gateway, upstreamPrincipal, inboundAuthorization, authorizationCheck);
                builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
                if (authorizationCheck != null) authorizationCheck.check();
                response = sendGoverned(
                        gateway.id(),
                        builder,
                        outboundBody,
                        method,
                        Map.of("retry.reason", "oauth_token_exchange_401", "retry.attempt", 2));
            }
            if (tokenExchangeRetried && response.statusCode() == 401) {
                finishResponseObservation(response, true);
                oauthTokenProvider.metrics().upstream401Failure();
                oauthTokenProvider.invalidateTokenExchange(oauthCredential);
                throw new McpServiceException(
                        -32001, "Upstream Gateway rejected a freshly exchanged OAuth token with HTTP 401");
            }
            if (oauth && response.statusCode() == 401) {
                finishResponseObservation(response, true);
                // RFC 9728 challenges must be processed before JSON-RPC parsing because an OAuth 401 body need not be
                // a JSON-RPC envelope. A resource_metadata challenge also invalidates the rejected local credential.
                oauthTokenProvider.handleUnauthorizedChallenge(
                        gateway,
                        upstreamPrincipal,
                        response.headers(),
                        oauthCredential == null ? null : oauthCredential.accessToken(),
                        authorizationCheck);
            }

            JsonNode envelope;
            JsonNode result = null;
            try {
                envelope = parseResponseEnvelope(response, response.body(), requestId);
                if (envelope.has("result")) {
                    result = envelope.get("result");
                    validateResultShape(method, requestParams, result);
                }
            } catch (McpServiceException protocolFailure) {
                finishResponseObservation(response, false);
                throw protocolFailure;
            }

            finishResponseObservation(response, true);
            circuit.settle(circuitSuccessStatus(response.statusCode()));

            JsonNode error = envelope.path("error");
            if (error.isObject()) {
                int code = error.path("code").asInt();
                String message = error.path("message").asText();
                throw new McpServiceException(code, message, error.get("data"));
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new McpServiceException(-32001, "Upstream gateway returned HTTP " + response.statusCode());
            }
            return result;
        } catch (Exception | Error failure) {
            circuit.failIfOpen(failure);
            throw failure;
        }
    }

    private static boolean circuitSuccessStatus(int status) {
        return status != 401 && status != 403 && !GatewayGovernanceService.circuitFailureStatus(status);
    }

    private static void validateResultShape(String method, JsonNode requestParams, JsonNode result)
            throws McpServiceException {
        McpResultSemantics.validateResultMeta(result);
        McpResultSemantics.validateCacheableResult(method, result);
        McpResultSemantics.validateMethodResultShape(method, result);
        McpResultSemantics.requireResultCapabilities(method, requestParams, result);
    }

    public JsonNode invoke(GatewayRecord gateway, String method) throws Exception {
        return invoke(gateway, method, null, JSON.createObjectNode(), null, null);
    }

    /** Invokes a discovery/list method while preserving the authenticated Clever caller for user-scoped OAuth. */
    public JsonNode invoke(GatewayRecord gateway, String method, GatewayRequest inbound) throws Exception {
        return invoke(
                gateway, method, null, JSON.createObjectNode(), inbound, gateway == null ? null : gateway.teamId());
    }

    private UpstreamResponse sendGoverned(String gatewayId, HttpRequest.Builder builder, String body, String method)
            throws Exception {
        return sendGoverned(gatewayId, builder, body, method, null);
    }

    private UpstreamResponse sendGoverned(
            String gatewayId,
            HttpRequest.Builder builder,
            String body,
            String method,
            java.util.Map<String, ?> retryEventAttributes)
            throws Exception {
        return send(builder, body, method, retryEventAttributes);
    }

    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method) throws Exception {
        return send(builder, body, method, null);
    }

    private UpstreamResponse send(
            HttpRequest.Builder builder, String body, String method, Map<String, ?> retryEventAttributes)
            throws Exception {
        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeMcpMethod(method);
        TelemetryTracer.SpanScope span = tracer.startClientSpan(
                "MCP " + metricMethod,
                Map.of("rpc.system", "mcp", "rpc.method", metricMethod, "http.request.method", "POST"));
        try {
            if (retryEventAttributes != null && !retryEventAttributes.isEmpty()) {
                span.addEvent("retry", retryEventAttributes);
            }
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response;
            try {
                response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
            } catch (IOException failure) {
                if (BoundedHttpClient.isResponseLimitFailure(failure)) {
                    throw new McpServiceException(
                            -32001, "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
                }
                throw failure;
            }
            String responseBody = new String(response.body(), StandardCharsets.UTF_8);
            return new UpstreamResponse(
                    response.statusCode(),
                    response.headers(),
                    responseBody,
                    method,
                    started,
                    span,
                    new AtomicBoolean());
        } catch (Exception | Error failure) {
            span.addEvent(
                    "exception", Map.of("exception.type", failure.getClass().getName()));
            span.markError();
            metrics.observeUpstreamMcp(method, 0, "upstream_error", started);
            span.close();
            throw failure;
        }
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
            throw e;
        } catch (Exception e) {
            throw new McpServiceException(-32603, "Upstream returned invalid MCP response");
        }
        if (envelope == null
                || !envelope.isObject()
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

    private static Set<String> lowerSet(Iterable<String> values) {
        Set<String> result = new HashSet<>();
        for (String value : values) result.add(value.toLowerCase(Locale.ROOT));
        return result;
    }

    private static final class CircuitSettlement {
        private final GatewayGovernanceService governance;
        private final String gatewayId;
        private boolean settled;

        private CircuitSettlement(GatewayGovernanceService governance, String gatewayId) {
            this.governance = governance;
            this.gatewayId = gatewayId;
            this.settled = governance == null;
        }

        private void settle(boolean success) throws Exception {
            if (settled) return;
            // Mark first: recordCall may persist the transition and then throw. Retrying from a catch/finally path
            // could otherwise consume the same HALF_OPEN probe twice.
            settled = true;
            governance.recordCall(gatewayId, success);
        }

        private void failIfOpen(Throwable failure) {
            if (settled) return;
            try {
                settle(false);
            } catch (Exception governanceFailure) {
                failure.addSuppressed(governanceFailure);
            }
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
