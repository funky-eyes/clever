package icu.funkye.clever.localcatalog;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Executes locally-authored ContextForge-style REST tools without coupling MCP dispatch to JDBC. */
public final class LocalToolExecutor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LocalToolExecutor.class);
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    static final AtomicLong LAST_TRANSPORT_FAILURE_LOG_NANOS = new AtomicLong();
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Set<String> PROTECTED_HEADERS = Set.of(
            "host",
            "content-length",
            "connection",
            "transfer-encoding",
            "upgrade",
            "authorization",
            "proxy-authorization",
            "cookie",
            "accept-encoding");
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^{}]+)}");

    private final ApacheAsyncHttpTransport client;
    private final Duration defaultTimeout;
    private final int maxRequestBytes;
    private final int maxResponseBytes;
    private final UpstreamTargetPolicy targetPolicy;
    private final LocalToolOAuthTokenProvider oauthTokens;
    private final PlatformRuntimeMetrics metrics;
    private final JqFilterSandbox jqFilters;
    private final BoundedJsonSchemaValidator inputValidator = new BoundedJsonSchemaValidator();
    private final JsonSchemaOutputValidator outputValidator = new JsonSchemaOutputValidator();

    public LocalToolExecutor(CleverConfig config) {
        this(config, PlatformRuntimeMetrics.disabled());
    }

    public LocalToolExecutor(CleverConfig config, PlatformRuntimeMetrics metrics) {
        this(config, metrics, null);
    }

    public LocalToolExecutor(CleverConfig config, PlatformRuntimeMetrics metrics, ApacheHttpRuntime runtime) {
        this(
                newHttpClient(config),
                config.upstreamRequestTimeout(),
                config.maxRequestBytes(),
                config.upstreamMaxResponseBytes(),
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks()),
                new LocalToolOAuthTokenProvider(config, metrics),
                metrics,
                new JqFilterSandbox(JqFilterSettings.fromSystem(), config.upstreamMaxResponseBytes()),
                runtime);
    }

    LocalToolExecutor(
            HttpClient client, Duration defaultTimeout, int maxResponseBytes, UpstreamTargetPolicy targetPolicy) {
        this(
                client,
                defaultTimeout,
                maxResponseBytes,
                maxResponseBytes,
                targetPolicy,
                null,
                PlatformRuntimeMetrics.disabled());
    }

    LocalToolExecutor(
            HttpClient client,
            Duration defaultTimeout,
            int maxRequestBytes,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy) {
        this(
                client,
                defaultTimeout,
                maxRequestBytes,
                maxResponseBytes,
                targetPolicy,
                null,
                PlatformRuntimeMetrics.disabled());
    }

    LocalToolExecutor(
            HttpClient client,
            Duration defaultTimeout,
            int maxRequestBytes,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            LocalToolOAuthTokenProvider oauthTokens) {
        this(
                client,
                defaultTimeout,
                maxRequestBytes,
                maxResponseBytes,
                targetPolicy,
                oauthTokens,
                PlatformRuntimeMetrics.disabled());
    }

    LocalToolExecutor(
            HttpClient client,
            Duration defaultTimeout,
            int maxRequestBytes,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            LocalToolOAuthTokenProvider oauthTokens,
            PlatformRuntimeMetrics metrics) {
        this(
                client,
                defaultTimeout,
                maxRequestBytes,
                maxResponseBytes,
                targetPolicy,
                oauthTokens,
                metrics,
                new JqFilterSandbox(JqFilterSettings.fromSystem(), maxResponseBytes));
    }

    LocalToolExecutor(
            HttpClient client,
            Duration defaultTimeout,
            int maxRequestBytes,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            LocalToolOAuthTokenProvider oauthTokens,
            PlatformRuntimeMetrics metrics,
            JqFilterSandbox jqFilters) {
        this(
                client,
                defaultTimeout,
                maxRequestBytes,
                maxResponseBytes,
                targetPolicy,
                oauthTokens,
                metrics,
                jqFilters,
                null);
    }

    private LocalToolExecutor(
            HttpClient client,
            Duration defaultTimeout,
            int maxRequestBytes,
            int maxResponseBytes,
            UpstreamTargetPolicy targetPolicy,
            LocalToolOAuthTokenProvider oauthTokens,
            PlatformRuntimeMetrics metrics,
            JqFilterSandbox jqFilters,
            ApacheHttpRuntime runtime) {
        java.util.Objects.requireNonNull(client, "client");
        this.defaultTimeout = java.util.Objects.requireNonNull(defaultTimeout, "defaultTimeout");
        if (maxRequestBytes <= 0) throw new IllegalArgumentException("maxRequestBytes must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("maxResponseBytes must be positive");
        var connectTimeout = client.connectTimeout().orElse(defaultTimeout);
        var proxy = client.proxy().orElseGet(java.net.ProxySelector::getDefault);
        var h2c = ApacheAsyncHttpTransport.configuredH2cHosts();
        this.client = runtime == null
                ? new ApacheAsyncHttpTransport(connectTimeout, client.sslContext(), proxy, h2c)
                : new ApacheAsyncHttpTransport(runtime, connectTimeout, client.sslContext(), proxy, h2c);
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.oauthTokens = oauthTokens;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.jqFilters = java.util.Objects.requireNonNull(jqFilters, "jqFilters");
    }

    @Override
    public void close() {
        try {
            jqFilters.close();
        } finally {
            client.close();
        }
    }

    private static HttpClient newHttpClient(CleverConfig config) {
        return HttpClient.newBuilder()
                .connectTimeout(config.upstreamConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_2)
                .build();
    }

    public JsonNode execute(LocalToolRecord tool, JsonNode arguments) throws Exception {
        return execute(tool, arguments, null);
    }

    public JsonNode execute(
            LocalToolRecord tool, JsonNode arguments, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (!tool.enabled()) throw new McpServiceException(-32601, "Tool is disabled");
        rejectUnsupportedPluginChains(tool);
        ObjectNode args = arguments != null && arguments.isObject()
                ? ((ObjectNode) arguments).deepCopy()
                : JSON.createObjectNode();
        BoundedJsonSchemaValidator.Validation inputValidation = inputValidator.validate(tool.inputSchema(), args);
        if (!inputValidation.valid()) {
            throw new McpServiceException(
                    -32602, "Tool arguments do not satisfy inputSchema: " + inputValidation.summary());
        }
        TargetPlan plan = target(tool, args);
        URI target = targetPolicy.validate(plan.uri().toString());
        requireAllowlisted(tool.allowlist(), target);
        String method = normalizeMethod(tool.requestType());
        ObjectNode remaining = plan.remainingArguments();
        target = applyQueryMapping(target, args, remaining, tool.queryMapping());
        if (isNoBodyMethod(method) && isEmptyObject(tool.queryMapping())) {
            target = withQuery(target, remaining);
            remaining.removeAll();
        }
        target = applyQueryAuth(target, tool.authType(), tool.authConfig());

        Duration timeout = defaultTimeout;
        if (tool.timeoutMs() != null) {
            if (tool.timeoutMs() <= 0) throw new McpServiceException(-32602, "Tool timeout must be positive");
            timeout = Duration.ofMillis(Math.min(defaultTimeout.toMillis(), tool.timeoutMs()));
        }

        ObjectNode requestRemaining = remaining.deepCopy();
        ApacheAsyncHttpTransport.Response response = sendObserved(
                method,
                buildRequest(tool, args, requestRemaining, target, method, timeout, beforeDispatch),
                timeout,
                beforeDispatch);
        if (response.statusCode() == 401 && invalidateOAuthClientCredentials(tool.authType(), tool.authConfig())) {
            metrics.restToolOauth401Retry();
            response = sendObserved(
                    method,
                    buildRequest(tool, args, requestRemaining, target, method, timeout, beforeDispatch),
                    timeout,
                    beforeDispatch);
            if (response.statusCode() == 401) metrics.restToolOauth401RetryFailed();
        }
        long contentLength = parseContentLength(
                response.headers().firstValue("content-length").orElse(null));
        if (contentLength > maxResponseBytes) {
            throw new McpServiceException(-32001, "Local Tool response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
        }
        String body;
        // The outbound client caps the wire bytes and covers the entire body, not
        // only the response headers. Also bound the decompressed representation.
        try (InputStream raw = new ByteArrayInputStream(response.body());
                InputStream stream = decodeResponse(
                        raw, response.headers().firstValue("content-encoding").orElse(null))) {
            body = readBounded(stream, maxResponseBytes);
        }
        String mediaType =
                response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        JsonNode parsed = parseBody(body, mediaType);
        JsonNode selected;
        try {
            selected = jqFilters.apply(parsed, tool.jsonPathFilter());
        } catch (JqFilterSandbox.BusyException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:290", e);
            throw new McpServiceException(-32001, "Local Tool response filter capacity is exhausted");
        } catch (JqFilterSandbox.TimeoutException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:294", e);
            throw new McpServiceException(-32001, "Local Tool response filter timed out");
        } catch (JqFilterSandbox.OutputLimitException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:298", e);
            throw new McpServiceException(-32001, "Local Tool response filter output exceeds its configured limit");
        } catch (JqFilterSandbox.JqExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:302", e);
            throw new McpServiceException(-32603, "Local Tool response filter failed");
        }

        boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
        JsonSchemaOutputValidator.Result validation = success
                ? outputValidator.validate(tool.outputSchema(), selected)
                : JsonSchemaOutputValidator.Result.success();
        if (success && !validation.valid()) {
            metrics.restToolOutputSchemaFailed();
            return outputSchemaError(
                    response.statusCode(),
                    response.headers().firstValue("content-type").orElse(null),
                    validation);
        }

        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        ArrayNode content = result.putArray("content");
        ObjectNode text = content.addObject();
        text.put("type", "text");
        text.put("text", renderText(selected, body));
        if (selected != null
                && !selected.isMissingNode()
                && (!selected.isNull()
                        || (tool.outputSchema() != null && !tool.outputSchema().isNull()))) {
            result.set("structuredContent", selected.deepCopy());
        }
        result.put("isError", !success);
        ObjectNode meta = result.putObject("_meta");
        meta.put("httpStatus", response.statusCode());
        response.headers().firstValue("content-type").ifPresent(value -> meta.put("contentType", value));
        if (success && tool.outputSchema() != null && !tool.outputSchema().isNull())
            meta.put("outputSchemaValid", true);
        return result;
    }

    private static ObjectNode outputSchemaError(
            int httpStatus, String contentType, JsonSchemaOutputValidator.Result validation) {
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode text = result.putArray("content").addObject();
        text.put("type", "text");
        text.put("text", "Tool output failed outputSchema validation: " + validation.summary());
        result.put("isError", true);
        ObjectNode meta = result.putObject("_meta");
        meta.put("httpStatus", httpStatus);
        if (contentType != null && !contentType.isBlank()) meta.put("contentType", contentType);
        meta.put("outputSchemaValid", false);
        return result;
    }

    private ApacheAsyncHttpTransport.Response sendObserved(
            String method,
            OutboundRequest outbound,
            Duration timeout,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        var authorizationFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var authorizationNanos = new java.util.concurrent.atomic.AtomicLong();
        long started = metrics.startTimer();
        try {
            // Enforce a cancellable, bounded deadline through the entire response body.
            ApacheAsyncHttpTransport.Response response = client.send(
                    outbound.request(),
                    outbound.body(),
                    timeout,
                    maxResponseBytes,
                    () -> {
                        long checkStarted = metrics.startTimer();
                        try {
                            if (beforeDispatch != null) beforeDispatch.check();
                        } catch (Exception | Error failure) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:369",
                                    failure);
                            authorizationFailure.set(failure);
                            throw failure;
                        } finally {
                            if (checkStarted != 0) authorizationNanos.addAndGet(System.nanoTime() - checkStarted);
                        }
                    },
                    () -> {});
            metrics.observeRestTool(
                    method,
                    response.statusCode(),
                    PlatformRuntimeMetrics.outcomeForHttpStatus(response.statusCode()),
                    started);
            return response;
        } catch (IOException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:384", failure);
            if (authorizationFailure.get() == failure) throw failure;
            metrics.observeRestTool(method, 0, "internal_error", started);
            logTransportFailure(failure);
            if (ApacheAsyncHttpTransport.isResponseLimitFailure(failure)) {
                throw new McpServiceException(-32001, "Local Tool response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
            }
            throw failure;
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:394", failure);
            if (authorizationFailure.get() == failure) throw failure;
            metrics.observeRestTool(method, 0, "internal_error", started);
            throw failure;
        } finally {
            if (authorizationFailure.get() == null) {
                metrics.observeUpstreamRoundTrip(
                        PlatformRuntimeMetrics.UpstreamKind.REST, started, authorizationNanos.get());
            }
        }
    }

    static void logTransportFailure(Throwable failure) {
        long now = System.nanoTime();
        long previous = LAST_TRANSPORT_FAILURE_LOG_NANOS.get();
        if (previous != 0 && now - previous < FAILURE_LOG_INTERVAL_NANOS) return;
        if (!LAST_TRANSPORT_FAILURE_LOG_NANOS.compareAndSet(previous, now == 0 ? 1 : now)) return;
        String kind = failure instanceof HttpTimeoutException || failure instanceof SocketTimeoutException
                ? "timeout"
                : failure instanceof ConnectException ? "connect" : failure instanceof IOException ? "io" : "other";
        LOG.warn(
                "MCP request failed: component=local_tool_transport, exceptionType={}, causeType={}",
                kind,
                transportCauseCategory(failure));
    }

    // Only publish fixed categories; messages and exception class names can contain secrets.
    static String transportCauseCategory(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof EOFException) return "eof";
            if (cause instanceof ClosedChannelException) return "closed_channel";
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) return "timeout";
            if (cause instanceof ConnectException) return "connect";
            if (cause instanceof SocketException) return "socket";
        }
        return "other";
    }

    private record OutboundRequest(HttpRequest request, byte[] body) {}

    private OutboundRequest buildRequest(
            LocalToolRecord tool,
            ObjectNode arguments,
            ObjectNode originalRemaining,
            URI target,
            String method,
            Duration timeout,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        ObjectNode remaining = originalRemaining.deepCopy();
        HttpRequest.Builder request =
                HttpRequest.newBuilder(target).timeout(timeout).version(HttpClient.Version.HTTP_2);
        applyHeaders(request, tool.headers());
        applyHeaderMapping(request, arguments, remaining, tool.headerMapping());
        applyCookieMapping(request, arguments, remaining, tool.cookieMapping());
        applyAuth(request, tool.authType(), tool.authConfig(), 0, beforeDispatch);
        request.setHeader("Accept-Encoding", "gzip, deflate");
        byte[] body = null;
        if (!isNoBodyMethod(method)) {
            BodyPayload payload = buildBody(tool, arguments, remaining);
            if (payload.bytes().length > maxRequestBytes) {
                throw new McpServiceException(-32602, "Local Tool request exceeds CLEVER_MAX_REQUEST_BYTES");
            }
            if (payload.contentType() != null && !payload.contentType().isBlank()) {
                request.setHeader("content-type", payload.contentType());
            }
            if (payload.bytes().length != 0) body = payload.bytes();
        }
        return new OutboundRequest(
                request.method(method, HttpRequest.BodyPublishers.noBody()).build(), body);
    }

    private boolean invalidateOAuthClientCredentials(String rawType, JsonNode config) {
        if (oauthTokens == null) return false;
        String type = rawType == null ? "open" : rawType.trim().toLowerCase(Locale.ROOT);
        if ("oauth_client_credentials".equals(type) || "client_credentials".equals(type)) {
            oauthTokens.invalidate(config);
            return true;
        }
        if (!"composite".equals(type) || config == null || !config.isObject()) return false;
        JsonNode schemes = config.get("schemes");
        if (schemes == null || !schemes.isArray()) return false;
        boolean invalidated = false;
        for (JsonNode scheme : schemes) {
            String childType = firstText(scheme, "auth_type", "type");
            if (childType == null) continue;
            String normalized = childType.trim().toLowerCase(Locale.ROOT);
            if (!("oauth_client_credentials".equals(normalized) || "client_credentials".equals(normalized))) continue;
            JsonNode childConfig = scheme.get("auth_config");
            if (childConfig == null) childConfig = scheme.get("config");
            oauthTokens.invalidate(childConfig);
            invalidated = true;
        }
        return invalidated;
    }

    private static void applyHeaders(HttpRequest.Builder request, JsonNode headers) throws McpServiceException {
        if (headers == null || headers.isNull()) return;
        if (!headers.isObject()) throw new McpServiceException(-32602, "Tool headers must be an object");
        Set<String> seen = new HashSet<>();
        headers.properties().iterator().forEachRemaining(entry -> {
            String name = entry.getKey();
            String lower = name.toLowerCase(Locale.ROOT);
            if (PROTECTED_HEADERS.contains(lower) || !seen.add(lower)) return;
            JsonNode value = entry.getValue();
            if (value != null && value.isValueNode()) request.header(name, value.asText());
        });
    }

    private static void applyHeaderMapping(
            HttpRequest.Builder request, ObjectNode arguments, ObjectNode remaining, JsonNode mapping)
            throws McpServiceException {
        if (mapping == null || mapping.isNull() || mapping.isEmpty()) return;
        if (!mapping.isObject()) throw new McpServiceException(-32602, "header_mapping must be an object");
        var fields = mapping.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            MappingSpec spec = mappingSpec(entry.getValue(), "simple", false, "header_mapping");
            if (!"simple".equals(spec.style()))
                throw new McpServiceException(-32602, "header_mapping only supports style=simple");
            JsonNode value = arguments.get(entry.getKey());
            if (value == null || value.isNull()) continue;
            String header = headerName(spec.name());
            if (PROTECTED_HEADERS.contains(header.toLowerCase(Locale.ROOT))) {
                throw new McpServiceException(-32602, "header_mapping targets a protected header: " + header);
            }
            String serialized = simpleValue(value, spec.explode());
            rejectHeaderInjection(serialized, "header_mapping argument " + entry.getKey());
            request.header(header, serialized);
            remaining.remove(entry.getKey());
        }
    }

    private static void applyCookieMapping(
            HttpRequest.Builder request, ObjectNode arguments, ObjectNode remaining, JsonNode mapping)
            throws McpServiceException {
        if (mapping == null || mapping.isNull() || mapping.isEmpty()) return;
        if (!mapping.isObject()) throw new McpServiceException(-32602, "cookie_mapping must be an object");
        StringBuilder cookies = new StringBuilder();
        var fields = mapping.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            MappingSpec spec = mappingSpec(entry.getValue(), "form", true, "cookie_mapping");
            if (!"form".equals(spec.style()))
                throw new McpServiceException(-32602, "cookie_mapping only supports style=form");
            JsonNode value = arguments.get(entry.getKey());
            if (value == null || value.isNull()) continue;
            appendCookie(cookies, spec, value);
            remaining.remove(entry.getKey());
        }
        if (!cookies.isEmpty()) request.header("Cookie", cookies.toString());
    }

    private void applyAuth(
            HttpRequest.Builder request,
            String rawType,
            JsonNode config,
            int depth,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (depth > 1) throw new McpServiceException(-32603, "Nested composite Tool authentication is not supported");
        String type = rawType == null ? "open" : rawType.trim().toLowerCase(Locale.ROOT);
        if (type.isBlank() || "open".equals(type) || "none".equals(type)) return;
        if (config == null || !config.isObject())
            throw new McpServiceException(-32603, "Tool authentication is not configured");
        switch (type) {
            case "bearer" -> {
                String token = firstText(config, "token", "access_token", "value");
                if (token == null) throw new McpServiceException(-32603, "Bearer token is not configured");
                request.header("Authorization", "Bearer " + token);
            }
            case "basic" -> {
                String username = firstText(config, "username", "user");
                String password = firstText(config, "password", "pass");
                if (username == null || password == null)
                    throw new McpServiceException(-32603, "Basic credentials are incomplete");
                String value = Base64.getEncoder()
                        .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
                request.header("Authorization", "Basic " + value);
            }
            case "api_key", "apikey" -> {
                String location = firstText(config, "in", "location");
                if ("query".equalsIgnoreCase(location)) return;
                String value = firstText(config, "value", "key", "token");
                String name = firstText(config, "header", "name");
                if (name == null || value == null)
                    throw new McpServiceException(-32603, "API key authentication is incomplete");
                if ("cookie".equalsIgnoreCase(location)) {
                    request.header("Cookie", cookieName(name) + "=" + cookieValue(value));
                } else {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (PROTECTED_HEADERS.contains(lower))
                        throw new McpServiceException(-32603, "API key header is protected");
                    request.header(name, value);
                }
            }
            case "oauth_client_credentials", "client_credentials" -> {
                if (oauthTokens == null)
                    throw new McpServiceException(-32603, "OAuth client_credentials runtime is not configured");
                request.header("Authorization", "Bearer " + oauthTokens.accessToken(config, beforeDispatch));
            }
            case "composite" -> {
                JsonNode schemes = config.get("schemes");
                if (schemes == null || !schemes.isArray() || schemes.isEmpty() || schemes.size() > 8) {
                    throw new McpServiceException(-32603, "Composite Tool authentication requires 1..8 schemes");
                }
                int authorizationHeaders = 0;
                for (JsonNode scheme : schemes) {
                    if (!scheme.isObject())
                        throw new McpServiceException(-32603, "Composite Tool authentication entry is invalid");
                    String childType = firstText(scheme, "auth_type", "type");
                    if (childType == null)
                        throw new McpServiceException(-32603, "Composite Tool authentication entry has no auth_type");
                    String normalized = childType.trim().toLowerCase(Locale.ROOT);
                    if ("bearer".equals(normalized)
                            || "basic".equals(normalized)
                            || "oauth_client_credentials".equals(normalized)
                            || "client_credentials".equals(normalized)) {
                        authorizationHeaders++;
                    }
                    if ("composite".equals(normalized)) {
                        throw new McpServiceException(-32603, "Nested composite Tool authentication is not supported");
                    }
                }
                if (authorizationHeaders > 1) {
                    throw new McpServiceException(
                            -32603, "Composite Tool authentication cannot set multiple Authorization schemes");
                }
                for (JsonNode scheme : schemes) {
                    String childType = firstText(scheme, "auth_type", "type");
                    JsonNode childConfig = scheme.get("auth_config");
                    if (childConfig == null) childConfig = scheme.get("config");
                    applyAuth(request, childType, childConfig, depth + 1, beforeDispatch);
                }
            }
            default -> throw new McpServiceException(-32603, "Unsupported local Tool auth_type: " + rawType);
        }
    }

    private static URI applyQueryAuth(URI target, String rawType, JsonNode config) throws McpServiceException {
        return applyQueryAuth(target, rawType, config, 0);
    }

    private static URI applyQueryAuth(URI target, String rawType, JsonNode config, int depth)
            throws McpServiceException {
        if (depth > 1) throw new McpServiceException(-32603, "Nested composite Tool authentication is not supported");
        String type = rawType == null ? "open" : rawType.trim().toLowerCase(Locale.ROOT);
        if ("composite".equals(type)) {
            if (config == null || !config.isObject())
                throw new McpServiceException(-32603, "Tool authentication is not configured");
            JsonNode schemes = config.get("schemes");
            if (schemes == null || !schemes.isArray() || schemes.isEmpty() || schemes.size() > 8) {
                throw new McpServiceException(-32603, "Composite Tool authentication requires 1..8 schemes");
            }
            URI result = target;
            for (JsonNode scheme : schemes) {
                if (!scheme.isObject())
                    throw new McpServiceException(-32603, "Composite Tool authentication entry is invalid");
                String childType = firstText(scheme, "auth_type", "type");
                if (childType == null)
                    throw new McpServiceException(-32603, "Composite Tool authentication entry has no auth_type");
                if ("composite".equalsIgnoreCase(childType)) {
                    throw new McpServiceException(-32603, "Nested composite Tool authentication is not supported");
                }
                JsonNode childConfig = scheme.get("auth_config");
                if (childConfig == null) childConfig = scheme.get("config");
                result = applyQueryAuth(result, childType, childConfig, depth + 1);
            }
            return result;
        }
        if (!("api_key".equals(type) || "apikey".equals(type)) || config == null || !config.isObject()) return target;
        String location = firstText(config, "in", "location");
        if (!"query".equalsIgnoreCase(location)) return target;
        String name = firstText(config, "name", "parameter");
        String value = firstText(config, "value", "key", "token");
        if (name == null || value == null)
            throw new McpServiceException(-32603, "API key query authentication is incomplete");
        StringBuilder query = new StringBuilder();
        appendQuery(query, name, JSON.getNodeFactory().textNode(value));
        return appendRawQuery(target, query);
    }

    private static URI applyQueryMapping(URI base, ObjectNode arguments, ObjectNode remaining, JsonNode mapping)
            throws McpServiceException {
        if (mapping == null || mapping.isNull() || mapping.isEmpty()) return base;
        if (!mapping.isObject()) throw new McpServiceException(-32602, "query_mapping must be an object");
        StringBuilder query = new StringBuilder();
        var fields = mapping.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            JsonNode value = arguments.get(entry.getKey());
            if (value == null || value.isNull()) continue;
            if (entry.getValue().isTextual()) {
                if (entry.getValue().textValue().isBlank()) {
                    throw new McpServiceException(-32602, "query_mapping values must be non-empty strings");
                }
                appendQuery(query, entry.getValue().textValue(), value); // preserve pre-OpenAPI encoding semantics
            } else {
                MappingSpec spec = mappingSpec(entry.getValue(), "form", true, "query_mapping");
                if (!Set.of("form", "spaceDelimited", "pipeDelimited", "deepObject")
                        .contains(spec.style())) {
                    throw new McpServiceException(-32602, "Unsupported query_mapping style: " + spec.style());
                }
                appendOpenApiQuery(query, spec, value);
            }
            remaining.remove(entry.getKey());
        }
        return appendRawQuery(base, query);
    }

    private static URI withQuery(URI base, ObjectNode arguments) throws McpServiceException {
        StringBuilder query = new StringBuilder();
        arguments
                .properties()
                .iterator()
                .forEachRemaining(entry -> appendQuery(query, entry.getKey(), entry.getValue()));
        return appendRawQuery(base, query);
    }

    private static URI appendRawQuery(URI base, StringBuilder query) throws McpServiceException {
        if (query.isEmpty()) return base;
        try {
            String raw = base.toASCIIString();
            int fragment = raw.indexOf('#');
            if (fragment >= 0) raw = raw.substring(0, fragment);
            return URI.create(raw + (base.getRawQuery() == null ? "?" : "&") + query);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:725", e);
            throw new McpServiceException(-32602, "Tool arguments cannot be encoded as query parameters");
        }
    }

    private static void appendQuery(StringBuilder query, String name, JsonNode value) {
        if (value == null || value.isNull()) return;
        if (value.isArray()) {
            for (JsonNode child : value) appendQuery(query, name, child);
            return;
        }
        String text = value.isValueNode() ? value.asText() : value.toString();
        if (!query.isEmpty()) query.append('&');
        query.append(URLEncoder.encode(name, StandardCharsets.UTF_8));
        query.append('=');
        query.append(URLEncoder.encode(text, StandardCharsets.UTF_8));
    }

    private static void appendOpenApiQuery(StringBuilder query, MappingSpec spec, JsonNode value) {
        switch (spec.style()) {
            case "form" -> {
                if (value.isArray()) {
                    if (spec.explode()) {
                        for (JsonNode child : value)
                            appendQueryPair(query, spec.name(), wireScalar(child), spec.allowReserved());
                    } else {
                        appendQueryPair(query, spec.name(), joinArray(value, ","), spec.allowReserved());
                    }
                } else if (value.isObject()) {
                    if (spec.explode()) {
                        value.properties()
                                .iterator()
                                .forEachRemaining(entry -> appendQueryPair(
                                        query, entry.getKey(), wireScalar(entry.getValue()), spec.allowReserved()));
                    } else {
                        appendQueryPair(query, spec.name(), joinObject(value, ",", false), spec.allowReserved());
                    }
                } else {
                    appendQueryPair(query, spec.name(), wireScalar(value), spec.allowReserved());
                }
            }
            case "spaceDelimited" ->
                appendQueryPair(
                        query,
                        spec.name(),
                        value.isArray() ? joinArray(value, " ") : wireScalar(value),
                        spec.allowReserved());
            case "pipeDelimited" ->
                appendQueryPair(
                        query,
                        spec.name(),
                        value.isArray() ? joinArray(value, "|") : wireScalar(value),
                        spec.allowReserved());
            case "deepObject" -> {
                if (value.isObject()) {
                    value.properties()
                            .iterator()
                            .forEachRemaining(entry -> appendQueryPair(
                                    query,
                                    spec.name() + "[" + entry.getKey() + "]",
                                    wireScalar(entry.getValue()),
                                    spec.allowReserved()));
                } else {
                    appendQueryPair(query, spec.name(), wireScalar(value), spec.allowReserved());
                }
            }
            default -> appendQueryPair(query, spec.name(), wireScalar(value), spec.allowReserved());
        }
    }

    private static void appendQueryPair(StringBuilder query, String name, String value, boolean allowReserved) {
        if (!query.isEmpty()) query.append('&');
        query.append(URLEncoder.encode(name, StandardCharsets.UTF_8));
        query.append('=');
        query.append(queryValue(value, allowReserved));
    }

    private static String queryValue(String value, boolean allowReserved) {
        String encoded = URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
        if (!allowReserved) return encoded;
        // Keep structural query delimiters encoded (&, =, #) even with allowReserved=true to prevent argument
        // injection.
        return encoded.replace("%3A", ":")
                .replace("%2F", "/")
                .replace("%3F", "?")
                .replace("%40", "@")
                .replace("%21", "!")
                .replace("%24", "$")
                .replace("%27", "'")
                .replace("%28", "(")
                .replace("%29", ")")
                .replace("%2A", "*")
                .replace("%2B", "+")
                .replace("%2C", ",")
                .replace("%3B", ";");
    }

    private static String joinArray(JsonNode value, String delimiter) {
        StringBuilder result = new StringBuilder();
        for (JsonNode child : value) {
            if (!result.isEmpty()) result.append(delimiter);
            result.append(wireScalar(child));
        }
        return result.toString();
    }

    private static String joinObject(JsonNode value, String delimiter, boolean equals) {
        StringBuilder result = new StringBuilder();
        var fields = value.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!result.isEmpty()) result.append(delimiter);
            result.append(entry.getKey());
            result.append(equals ? '=' : delimiter);
            result.append(wireScalar(entry.getValue()));
        }
        return result.toString();
    }

    private static String simpleValue(JsonNode value, boolean explode) {
        if (value == null || value.isNull()) return "";
        if (value.isArray()) return joinArray(value, ",");
        if (value.isObject()) return joinObject(value, ",", explode);
        return wireScalar(value);
    }

    private static String wireScalar(JsonNode value) {
        if (value == null || value.isNull()) return "";
        return value.isValueNode() ? value.asText() : value.toString();
    }

    private static MappingSpec mappingSpec(JsonNode raw, String defaultStyle, boolean defaultExplode, String field)
            throws McpServiceException {
        if (raw != null && raw.isTextual() && !raw.textValue().isBlank()) {
            return new MappingSpec(raw.textValue(), defaultStyle, defaultExplode, false);
        }
        if (raw == null || !raw.isObject()) {
            throw new McpServiceException(-32602, field + " values must be a non-empty string or mapping object");
        }
        String name = firstText(raw, "name", "parameter", "header");
        if (name == null) throw new McpServiceException(-32602, field + " mapping object requires name");
        String style = firstText(raw, "style");
        if (style == null) style = defaultStyle;
        boolean explode = raw.has("explode") ? raw.path("explode").asBoolean(defaultExplode) : defaultExplode;
        boolean allowReserved =
                raw.path("allow_reserved").asBoolean(raw.path("allowReserved").asBoolean(false));
        return new MappingSpec(name, style, explode, allowReserved);
    }

    private static void appendCookie(StringBuilder cookies, MappingSpec spec, JsonNode value)
            throws McpServiceException {
        String name = cookieName(spec.name());
        if (value.isArray()) {
            if (spec.explode()) {
                for (JsonNode child : value) appendCookiePair(cookies, name, wireScalar(child));
            } else {
                appendCookiePair(cookies, name, joinArray(value, ","));
            }
        } else if (value.isObject()) {
            if (spec.explode()) {
                var fields = value.properties().iterator();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    appendCookiePair(cookies, cookieName(entry.getKey()), wireScalar(entry.getValue()));
                }
            } else {
                appendCookiePair(cookies, name, joinObject(value, ",", false));
            }
        } else {
            appendCookiePair(cookies, name, wireScalar(value));
        }
    }

    private static void appendCookiePair(StringBuilder cookies, String name, String value) {
        if (!cookies.isEmpty()) cookies.append("; ");
        cookies.append(name).append('=').append(cookieValue(value));
    }

    private static String cookieName(String value) throws McpServiceException {
        try {
            return cookieNameUnchecked(value);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:909", e);
            throw new McpServiceException(-32602, "Invalid cookie parameter name");
        }
    }

    private static String cookieNameUnchecked(String value) {
        if (value == null
                || value.isBlank()
                || value.chars().anyMatch(c -> c <= 0x20 || c >= 0x7f || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0)) {
            throw new IllegalArgumentException("invalid cookie name");
        }
        return value;
    }

    private static String headerName(String value) throws McpServiceException {
        if (value == null
                || value.isBlank()
                || value.chars().anyMatch(c -> c <= 0x20 || c >= 0x7f || "()<>@,;:\"/[]?={}".indexOf(c) >= 0)) {
            throw new McpServiceException(-32602, "Invalid header parameter name");
        }
        return value;
    }

    private static void rejectHeaderInjection(String value, String field) throws McpServiceException {
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new McpServiceException(-32602, field + " contains invalid header characters");
        }
    }

    private static TargetPlan target(LocalToolRecord tool, ObjectNode arguments) throws McpServiceException {
        ObjectNode remaining = arguments.deepCopy();
        String candidate;
        if (tool.pathTemplate() != null && !tool.pathTemplate().isBlank()) {
            String base = tool.baseUrl();
            if (base == null || base.isBlank()) base = origin(tool.url());
            candidate = stripTrailingSlash(base) + tool.pathTemplate();
        } else {
            candidate = tool.url();
        }
        Matcher matcher = PATH_PARAMETER.matcher(candidate);
        StringBuffer rendered = new StringBuffer();
        while (matcher.find()) {
            String key = matcher.group(1);
            JsonNode value = arguments.get(key);
            if (value == null || value.isNull())
                throw new McpServiceException(-32602, "Missing path parameter: " + key);
            JsonNode propertySchema = tool.inputSchema() == null
                    ? null
                    : tool.inputSchema().path("properties").get(key);
            String style = propertySchema == null ? null : firstText(propertySchema, "x-clever-openapi-style");
            if (style == null) style = "simple";
            boolean explode = propertySchema != null
                    && propertySchema.path("x-clever-openapi-explode").asBoolean(false);
            String replacement = pathParameter(key, value, style, explode);
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(replacement));
            remaining.remove(key);
        }
        matcher.appendTail(rendered);
        try {
            URI uri = URI.create(rendered.toString());
            if (uri.getHost() == null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new McpServiceException(-32602, "Tool URL must be absolute http/https");
            }
            return new TargetPlan(uri, remaining);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:976", e);
            throw new McpServiceException(-32602, "Tool URL/path_template is invalid");
        }
    }

    private static String origin(String rawUrl) throws McpServiceException {
        String sanitized = rawUrl.replaceAll("\\{[^}]+}", "x");
        try {
            URI uri = URI.create(sanitized);
            if (uri.getHost() == null) throw new IllegalArgumentException();
            int port = uri.getPort();
            return uri.getScheme() + "://" + uri.getHost() + (port < 0 ? "" : ":" + port);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:990", e);
            throw new McpServiceException(-32602, "Cannot derive base_url from Tool url");
        }
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String pathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String pathParameter(String name, JsonNode value, String style, boolean explode)
            throws McpServiceException {
        String encodedName = pathSegment(name);
        if (value == null || value.isNull()) return "";
        if (!Set.of("simple", "label", "matrix").contains(style)) {
            throw new McpServiceException(-32602, "Unsupported OpenAPI path parameter style: " + style);
        }
        if (value.isArray()) {
            java.util.List<String> items = new java.util.ArrayList<>();
            for (JsonNode child : value) items.add(pathSegment(wireScalar(child)));
            return switch (style) {
                case "label" -> "." + String.join(explode ? "." : ",", items);
                case "matrix" ->
                    explode
                            ? items.stream()
                                    .map(item -> ";" + encodedName + "=" + item)
                                    .collect(java.util.stream.Collectors.joining())
                            : ";" + encodedName + "=" + String.join(",", items);
                default -> String.join(",", items);
            };
        }
        if (value.isObject()) {
            java.util.List<String> items = new java.util.ArrayList<>();
            var fields = value.properties().iterator();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = pathSegment(entry.getKey());
                String item = pathSegment(wireScalar(entry.getValue()));
                items.add(explode ? key + "=" + item : key + "," + item);
            }
            return switch (style) {
                case "label" -> "." + String.join(explode ? "." : ",", items);
                case "matrix" ->
                    explode
                            ? items.stream().map(item -> ";" + item).collect(java.util.stream.Collectors.joining())
                            : ";" + encodedName + "=" + String.join(",", items);
                default -> String.join(",", items);
            };
        }
        String scalar = pathSegment(wireScalar(value));
        return switch (style) {
            case "label" -> "." + scalar;
            case "matrix" -> ";" + encodedName + "=" + scalar;
            default -> scalar;
        };
    }

    private static String scalarText(JsonNode value, String field) throws McpServiceException {
        if (!value.isValueNode()) throw new McpServiceException(-32602, field + " must be a scalar value");
        return value.asText();
    }

    private static BodyPayload buildBody(LocalToolRecord tool, ObjectNode arguments, ObjectNode remaining)
            throws Exception {
        String rawMode = tool.bodyMode();
        if (rawMode == null || rawMode.isBlank()) {
            return jsonBody(remaining, tool.bodyContentType());
        }
        String mode = rawMode.trim().toLowerCase(Locale.ROOT);
        if ("none".equals(mode)) return new BodyPayload(new byte[0], null);

        JsonNode body = remaining;
        if (tool.bodyArgument() != null && !tool.bodyArgument().isBlank()) {
            body = arguments.get(tool.bodyArgument());
            remaining.remove(tool.bodyArgument());
            if (body == null || body.isNull()) body = JSON.nullNode();
        }
        return switch (mode) {
            case "json" -> jsonBody(body, tool.bodyContentType());
            case "form", "form_urlencoded", "application/x-www-form-urlencoded" ->
                formBody(body, tool.bodyContentType(), bodySchema(tool));
            case "multipart", "multipart_form", "multipart/form-data" -> multipartBody(body, bodySchema(tool));
            case "raw", "text" -> rawBody(body, tool.bodyContentType());
            default -> throw new McpServiceException(-32602, "Unsupported local Tool body_mode: " + tool.bodyMode());
        };
    }

    private static JsonNode bodySchema(LocalToolRecord tool) {
        if (tool.inputSchema() == null || !tool.inputSchema().isObject()) return null;
        if (tool.bodyArgument() == null || tool.bodyArgument().isBlank()) return null;
        JsonNode properties = tool.inputSchema().path("properties");
        return properties.isObject() ? properties.get(tool.bodyArgument()) : null;
    }

    private static BodyPayload jsonBody(JsonNode body, String configuredContentType) throws Exception {
        String contentType = configuredContentType == null || configuredContentType.isBlank()
                ? "application/json"
                : configuredContentType;
        byte[] bytes = JSON.writeValueAsBytes(body == null ? JSON.nullNode() : body);
        return new BodyPayload(bytes, contentType);
    }

    private static BodyPayload formBody(JsonNode body, String configuredContentType, JsonNode schema)
            throws McpServiceException {
        if (body == null || body.isNull())
            return new BodyPayload(
                    new byte[0],
                    configuredContentType == null ? "application/x-www-form-urlencoded" : configuredContentType);
        if (!body.isObject()) throw new McpServiceException(-32602, "form body must be an object");
        StringBuilder encoded = new StringBuilder();
        JsonNode encoding = schema == null ? null : schema.get("x-clever-openapi-encoding");
        var fields = body.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            JsonNode metadata = encoding != null && encoding.isObject() ? encoding.get(entry.getKey()) : null;
            if (metadata == null) {
                appendQuery(encoded, entry.getKey(), entry.getValue()); // legacy form semantics
            } else {
                MappingSpec spec = mappingSpec(metadata, "form", true, "requestBody encoding");
                appendOpenApiQuery(encoded, spec, entry.getValue());
            }
        }
        String contentType = configuredContentType == null || configuredContentType.isBlank()
                ? "application/x-www-form-urlencoded"
                : configuredContentType;
        return new BodyPayload(encoded.toString().getBytes(StandardCharsets.UTF_8), contentType);
    }

    private static BodyPayload multipartBody(JsonNode body, JsonNode schema) throws McpServiceException {
        if (body == null || body.isNull()) return new BodyPayload(new byte[0], "multipart/form-data");
        if (!body.isObject()) throw new McpServiceException(-32602, "multipart body must be an object");
        String boundary = "clever-" + UUID.randomUUID().toString().replace("-", "");
        JsonNode encoding = schema == null ? null : schema.get("x-clever-openapi-encoding");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            Iterator<java.util.Map.Entry<String, JsonNode>> fields =
                    body.properties().iterator();
            while (fields.hasNext()) {
                var entry = fields.next();
                JsonNode metadata = encoding != null && encoding.isObject() ? encoding.get(entry.getKey()) : null;
                MappingSpec spec = metadata == null
                        ? new MappingSpec(entry.getKey(), "form", true, false)
                        : mappingSpec(metadata, "form", true, "multipart encoding");
                String partContentType = metadata == null ? null : firstText(metadata, "content_type", "contentType");
                JsonNode value = entry.getValue();
                if (value != null && value.isArray() && spec.explode()) {
                    for (JsonNode child : value) writeMultipartPart(out, boundary, spec.name(), child, partContentType);
                } else if (value != null && value.isObject() && spec.explode()) {
                    var objectFields = value.properties().iterator();
                    while (objectFields.hasNext()) {
                        var objectField = objectFields.next();
                        writeMultipartPart(
                                out, boundary, objectField.getKey(), objectField.getValue(), partContentType);
                    }
                } else if (value != null && (value.isArray() || value.isObject()) && !spec.explode()) {
                    String serialized = value.isArray() ? joinArray(value, ",") : joinObject(value, ",", false);
                    writeMultipartPart(
                            out, boundary, spec.name(), JSON.getNodeFactory().textNode(serialized), partContentType);
                } else {
                    writeMultipartPart(out, boundary, spec.name(), value, partContentType);
                }
            }
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException impossible) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:1158", impossible);
            throw new IllegalStateException(impossible);
        }
        return new BodyPayload(out.toByteArray(), "multipart/form-data; boundary=" + boundary);
    }

    private static void writeMultipartPart(
            ByteArrayOutputStream out, String boundary, String name, JsonNode value, String contentType)
            throws java.io.IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + quotedToken(name) + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        if (contentType != null
                && !contentType.isBlank()
                && contentType.indexOf('\r') < 0
                && contentType.indexOf('\n') < 0) {
            out.write(("Content-Type: " + contentType + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        String text = value == null || value.isNull() ? "" : value.isValueNode() ? value.asText() : value.toString();
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static BodyPayload rawBody(JsonNode body, String configuredContentType) {
        String contentType = configuredContentType == null || configuredContentType.isBlank()
                ? "text/plain; charset=utf-8"
                : configuredContentType;
        String text = body == null || body.isNull() ? "" : body.isValueNode() ? body.asText() : body.toString();
        return new BodyPayload(text.getBytes(StandardCharsets.UTF_8), contentType);
    }

    private static String quotedToken(String value) {
        return value.replace("\\", "_").replace("\"", "_").replace("\r", "_").replace("\n", "_");
    }

    private static String cookieValue(String value) {
        String sanitized = value.replace("\r", "").replace("\n", "");
        return URLEncoder.encode(sanitized, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean isNoBodyMethod(String method) {
        return "GET".equals(method) || "DELETE".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
    }

    private static boolean isEmptyObject(JsonNode value) {
        return value == null || value.isNull() || (value.isObject() && value.isEmpty());
    }

    private static void rejectUnsupportedPluginChains(LocalToolRecord tool) throws McpServiceException {
        if (tool.pluginChainPre() != null && !tool.pluginChainPre().isEmpty()) {
            throw new McpServiceException(
                    -32603, "plugin_chain_pre is configured but CPEX execution is not implemented");
        }
        if (tool.pluginChainPost() != null && !tool.pluginChainPost().isEmpty()) {
            throw new McpServiceException(
                    -32603, "plugin_chain_post is configured but CPEX execution is not implemented");
        }
    }

    private static void requireAllowlisted(JsonNode allowlist, URI target) throws McpServiceException {
        if (allowlist == null || allowlist.isNull() || allowlist.isEmpty()) return;
        if (!allowlist.isArray()) throw new McpServiceException(-32602, "allowlist must be an array");
        for (JsonNode entry : allowlist) {
            if (!entry.isTextual()) continue;
            if (allowlistMatches(entry.textValue(), target)) return;
        }
        throw new McpServiceException(-32003, "Tool target is outside the configured allowlist");
    }

    private static boolean allowlistMatches(String raw, URI target) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) return false;
        try {
            URI rule = URI.create(value.contains("://") ? value : "//" + value);
            String host = rule.getHost();
            if (host == null || !host.equalsIgnoreCase(target.getHost())) return false;
            if (rule.getScheme() != null && !rule.getScheme().equalsIgnoreCase(target.getScheme())) return false;
            return rule.getPort() < 0 || rule.getPort() == effectivePort(target);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:1239", e);
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static JsonNode parseBody(String body, String contentType) {
        if (body == null || body.isBlank()) return JSON.nullNode();
        if (contentType.contains("json")) {
            try {
                return JSON.readTree(body);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:1256", ignored);
            }
        }
        return JSON.getNodeFactory().textNode(body);
    }

    /** Small dependency-free subset: $, $.a.b and $['a']; unsupported JSONPath fails explicitly. */
    private static String renderText(JsonNode selected, String rawBody) {
        if (selected == null || selected.isNull() || selected.isMissingNode()) return rawBody == null ? "" : rawBody;
        return selected.isTextual() ? selected.asText() : selected.toString();
    }

    private static String firstText(JsonNode config, String... names) {
        for (String name : names) {
            JsonNode value = config.get(name);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }

    private record MappingSpec(String name, String style, boolean explode, boolean allowReserved) {}

    private record TargetPlan(URI uri, ObjectNode remainingArguments) {}

    private record BodyPayload(byte[] bytes, String contentType) {}

    private static String normalizeMethod(String method) throws McpServiceException {
        String value = method == null ? "POST" : method.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(value)) {
            throw new McpServiceException(-32602, "Unsupported local Tool request_type: " + method);
        }
        return value;
    }

    private static long parseContentLength(String raw) {
        if (raw == null || raw.isBlank()) return -1L;
        try {
            long value = Long.parseLong(raw.trim());
            return value < 0 ? -1L : value;
        } catch (NumberFormatException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java:1297", ignored);
            return -1L;
        }
    }

    private static InputStream decodeResponse(InputStream raw, String contentEncoding) throws Exception {
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if (encoding.isEmpty() || "identity".equals(encoding)) return raw;
        if (encoding.indexOf(',') >= 0) {
            throw new McpServiceException(-32001, "Local Tool response uses unsupported stacked Content-Encoding");
        }
        return switch (encoding) {
            case "gzip", "x-gzip" -> new GZIPInputStream(raw);
            case "deflate" -> new InflaterInputStream(raw);
            default ->
                throw new McpServiceException(
                        -32001, "Local Tool response uses unsupported Content-Encoding: " + encoding);
        };
    }

    private static String readBounded(InputStream stream, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024));
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        while (true) {
            int read = stream.read(buffer);
            if (read < 0) break;
            total += read;
            if (total > maxBytes)
                throw new McpServiceException(-32001, "Local Tool response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
