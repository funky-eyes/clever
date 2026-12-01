package icu.funkye.clever.registry;

import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only MCP connection diagnostics. No catalog, health, or gateway state is mutated. */
public final class GatewayDiagnosticService {
    public static final String MODERN_PROTOCOL_VERSION = "2026-07-28";
    public static final String LEGACY_PROTOCOL_VERSION = "2025-11-25";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int RAW_PREVIEW_LIMIT = 4096;

    private final McpUpstreamClient upstream;

    /**
     * upstream may be null only for the historical registry-only test/import construction path.
     * Any actual diagnostic invocation still requires a live upstream client.
     */
    public GatewayDiagnosticService(McpUpstreamClient upstream) {
        this.upstream = upstream;
    }

    /** ContextForge-compatible raw HTTP connectivity diagnostic. */
    public ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            GatewayRequest inbound,
            String method,
            JsonNode body,
            Map<String, String> diagnosticHeaders) {
        return testConnectivity(gateway, inbound, method, body, "application/json", diagnosticHeaders, null);
    }

    public ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            GatewayRequest inbound,
            String method,
            JsonNode body,
            String contentType,
            Map<String, String> diagnosticHeaders) {
        return testConnectivity(gateway, inbound, method, body, contentType, diagnosticHeaders, null);
    }

    public ConnectivityResult testConnectivity(
            GatewayRecord gateway,
            GatewayRequest inbound,
            String method,
            JsonNode body,
            String contentType,
            Map<String, String> diagnosticHeaders,
            String targetUrl) {
        if (upstream == null) {
            throw new IllegalStateException("Gateway diagnostics require an upstream client");
        }
        GatewayRequest credentialRequest = credentialOnlyRequest(inbound);
        long started = System.nanoTime();
        try {
            McpUpstreamClient.ConnectivityResult response = upstream.connectivityProbe(
                    gateway,
                    method,
                    body,
                    contentType,
                    credentialRequest,
                    diagnosticHeaders == null ? Map.of() : diagnosticHeaders,
                    targetUrl);
            JsonNode resultBody = responseBody(response.body());
            if (response.statusCode() >= 300 && response.statusCode() < 400) {
                ObjectNode redirected = resultBody != null && resultBody.isObject()
                        ? (ObjectNode) resultBody.deepCopy()
                        : errorBody("Redirects are not followed during a Gateway test");
                redirected.put("error", "Redirects are not followed during a Gateway test");
                resultBody = redirected;
            }
            return new ConnectivityResult(response.statusCode(), resultBody, response.latencyMs());
        } catch (IllegalArgumentException e) {
            return new ConnectivityResult(
                    400, errorBody("Gateway test target or request is not allowed"), elapsedMillis(started));
        } catch (Exception e) {
            return new ConnectivityResult(
                    502, errorBody("Could not reach the gateway test target"), elapsedMillis(started));
        }
    }

    public HandshakeResult testHandshake(
            GatewayRecord gateway, GatewayRequest inbound, Map<String, String> diagnosticHeaders) {
        return testHandshake(gateway, inbound, diagnosticHeaders, null);
    }

    public HandshakeResult testHandshake(
            GatewayRecord gateway, GatewayRequest inbound, Map<String, String> diagnosticHeaders, String targetUrl) {
        if (upstream == null) {
            throw new IllegalStateException("MCP diagnostics require an upstream client");
        }
        // Diagnostics require the caller subject/team scope for per-user OAuth/Vault credential lookup, but a
        // gateways.read operation must not disclose the caller's authoritative user/workload identity to the
        // server being tested. Strip propagatable identity objects while preserving credential-resolution scope.
        GatewayRequest credentialRequest = credentialOnlyRequest(inbound);
        long started = System.nanoTime();
        String credentialSource = credentialSource(gateway, diagnosticHeaders);
        try {
            McpUpstreamClient.ProbeResult discovery = upstream.probe(
                    gateway,
                    "server/discover",
                    JSON.createObjectNode(),
                    credentialRequest,
                    MODERN_PROTOCOL_VERSION,
                    true,
                    null,
                    diagnosticHeaders,
                    targetUrl);
            JsonNode result = discovery.result();
            if (validDiscovery(result)) {
                return modernSuccess(
                        gateway, credentialRequest, diagnosticHeaders, targetUrl, result, started, credentialSource);
            }
        } catch (McpServiceException e) {
            if (e.code() == -32004) {
                return failure(started, credentialSource, "auth", authCopy());
            }
            // Method-not-found / protocol mismatch / invalid modern response are precisely the cases where
            // ContextForge falls back to the stateful initialize-era handshake. Transport failures do not.
            if (transportLike(e)) return failure(started, credentialSource, "transport", transportCopy());
        } catch (Exception e) {
            if (transportLike(e)) return failure(started, credentialSource, "transport", transportCopy());
        }

        try {
            ObjectNode params = JSON.createObjectNode();
            params.put("protocolVersion", LEGACY_PROTOCOL_VERSION);
            params.putObject("capabilities");
            ObjectNode clientInfo = params.putObject("clientInfo");
            clientInfo.put("name", "clever");
            clientInfo.put("version", CleverVersion.VERSION);
            McpUpstreamClient.ProbeResult initialized = upstream.probe(
                    gateway,
                    "initialize",
                    params,
                    credentialRequest,
                    LEGACY_PROTOCOL_VERSION,
                    false,
                    null,
                    diagnosticHeaders,
                    targetUrl);
            JsonNode result = initialized.result();
            if (!validInitialize(result)) {
                return failure(started, credentialSource, "invalid_response", invalidCopy());
            }
            JsonNode serverInfo = result.path("serverInfo");
            return new HandshakeResult(
                    true,
                    elapsedMillis(started),
                    "initialize",
                    text(result, "protocolVersion", LEGACY_PROTOCOL_VERSION),
                    text(serverInfo, "name", null),
                    text(serverInfo, "version", null),
                    objectOrNull(result.get("capabilities")),
                    Map.of(),
                    false,
                    credentialSource,
                    null,
                    null,
                    preview(result));
        } catch (McpServiceException e) {
            if (e.code() == -32004) return failure(started, credentialSource, "auth", authCopy());
            if (transportLike(e)) return failure(started, credentialSource, "transport", transportCopy());
            if (e.code() == -32601 || e.code() == -32602) {
                return failure(started, credentialSource, "protocol", protocolCopy());
            }
            return failure(started, credentialSource, "invalid_response", invalidCopy());
        } catch (Exception e) {
            return failure(
                    started,
                    credentialSource,
                    transportLike(e) ? "transport" : "invalid_response",
                    transportLike(e) ? transportCopy() : invalidCopy());
        }
    }

    /** Strict ContextForge-compatible validation of the caller's stored authorization-code connection. */
    public PostAuthorizationResult testPostAuthorization(GatewayRecord gateway, GatewayRequest inbound) {
        return testPostAuthorization(gateway, inbound, null);
    }

    public PostAuthorizationResult testPostAuthorization(
            GatewayRecord gateway, GatewayRequest inbound, String targetUrl) {
        if (upstream == null) throw new IllegalStateException("MCP diagnostics require an upstream client");
        GatewayRequest credentialRequest = credentialOnlyRequest(inbound);
        long started = System.nanoTime();
        LinkedHashMap<String, String> stages = new LinkedHashMap<>();
        stages.put("token", "skipped");
        stages.put("negotiation", "skipped");
        stages.put("tools_list", "skipped");
        String stage = "token";
        try {
            upstream.validateStoredAuthorizationToken(gateway, credentialRequest);
            stages.put("token", "ok");

            stage = "negotiation";
            JsonNode capabilities;
            JsonNode serverInfo = null;
            String protocolVersion = MODERN_PROTOCOL_VERSION;
            String negotiationPath = "server_discover";
            try {
                JsonNode discovery = upstream.probeWithStoredAuthorization(
                                gateway,
                                "server/discover",
                                JSON.createObjectNode(),
                                credentialRequest,
                                MODERN_PROTOCOL_VERSION,
                                true,
                                remaining(started),
                                targetUrl)
                        .result();
                if (!validDiscovery(discovery)) throw new McpServiceException(-32603, "Invalid MCP discovery result");
                capabilities = objectOrNull(discovery.get("capabilities"));
                serverInfo = discovery.path("_meta").path("io.modelcontextprotocol/serverInfo");
                if (!serverInfo.isObject()) serverInfo = discovery.get("serverInfo");
            } catch (McpServiceException modernFailure) {
                if (modernFailure.code() != -32601
                        && modernFailure.code() != -32602
                        && modernFailure.code() != -32603) {
                    return postFailure(
                            started, stages, "negotiation", postErrorCode(modernFailure, "mcp_handshake_failed"));
                }
                ObjectNode params = JSON.createObjectNode();
                params.put("protocolVersion", LEGACY_PROTOCOL_VERSION);
                params.putObject("capabilities");
                ObjectNode clientInfo = params.putObject("clientInfo");
                clientInfo.put("name", "clever");
                clientInfo.put("version", CleverVersion.VERSION);
                JsonNode initialized = upstream.probeWithStoredAuthorization(
                                gateway,
                                "initialize",
                                params,
                                credentialRequest,
                                LEGACY_PROTOCOL_VERSION,
                                false,
                                remaining(started),
                                targetUrl)
                        .result();
                if (!validInitialize(initialized)) {
                    return postFailure(started, stages, "negotiation", "mcp_handshake_failed");
                }
                protocolVersion = text(initialized, "protocolVersion", LEGACY_PROTOCOL_VERSION);
                negotiationPath = "initialize";
                capabilities = objectOrNull(initialized.get("capabilities"));
                serverInfo = initialized.get("serverInfo");
            }
            stages.put("negotiation", "ok");
            if (capabilities == null || !capabilities.path("tools").isObject()) {
                stages.put("tools_list", "unsupported");
                return postFailure(started, stages, "tools_list", "tools_unsupported");
            }

            stage = "tools_list";
            JsonNode listed = upstream.probeWithStoredAuthorization(
                            gateway,
                            "tools/list",
                            JSON.createObjectNode(),
                            credentialRequest,
                            protocolVersion,
                            "server_discover".equals(negotiationPath),
                            remaining(started),
                            targetUrl)
                    .result();
            JsonNode tools = listed.get("tools");
            if (tools == null || !tools.isArray()) {
                return postFailure(started, stages, "tools_list", "tools_list_failed");
            }
            stages.put("tools_list", "ok");
            return new PostAuthorizationResult(
                    true,
                    elapsedMillis(started),
                    negotiationPath,
                    protocolVersion,
                    text(serverInfo, "name", null),
                    text(serverInfo, "version", null),
                    capabilities,
                    Map.of("tools", tools.size()),
                    Map.copyOf(stages),
                    null,
                    null,
                    false);
        } catch (McpServiceException failure) {
            return postFailure(
                    started,
                    stages,
                    stage,
                    postErrorCode(
                            failure,
                            "token".equals(stage)
                                    ? "authorization_missing"
                                    : "tools_list".equals(stage) ? "tools_list_failed" : "mcp_handshake_failed"));
        } catch (HttpTimeoutException timeout) {
            return postFailure(started, stages, stage, "timeout");
        } catch (IllegalArgumentException blocked) {
            return postFailure(started, stages, stage, "blocked");
        } catch (Exception failure) {
            return postFailure(
                    started, stages, stage, transportLike(failure) ? "mcp_handshake_failed" : "validation_failed");
        }
    }

    private static Duration remaining(long started) throws HttpTimeoutException {
        long remaining = Duration.ofSeconds(10).toNanos() - (System.nanoTime() - started);
        if (remaining <= 0) throw new HttpTimeoutException("Gateway validation deadline exceeded");
        return Duration.ofNanos(remaining);
    }

    private static String postErrorCode(McpServiceException failure, String fallback) {
        if (failure.code() == -32004) {
            String message =
                    failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (message.contains("expired")) return "token_expired";
            if (message.contains("http 403")) return "insufficient_scope";
            return "invalid_token";
        }
        if (failure.getMessage() != null && failure.getMessage().contains("durable OAuth store")) {
            return "token_storage_unavailable";
        }
        if ((failure.code() == -32601 || failure.code() == -32602) && "tools_list_failed".equals(fallback)) {
            return "tools_unsupported";
        }
        return fallback;
    }

    private static PostAuthorizationResult postFailure(
            long started, Map<String, String> stages, String stage, String errorCode) {
        if (!"unsupported".equals(stages.get(stage))) stages.put(stage, "failed");
        boolean reauthorize = "authorization_missing".equals(errorCode)
                || "token_expired".equals(errorCode)
                || "invalid_token".equals(errorCode);
        return new PostAuthorizationResult(
                false,
                elapsedMillis(started),
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                Map.copyOf(stages),
                stage,
                errorCode,
                reauthorize);
    }

    private HandshakeResult modernSuccess(
            GatewayRecord gateway,
            GatewayRequest inbound,
            Map<String, String> diagnosticHeaders,
            String targetUrl,
            JsonNode discovery,
            long started,
            String credentialSource) {
        JsonNode capabilities = objectOrNull(discovery.get("capabilities"));
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean partial = false;
        if (capabilities != null) {
            partial |=
                    count(gateway, inbound, diagnosticHeaders, targetUrl, capabilities, "tools", "tools/list", counts);
            partial |= count(
                    gateway,
                    inbound,
                    diagnosticHeaders,
                    targetUrl,
                    capabilities,
                    "resources",
                    "resources/list",
                    counts);
            partial |= count(
                    gateway, inbound, diagnosticHeaders, targetUrl, capabilities, "prompts", "prompts/list", counts);
        }
        JsonNode meta = discovery.path("_meta");
        JsonNode serverInfo = meta.path("io.modelcontextprotocol/serverInfo");
        if (!serverInfo.isObject()) serverInfo = discovery.path("serverInfo");
        return new HandshakeResult(
                true,
                elapsedMillis(started),
                "server_discover",
                MODERN_PROTOCOL_VERSION,
                text(serverInfo, "name", null),
                text(serverInfo, "version", null),
                capabilities,
                Map.copyOf(counts),
                partial,
                credentialSource,
                null,
                null,
                preview(discovery));
    }

    private boolean count(
            GatewayRecord gateway,
            GatewayRequest inbound,
            Map<String, String> headers,
            String targetUrl,
            JsonNode capabilities,
            String component,
            String method,
            Map<String, Integer> counts) {
        if (!capabilities.has(component)) return false;
        try {
            JsonNode listed = upstream.probe(
                            gateway,
                            method,
                            JSON.createObjectNode(),
                            inbound,
                            MODERN_PROTOCOL_VERSION,
                            true,
                            null,
                            headers,
                            targetUrl)
                    .result();
            JsonNode values = listed.get(component);
            if (values != null && values.isArray()) counts.put(component, values.size());
            return listed.path("nextCursor").isTextual()
                    && !listed.path("nextCursor").asText().isBlank();
        } catch (Exception ignored) {
            // Component listing is best-effort, matching ContextForge's diagnostic semantics.
            return false;
        }
    }

    private static GatewayRequest credentialOnlyRequest(GatewayRequest inbound) {
        if (inbound == null
                || inbound.principal() == null
                || !inbound.principal().authenticated()) return inbound;
        Principal principal = inbound.principal();
        Principal credentialOnly = new Principal(
                principal.subject(),
                principal.credentialType(),
                principal.permissions(),
                principal.teamPermissions(),
                principal.teams(),
                principal.adminBypass(),
                null,
                null);
        return inbound.withPrincipal(credentialOnly);
    }

    private static JsonNode responseBody(String raw) {
        try {
            JsonNode parsed = JSON.readTree(raw == null ? "" : raw);
            if (parsed != null) return parsed;
        } catch (Exception ignored) {
        }
        ObjectNode wrapped = JSON.createObjectNode();
        wrapped.put("details", raw == null ? "" : raw);
        return wrapped;
    }

    private static ObjectNode errorBody(String error) {
        ObjectNode body = JSON.createObjectNode();
        body.put("error", error);
        return body;
    }

    private static boolean validDiscovery(JsonNode value) {
        return value != null
                && value.isObject()
                && ((value.path("capabilities").isObject())
                        || value.path("supportedVersions").isArray());
    }

    private static boolean validInitialize(JsonNode value) {
        return value != null
                && value.isObject()
                && value.path("protocolVersion").isTextual()
                && value.path("serverInfo").isObject();
    }

    private static boolean transportLike(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof HttpTimeoutException
                    || current instanceof SocketException
                    || current instanceof IOException) return true;
            current = current.getCause();
        }
        return false;
    }

    private static String credentialSource(GatewayRecord gateway, Map<String, String> headers) {
        if (headers != null && !headers.isEmpty()) {
            if (headers.keySet().stream().anyMatch(k -> "authorization".equalsIgnoreCase(k))) return "form";
            if (gateway == null || "open".equalsIgnoreCase(gateway.authType())) return "form";
            if (headers.keySet().stream().anyMatch(key -> gateway.addHeaders().keySet().stream()
                    .anyMatch(stored -> stored.equalsIgnoreCase(key)))) return "form";
        }
        if (gateway != null && gateway.authType() != null && !"open".equalsIgnoreCase(gateway.authType())) {
            return "stored";
        }
        return "none";
    }

    private static HandshakeResult failure(long started, String credentialSource, String failureClass, String error) {
        return new HandshakeResult(
                false,
                elapsedMillis(started),
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                false,
                credentialSource,
                failureClass,
                error,
                null);
    }

    private static int elapsedMillis(long started) {
        long nanos = System.nanoTime() - started;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, nanos / 1_000_000L));
    }

    private static JsonNode objectOrNull(JsonNode value) {
        return value != null && value.isObject() ? value.deepCopy() : null;
    }

    private static String text(JsonNode node, String field, String fallback) {
        if (node == null || !node.isObject()) return fallback;
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() ? fallback : value.asText();
    }

    private static String preview(JsonNode value) {
        String raw = value == null ? "null" : value.toString();
        return raw.length() <= RAW_PREVIEW_LIMIT ? raw : raw.substring(0, RAW_PREVIEW_LIMIT);
    }

    private static String transportCopy() {
        return "Could not reach the MCP server. Verify the URL and that the server is running and reachable from this host.";
    }

    private static String authCopy() {
        return "The MCP server rejected the credentials. Check the stored credentials for this server or supply an Authorization header.";
    }

    private static String protocolCopy() {
        return "The server responded but MCP negotiation failed. Confirm the URL points at an MCP endpoint and supports an MCP protocol Clever understands.";
    }

    private static String invalidCopy() {
        return "The server's response is not valid MCP. The URL may point at a service that does not speak MCP.";
    }

    public record ConnectivityResult(int statusCode, JsonNode body, int latencyMs) {}

    public record HandshakeResult(
            boolean success,
            int latencyMs,
            String negotiationPath,
            String protocolVersion,
            String serverName,
            String serverVersion,
            JsonNode capabilities,
            Map<String, Integer> componentCounts,
            boolean countsPartial,
            String credentialSource,
            String failureClass,
            String error,
            String rawPreview) {}

    public record PostAuthorizationResult(
            boolean success,
            int latencyMs,
            String negotiationPath,
            String protocolVersion,
            String serverName,
            String serverVersion,
            JsonNode capabilities,
            Map<String, Integer> componentCounts,
            Map<String, String> stages,
            String failedStage,
            String errorCode,
            boolean reauthorizationRequired) {}
}
