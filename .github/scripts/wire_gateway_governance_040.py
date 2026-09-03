from pathlib import Path


def patch(path, replacements):
    p = Path(path)
    text = p.read_text()
    for old, new in replacements:
        if old not in text:
            raise SystemExit(f"expected source fragment not found in {path}: {old[:120]!r}")
        if text.count(old) != 1:
            raise SystemExit(f"source fragment is not unique in {path}: {old[:120]!r}")
        text = text.replace(old, new, 1)
    p.write_text(text)


upstream = "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java"
patch(upstream, [
    (
        "import icu.funkye.clever.config.CleverConfig;\n",
        "import icu.funkye.clever.config.CleverConfig;\n"
        "import icu.funkye.clever.governance.GatewayGovernanceService;\n"
        "import icu.funkye.clever.governance.GatewayGovernanceStore;\n"
    ),
    (
        "    private final IdentityPropagationSigner identitySigner;\n"
        "    private final PlatformRuntimeMetrics metrics;\n",
        "    private final IdentityPropagationSigner identitySigner;\n"
        "    private final GatewayGovernanceService governance;\n"
        "    private final PlatformRuntimeMetrics metrics;\n"
    ),
    (
        '''    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider,
                             PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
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
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }
''',
        '''    public McpUpstreamClient(CleverConfig config, GatewayOAuthTokenProvider oauthTokenProvider,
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
'''
    ),
    (
        "        this.identitySigner = java.util.Objects.requireNonNull(identitySigner, \"identitySigner\");\n"
        "        this.metrics = java.util.Objects.requireNonNull(metrics, \"metrics\");\n",
        "        this.identitySigner = java.util.Objects.requireNonNull(identitySigner, \"identitySigner\");\n"
        "        this.governance = null;\n"
        "        this.metrics = java.util.Objects.requireNonNull(metrics, \"metrics\");\n"
    ),
    (
        "        Set<String> removed = lowerSet(gateway.removeHeaders());\n",
        "        GatewayGovernanceService.HeaderRules governanceHeaders = governance == null ? null\n"
        "                : governance.headerRules(gateway.id(), gateway.removeHeaders());\n"
        "        Set<String> removed = governanceHeaders == null\n"
        "                ? lowerSet(gateway.removeHeaders()) : governanceHeaders.removedHeaders();\n"
    ),
    (
        '''                if (removed.contains(lower) || PROTECTED_HEADERS.contains(lower)
                        || IdentityPropagationCodec.reservedHeader(lower)) return;
                if (!(lower.startsWith("mcp-param-") || PASSTHROUGH_HEADERS.contains(lower))) return;
                if (tracer.enabled() && ("traceparent".equals(lower) || "tracestate".equals(lower))) return;
''',
        '''                if (removed.contains(lower)) return;
                if (governanceHeaders != null) {
                    if (!governance.allowCallerHeader(governanceHeaders, lower, tracer.enabled())) return;
                } else {
                    if (PROTECTED_HEADERS.contains(lower) || IdentityPropagationCodec.reservedHeader(lower)) return;
                    if (!(lower.startsWith("mcp-param-") || PASSTHROUGH_HEADERS.contains(lower))) return;
                    if (tracer.enabled() && ("traceparent".equals(lower) || "tracestate".equals(lower))) return;
                }
'''
    ),
    (
        '''        String outboundBody = JSON.writeValueAsString(body);
        UpstreamResponse response = send(builder, outboundBody, method);
''',
        '''        String outboundBody = JSON.writeValueAsString(body);
        GatewayGovernanceStore.CircuitPermit circuitPermit = governance == null
                ? GatewayGovernanceStore.CircuitPermit.closed() : governance.beforeCall(gateway.id());
        if (!circuitPermit.allowed()) {
            throw new McpServiceException(-32001, "Upstream Gateway circuit breaker is open");
        }
        UpstreamResponse response = sendGoverned(gateway.id(), builder, outboundBody, method);
'''
    ),
    (
        '''            response = send(builder, outboundBody, method, Map.of(
                    "retry.reason", "oauth_token_exchange_401",
                    "retry.attempt", 2));
''',
        '''            response = sendGoverned(gateway.id(), builder, outboundBody, method, Map.of(
                    "retry.reason", "oauth_token_exchange_401",
                    "retry.attempt", 2));
'''
    ),
    (
        "        JsonNode envelope = parseResponseEnvelope(response, response.body(), requestId);\n",
        "        if (governance != null) {\n"
        "            governance.recordCall(gateway.id(), !GatewayGovernanceService.circuitFailureStatus(response.statusCode()));\n"
        "        }\n\n"
        "        JsonNode envelope = parseResponseEnvelope(response, response.body(), requestId);\n"
    ),
    (
        '''    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method) throws Exception {
        return send(builder, body, method, null);
    }
''',
        '''    private UpstreamResponse sendGoverned(String gatewayId, HttpRequest.Builder builder,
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
'''
    ),
])

app = "core/src/main/java/icu/funkye/clever/CleverApplication.java"
patch(app, [
    (
        "import icu.funkye.clever.grpc.GrpcServiceStore;\n",
        "import icu.funkye.clever.grpc.GrpcServiceStore;\n"
        "import icu.funkye.clever.governance.GatewayGovernanceApi;\n"
        "import icu.funkye.clever.governance.GatewayGovernanceService;\n"
        "import icu.funkye.clever.governance.GatewayGovernanceStore;\n"
    ),
    (
        '''        GatewayOAuthTokenProvider gatewayOAuth = new GatewayOAuthTokenProvider(config, gatewayOAuthStore, oauthMetrics);
        McpUpstreamClient upstream = new McpUpstreamClient(config, gatewayOAuth, platformMetrics, telemetry);
''',
        '''        GatewayOAuthTokenProvider gatewayOAuth = new GatewayOAuthTokenProvider(config, gatewayOAuthStore, oauthMetrics);
        GatewayGovernanceStore gatewayGovernanceStore = stores.find(GatewayGovernanceStore.class).orElse(null);
        GatewayGovernanceService gatewayGovernance = gatewayGovernanceStore == null
                ? null : new GatewayGovernanceService(gatewayGovernanceStore);
        McpUpstreamClient upstream = new McpUpstreamClient(
                config, gatewayOAuth, platformMetrics, telemetry, gatewayGovernance);
'''
    ),
    (
        "        new PluginApi(auth, plugins).register(router);\n",
        "        new PluginApi(auth, plugins).register(router);\n"
        "        if (gatewayGovernanceStore != null) {\n"
        "            new GatewayGovernanceApi(auth, store, gatewayGovernanceStore, audit).register(router);\n"
        "        }\n"
    ),
])
