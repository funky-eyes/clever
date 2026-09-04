package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpHeaderCodec;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Stateless MCP 2026-07-28 upstream client. No session affinity or Redis is required. */
public final class McpUpstreamClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> PROTECTED_HEADERS = Set.of(
            "host", "content-length", "content-type", "accept", "authorization", "clever-workload-authorization",
            "mcp-protocol-version", "mcp-method", "mcp-name", "mcp-session-id", "last-event-id");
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

    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider,
                             PlatformRuntimeMetrics metrics) {
        this(config, oauthTokenProvider, metrics, TelemetryTracer.disabled());
    }

    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider,
                             PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this(config, oauthTokenProvider, metrics, tracer, null);
    }

    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider,
                             PlatformRuntimeMetrics metrics, TelemetryTracer tracer,
                             GatewayGovernanceService governance) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(config.upstreamConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_2)
                .build();
        this.requestTimeout = config.upstreamRequestTimeout();
        this.maxResponseBytes = config.upstreamMaxResponseBytes();
        this.targetPolicy = new UpstreamTargetPolicy(
                config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider = VaultPerUserCredentialProvider.fromSystem();
        this.identityPropagation = IdentityPropagationSettings.fromSystem();
        this.identitySigner = IdentityPropagationSigner.fromSystem();
        this.governance = governance;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider,
                PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics,
                TelemetryTracer.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics, tracer,
                PerUserCredentialProvider.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer,
                      PerUserCredentialProvider perUserCredentialProvider) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics, tracer,
                perUserCredentialProvider, IdentityPropagationSettings.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer,
                      PerUserCredentialProvider perUserCredentialProvider,
                      IdentityPropagationSettings identityPropagation) {
        this(client, requestTimeout, maxResponseBytes, targetPolicy, oauthTokenProvider, metrics, tracer,
                perUserCredentialProvider, identityPropagation, IdentityPropagationSigner.disabled());
    }

    McpUpstreamClient(HttpClient client, Duration requestTimeout, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, GatewayOAuthTokenProvider oauthTokenProvider,
                      PlatformRuntimeMetrics metrics, TelemetryTracer tracer,
                      PerUserCredentialProvider perUserCredentialProvider,
                      IdentityPropagationSettings identityPropagation, IdentityPropagationSigner identitySigner) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.requestTimeout = java.util.Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.oauthTokenProvider = java.util.Objects.requireNonNull(oauthTokenProvider, "oauthTokenProvider");
        this.perUserCredentialProvider = java.util.Objects.requireNonNull(perUserCredentialProvider, "perUserCredentialProvider");
        this.identityPropagation = java.util.Objects.requireNonNull(identityPropagation, "identityPropagation");
        this.identitySigner = java.util.Objects.requireNonNull(identitySigner, "identitySigner");
        this.governance = null;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }

    /** Validates static Gateway/IdP egress boundaries without performing caller-scoped authentication. */
    public void validateConfiguration(GatewayRecord gateway) throws Exception {
        if (gateway == null) throw new IllegalArgumentException("Gateway is required");
        targetPolicy.validate(gateway.url());
        GatewayCredentialResolver.validate(gateway);
        oauthTokenProvider.validateConfiguration(gateway);
    }

    public JsonNode invoke(GatewayRecord gateway, String method, String name, JsonNode params,
                           GatewayRequest inbound) throws Exception {
        return invoke(gateway, method, name, params, inbound, null);
    }

    /**
     * Invokes one MCP 2026-07-28 operation and optionally identifies the already-authorized team-scoped entity.
     * Production data-plane calls always retain the strict 2026-07-28 resultType contract.
     */
    public JsonNode invoke(GatewayRecord gateway, String method, String name, JsonNode params,
                           GatewayRequest inbound, String identityTeamId) throws Exception {
        return invokeProtocol(gateway, method, name, params, inbound, identityTeamId,
                McpGatewayHandler.PROTOCOL_VERSION, true, true, null, Map.of()).result();
    }

    /**
     * Diagnostic-only raw MCP probe used by management Test Connection. It shares the exact egress,
     * credential, OAuth, governance, tracing and response-size boundaries of normal upstream calls, while
     * allowing the probe to negotiate an older protocol without weakening the production data plane.
     */
    public ProbeResult probe(GatewayRecord gateway, String method, JsonNode params, GatewayRequest inbound,
                             String protocolVersion, boolean includeRequestMeta, String sessionId,
                             Map<String, String> diagnosticHeaders) throws Exception {
        if (protocolVersion == null || protocolVersion.isBlank()) {
            throw new IllegalArgumentException("MCP probe protocolVersion is required");
        }
        InvocationResult response = invokeProtocol(gateway, method, null, params, inbound,
                gateway == null ? null : gateway.teamId(), protocolVersion, includeRequestMeta,
                false, sessionId, diagnosticHeaders == null ? Map.of() : diagnosticHeaders);
        return new ProbeResult(response.result(), response.sessionId());
    }

    /**
     * ContextForge-compatible raw connectivity probe. Unlike {@link #probe}, this method does not require an MCP
     * envelope and passes the upstream HTTP status/body through to the diagnostic layer. It still uses Clever's
     * SSRF policy, typed credentials, OAuth token store, per-user Vault, request deadline and response-size bound.
     */
    public ConnectivityResult connectivityProbe(GatewayRecord gateway, String method, JsonNode requestBody,
                                                GatewayRequest inbound, Map<String, String> diagnosticHeaders)
            throws Exception {
        URI uri = targetPolicy.validate(gateway.url());
        String httpMethod = normalizeConnectivityMethod(method);
        Principal upstreamPrincipal = inbound == null || inbound.principal() == null
                ? Principal.anonymous() : inbound.principal();
        Map<String, String> explicitHeaders = diagnosticHeaders == null ? Map.of() : diagnosticHeaders;
        Set<String> removed = governance == null
                ? lowerSet(gateway.removeHeaders()) : governance.headerRules(gateway.id(), gateway.removeHeaders()).removedHeaders();
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("accept", "GET".equals(httpMethod) ? "text/event-stream" : "application/json, text/event-stream");
        if ("POST".equals(httpMethod)) builder.header("content-type", "application/json");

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
            if (removed.contains(lower) || PROTECTED_HEADERS.contains(lower)
                    || IdentityPropagationCodec.reservedHeader(lower)) continue;
            if ("x-api-key".equals(lower)
                    && GatewayCredentialResolver.STATIC_API_KEY.equalsIgnoreCase(gateway.authType())) continue;
            builder.header(entry.getKey(), entry.getValue());
        }
        if (oauth && explicitAuthorization == null) {
            String inboundAuthorization = inbound == null ? null : inbound.header("authorization");
            GatewayOAuthTokenProvider.ResolvedAccessToken credential =
                    oauthTokenProvider.resolveAccessToken(gateway, upstreamPrincipal, inboundAuthorization);
            builder.setHeader("authorization", "Bearer " + credential.accessToken());
        }
        applyConnectivityHeaders(builder, explicitHeaders, removed);

        long started = System.nanoTime();
        HttpRequest request;
        if ("GET".equals(httpMethod)) {
            request = builder.GET().build();
        } else if (requestBody == null || requestBody.isNull()) {
            request = builder.POST(HttpRequest.BodyPublishers.noBody()).build();
        } else {
            request = builder.POST(HttpRequest.BodyPublishers.ofString(
                    JSON.writeValueAsString(requestBody), StandardCharsets.UTF_8)).build();
        }
        HttpResponse<byte[]> response;
        try {
            response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
        } catch (IOException failure) {
            if (BoundedHttpClient.isResponseLimitFailure(failure)) {
                throw new McpServiceException(-32001,
                        "Gateway test response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
            }
            throw failure;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        int latencyMs = (int) Math.min(Integer.MAX_VALUE,
                Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
        return new ConnectivityResult(response.statusCode(), body, latencyMs);
    }

    private InvocationResult invokeProtocol(GatewayRecord gateway, String method, String name, JsonNode params,
                                            GatewayRequest inbound, String identityTeamId, String protocolVersion,
                                            boolean includeRequestMeta, boolean requireModernResultType,
                                            String sessionId, Map<String, String> diagnosticHeaders) throws Exception {
        URI uri = targetPolicy.validate(gateway.url());
        Principal upstreamPrincipal = inbound == null || inbound.principal() == null
                ? Principal.anonymous() : inbound.principal();
        boolean identityDisclosureAllowed = identitySigner.disclosureAllowed(uri);
        String requestId = Long.toString(ids.incrementAndGet());
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", requestId);
        body.put("method", method);
        ObjectNode requestParams = params != null && params.isObject()
                ? ((ObjectNode) params).deepCopy() : JSON.createObjectNode();
        if (includeRequestMeta) {
            ObjectNode meta = requestParams.withObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", protocolVersion);
            if (!meta.path("io.modelcontextprotocol/clientInfo").isObject()) {
                ObjectNode clientInfo = meta.putObject("io.modelcontextprotocol/clientInfo");
                clientInfo.put("name", "clever");
                clientInfo.put("version", "0.3.0-SNAPSHOT");
            }
            // Per-request capabilities are security-sensitive extension opt-ins. Preserve the caller's
            // declaration; only synthesize an empty object when absent.
            if (!meta.path("io.modelcontextprotocol/clientCapabilities").isObject()) {
                meta.putObject("io.modelcontextprotocol/clientCapabilities");
            }
            // io.clever/identity is a reserved trust-boundary field. Caller-provided values are removed even when
            // propagation is disabled, and enabled values are rebuilt solely from the authenticated Principal.
            IdentityPropagationCodec.applyMcpMeta(meta,
                    identityPropagation.mcpMetaEnabled() && identityDisclosureAllowed ? upstreamPrincipal : null,
                    identityTeamId);
        }
        body.set("params", requestParams);

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", McpHeaderCodec.encodeHeaderValue(protocolVersion))
                .header("Mcp-Method", method);
        if (name != null && !name.isBlank()) {
            builder.header("Mcp-Name", McpHeaderCodec.encodeHeaderValue(name));
        }
        if (sessionId != null && !sessionId.isBlank()) {
            builder.header("Mcp-Session-Id", McpHeaderCodec.encodeHeaderValue(sessionId));
        }

        GatewayGovernanceService.HeaderRules governanceHeaders = governance == null ? null
                : governance.headerRules(gateway.id(), gateway.removeHeaders());
        Set<String> removed = governanceHeaders == null
                ? lowerSet(gateway.removeHeaders()) : governanceHeaders.removedHeaders();
        if (inbound != null) {
            inbound.headers().forEach((header, values) -> {
                String lower = header.toLowerCase(Locale.ROOT);
                if (removed.contains(lower)) return;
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
        String diagnosticAuthorization = headerIgnoreCase(diagnosticHeaders, "authorization");
        // Authentication credentials are injected only through the typed credential resolver. Generic
        // addHeaders remains subject to PROTECTED_HEADERS and therefore cannot spoof Authorization.
        Map<String,String> perUserCredentials = Map.of();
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
            if (removed.contains(lower) || PROTECTED_HEADERS.contains(lower)
                    || IdentityPropagationCodec.reservedHeader(lower)) continue;
            if (oauth && "authorization".equals(lower)) continue;
            builder.header(entry.getKey(), entry.getValue());
        }
        if (identityPropagation.headerMode() != IdentityPropagationCodec.HeaderMode.NONE
                && identityDisclosureAllowed) {
            java.util.LinkedHashMap<String, String> identityHeaders = new java.util.LinkedHashMap<>();
            IdentityPropagationCodec.headers(upstreamPrincipal, identityPropagation.headerMode(), identityTeamId)
                    .forEach((header, value) -> {
                        if (!removed.contains(header.toLowerCase(Locale.ROOT))) identityHeaders.put(header, value);
                    });
            identitySigner.authenticate(uri, identityHeaders).forEach(builder::setHeader);
        }

        String inboundAuthorization = inbound == null ? null : inbound.header("authorization");
        GatewayOAuthTokenProvider.ResolvedAccessToken oauthCredential = null;
        if (oauth && diagnosticAuthorization == null) {
            oauthCredential = oauthTokenProvider.resolveAccessToken(gateway, upstreamPrincipal, inboundAuthorization);
            builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
        }
        applyDiagnosticHeaders(builder, diagnosticHeaders, removed);

        String outboundBody = JSON.writeValueAsString(body);
        GatewayGovernanceStore.CircuitPermit circuitPermit = governance == null
                ? GatewayGovernanceStore.CircuitPermit.closed() : governance.beforeCall(gateway.id());
        if (!circuitPermit.allowed()) {
            throw new McpServiceException(-32001, "Upstream Gateway circuit breaker is open");
        }
        UpstreamResponse response = sendGoverned(gateway.id(), builder, outboundBody, method);
        boolean tokenExchangeRetried = false;
        if (oauth && diagnosticAuthorization == null && response.statusCode() == 401
                && oauthTokenProvider.invalidateTokenExchange(oauthCredential)) {
            tokenExchangeRetried = true;
            oauthTokenProvider.metrics().upstream401Retry();
            oauthCredential = oauthTokenProvider.resolveAccessToken(gateway, upstreamPrincipal, inboundAuthorization);
            builder.setHeader("authorization", "Bearer " + oauthCredential.accessToken());
            response = sendGoverned(gateway.id(), builder, outboundBody, method, Map.of(
                    "retry.reason", "oauth_token_exchange_401",
                    "retry.attempt", 2));
        }
        if (tokenExchangeRetried && response.statusCode() == 401) {
            oauthTokenProvider.metrics().upstream401Failure();
            oauthTokenProvider.invalidateTokenExchange(oauthCredential);
            throw new McpServiceException(-32001,
                    "Upstream Gateway rejected a freshly exchanged OAuth token with HTTP 401");
        }
        if (oauth && diagnosticAuthorization == null && response.statusCode() == 401) {
            oauthTokenProvider.handleUnauthorizedChallenge(
                    gateway, upstreamPrincipal, response.headers(),
                    oauthCredential == null ? null : oauthCredential.accessToken());
        }

        if (governance != null) {
            governance.recordCall(gateway.id(), !GatewayGovernanceService.circuitFailureStatus(response.statusCode()));
        }

        // Diagnostics classify credential rejection before JSON-RPC parsing because a 401/403 body need not
        // be a JSON-RPC envelope. Production invocation keeps its existing strict behavior.
        if (!requireModernResultType && (response.statusCode() == 401 || response.statusCode() == 403)) {
            throw new McpServiceException(-32004,
                    "Upstream Gateway rejected credentials with HTTP " + response.statusCode());
        }

        JsonNode envelope = parseResponseEnvelope(response, response.body(), requestId);
        JsonNode error = envelope.path("error");
        if (error.isObject()) {
            int code = error.path("code").canConvertToInt() ? error.path("code").asInt() : -32000;
            String message = error.path("message").asText("Upstream MCP error");
            throw new McpServiceException(code, message, error.get("data"));
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new McpServiceException(-32001,
                    "Upstream gateway returned HTTP " + response.statusCode());
        }
        if (!envelope.has("result")) {
            throw new McpServiceException(-32603, "Upstream JSON-RPC response has no result");
        }
        JsonNode result = envelope.get("result");
        if (!result.isObject()) {
            throw new McpServiceException(-32603, "Upstream MCP result is not an object");
        }
        if (requireModernResultType) {
            if (!result.path("resultType").isTextual()) {
                throw new McpServiceException(-32603, "Upstream MCP 2026-07-28 result has no resultType");
            }
            String resultType = result.path("resultType").asText();
            if (!("complete".equals(resultType) || ("task".equals(resultType) && "tools/call".equals(method)))) {
                throw new McpServiceException(-32603, "Upstream returned invalid resultType for " + method);
            }
        }
        return new InvocationResult(result,
                response.headers().firstValue("mcp-session-id").orElse(null));
    }

    public JsonNode invoke(GatewayRecord gateway, String method) throws Exception {
        return invoke(gateway, method, null, JSON.createObjectNode(), null, null);
    }

    /** Invokes a discovery/list method while preserving the authenticated Clever caller for user-scoped OAuth. */
    public JsonNode invoke(GatewayRecord gateway, String method, GatewayRequest inbound) throws Exception {
        return invoke(gateway, method, null, JSON.createObjectNode(), inbound, gateway == null ? null : gateway.teamId());
    }

    private UpstreamResponse sendGoverned(String gatewayId, HttpRequest.Builder builder,
                                          String body, String method) throws Exception {
        return sendGoverned(gatewayId, builder, body, method, null);
    }

    private UpstreamResponse sendGoverned(String gatewayId, HttpRequest.Builder builder,
                                          String body, String method,
                                          java.util.Map<String, ?> retryEventAttributes) throws Exception {
        try {
            return send(builder, body, method, retryEventAttributes);
        } catch (Exception | Error failure) {
            if (governance != null) {
                try {
                    governance.recordCall(gatewayId, false);
                } catch (Exception governanceFailure) {
                    failure.addSuppressed(governanceFailure);
                }
            }
            throw failure;
        }
    }

    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method) throws Exception {
        return send(builder, body, method, null);
    }

    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method,
                                  Map<String, ?> retryEventAttributes) throws Exception {
        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeMcpMethod(method);
        TelemetryTracer.SpanScope span = tracer.startClientSpan("MCP " + metricMethod,
                Map.of("rpc.system", "mcp", "rpc.method", metricMethod, "http.request.method", "POST"));
        try {
            if (retryEventAttributes != null && !retryEventAttributes.isEmpty()) {
                span.addEvent("retry", retryEventAttributes);
            }
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(
                    body, StandardCharsets.UTF_8)).build();
            HttpResponse<byte[]> response;
            try {
                response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
            } catch (IOException failure) {
                if (BoundedHttpClient.isResponseLimitFailure(failure)) {
                    throw new McpServiceException(-32001,
                            "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
                }
                throw failure;
            }
            String responseBody = new String(response.body(), StandardCharsets.UTF_8);
            metrics.observeUpstreamMcp(method, response.statusCode(),
                    response.statusCode() >= 200 && response.statusCode() < 300 ? "success" : "upstream_error", started);
            span.setHttpStatus(response.statusCode(), true);
            return new UpstreamResponse(response.statusCode(), response.headers(), responseBody);
        } catch (Exception | Error failure) {
            span.addEvent("exception", Map.of("exception.type", failure.getClass().getName()));
            span.markError();
            metrics.observeUpstreamMcp(method, 0, "upstream_error", started);
            throw failure;
        } finally {
            span.close();
        }
    }

    private static JsonNode parseResponseEnvelope(UpstreamResponse response, String responseBody, String requestId)
            throws McpServiceException {
        String contentType = response.headers().firstValue("content-type").orElse("");
        String mediaType = mediaType(contentType);
        JsonNode envelope;
        try {
            if ("text/event-stream".equals(mediaType)) {
                envelope = finalSseResponse(responseBody, requestId);
            } else if ("application/json".equals(mediaType) || mediaType.isEmpty()) {
                envelope = JSON.readTree(responseBody);
            } else {
                throw new McpServiceException(-32603,
                        "Upstream returned unsupported Content-Type " + contentType);
            }
        } catch (McpServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new McpServiceException(-32603, "Upstream returned invalid MCP response");
        }
        if (envelope == null || !envelope.isObject() || !"2.0".equals(envelope.path("jsonrpc").asText())) {
            throw new McpServiceException(-32603, "Upstream returned invalid JSON-RPC envelope");
        }
        JsonNode id = envelope.get("id");
        if (id == null || !(id.isTextual() || id.isNumber()) || !requestId.equals(id.asText())) {
            throw new McpServiceException(-32603, "Upstream JSON-RPC response id mismatch");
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
                throw new McpServiceException(-32001,
                        "Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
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
                    if (event != null && event.isObject() && event.has("id")
                            && requestId.equals(event.path("id").asText())
                            && (event.has("result") || event.has("error"))) {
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

    private static String mediaType(String value) {
        int semicolon = value.indexOf(';');
        return (semicolon < 0 ? value : value.substring(0, semicolon)).trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> lowerSet(Iterable<String> values) {
        Set<String> result = new HashSet<>();
        for (String value : values) result.add(value.toLowerCase(Locale.ROOT));
        return result;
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

    private static void applyDiagnosticHeaders(HttpRequest.Builder builder, Map<String, String> headers,
                                               Set<String> removed) {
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

    private static void applyConnectivityHeaders(HttpRequest.Builder builder, Map<String, String> headers,
                                                 Set<String> removed) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) throw new IllegalArgumentException("Diagnostic header name is required");
            String lower = key.toLowerCase(Locale.ROOT);
            if (removed.contains(lower) || "host".equals(lower) || "content-length".equals(lower)
                    || "clever-workload-authorization".equals(lower)
                    || lower.startsWith("mcp-") || IdentityPropagationCodec.reservedHeader(lower)) continue;
            builder.setHeader(key, McpHeaderCodec.encodeHeaderValue(entry.getValue()));
        }
    }

    private static String normalizeConnectivityMethod(String method) {
        String normalized = method == null ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        if (!"GET".equals(normalized) && !"POST".equals(normalized)) {
            throw new IllegalArgumentException("Gateway connectivity test method must be GET or POST");
        }
        return normalized;
    }

    public record ProbeResult(JsonNode result, String sessionId) { }
    public record ConnectivityResult(int statusCode, String body, int latencyMs) { }
    private record InvocationResult(JsonNode result, String sessionId) { }
    private record UpstreamResponse(int statusCode, HttpHeaders headers, String body) { }
}
