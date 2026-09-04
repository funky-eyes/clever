package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.McpUpstreamClient;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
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
    public ConnectivityResult testConnectivity(GatewayRecord gateway, GatewayRequest inbound, String method,
                                               JsonNode body, Map<String, String> diagnosticHeaders) {
        if (upstream == null) {
            throw new IllegalStateException("Gateway diagnostics require an upstream client");
        }
        GatewayRequest credentialRequest = credentialOnlyRequest(inbound);
        long started = System.nanoTime();
        try {
            McpUpstreamClient.ConnectivityResult response = upstream.connectivityProbe(
                    gateway, method, body, credentialRequest,
                    diagnosticHeaders == null ? Map.of() : diagnosticHeaders);
            return new ConnectivityResult(response.statusCode(), responseBody(response.body()), response.latencyMs());
        } catch (IllegalArgumentException e) {
            return new ConnectivityResult(400, errorBody("Gateway test target or request is not allowed"),
                    elapsedMillis(started));
        } catch (Exception e) {
            return new ConnectivityResult(502, errorBody("Could not reach the gateway test target"),
                    elapsedMillis(started));
        }
    }

    public HandshakeResult testHandshake(GatewayRecord gateway, GatewayRequest inbound,
                                         Map<String, String> diagnosticHeaders) {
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
            McpUpstreamClient.ProbeResult discovery = upstream.probe(gateway, "server/discover",
                    JSON.createObjectNode(), credentialRequest, MODERN_PROTOCOL_VERSION, true, null, diagnosticHeaders);
            JsonNode result = discovery.result();
            if (validDiscovery(result)) {
                return modernSuccess(gateway, credentialRequest, diagnosticHeaders, result, started, credentialSource);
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
            clientInfo.put("version", "0.3.0-SNAPSHOT");
            McpUpstreamClient.ProbeResult initialized = upstream.probe(gateway, "initialize", params, credentialRequest,
                    LEGACY_PROTOCOL_VERSION, false, null, diagnosticHeaders);
            JsonNode result = initialized.result();
            if (!validInitialize(result)) {
                return failure(started, credentialSource, "invalid_response", invalidCopy());
            }
            JsonNode serverInfo = result.path("serverInfo");
            return new HandshakeResult(true, elapsedMillis(started), "initialize",
                    text(result, "protocolVersion", LEGACY_PROTOCOL_VERSION),
                    text(serverInfo, "name", null), text(serverInfo, "version", null),
                    objectOrNull(result.get("capabilities")), Map.of(), false, credentialSource,
                    null, null, preview(result));
        } catch (McpServiceException e) {
            if (e.code() == -32004) return failure(started, credentialSource, "auth", authCopy());
            if (transportLike(e)) return failure(started, credentialSource, "transport", transportCopy());
            if (e.code() == -32601 || e.code() == -32602) {
                return failure(started, credentialSource, "protocol", protocolCopy());
            }
            return failure(started, credentialSource, "invalid_response", invalidCopy());
        } catch (Exception e) {
            return failure(started, credentialSource,
                    transportLike(e) ? "transport" : "invalid_response",
                    transportLike(e) ? transportCopy() : invalidCopy());
        }
    }

    private HandshakeResult modernSuccess(GatewayRecord gateway, GatewayRequest inbound,
                                          Map<String, String> diagnosticHeaders, JsonNode discovery,
                                          long started, String credentialSource) {
        JsonNode capabilities = objectOrNull(discovery.get("capabilities"));
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean partial = false;
        if (capabilities != null) {
            partial |= count(gateway, inbound, diagnosticHeaders, capabilities, "tools", "tools/list", counts);
            partial |= count(gateway, inbound, diagnosticHeaders, capabilities, "resources", "resources/list", counts);
            partial |= count(gateway, inbound, diagnosticHeaders, capabilities, "prompts", "prompts/list", counts);
        }
        JsonNode meta = discovery.path("_meta");
        JsonNode serverInfo = meta.path("io.modelcontextprotocol/serverInfo");
        if (!serverInfo.isObject()) serverInfo = discovery.path("serverInfo");
        return new HandshakeResult(true, elapsedMillis(started), "server_discover", MODERN_PROTOCOL_VERSION,
                text(serverInfo, "name", null), text(serverInfo, "version", null), capabilities,
                Map.copyOf(counts), partial, credentialSource, null, null, preview(discovery));
    }

    private boolean count(GatewayRecord gateway, GatewayRequest inbound, Map<String, String> headers,
                          JsonNode capabilities, String component, String method, Map<String, Integer> counts) {
        if (!capabilities.has(component)) return false;
        try {
            JsonNode listed = upstream.probe(gateway, method, JSON.createObjectNode(), inbound,
                    MODERN_PROTOCOL_VERSION, true, null, headers).result();
            JsonNode values = listed.get(component);
            if (values != null && values.isArray()) counts.put(component, values.size());
            return listed.path("nextCursor").isTextual() && !listed.path("nextCursor").asText().isBlank();
        } catch (Exception ignored) {
            // Component listing is best-effort, matching ContextForge's diagnostic semantics.
            return false;
        }
    }

    private static GatewayRequest credentialOnlyRequest(GatewayRequest inbound) {
        if (inbound == null || inbound.principal() == null || !inbound.principal().authenticated()) return inbound;
        Principal principal = inbound.principal();
        Principal credentialOnly = new Principal(
                principal.subject(), principal.credentialType(), principal.permissions(), principal.teamPermissions(),
                principal.teams(), principal.adminBypass(), null, null);
        return inbound.withPrincipal(credentialOnly);
    }

    private static JsonNode responseBody(String raw) {
        try {
            JsonNode parsed = JSON.readTree(raw == null ? "" : raw);
            if (parsed != null) return parsed;
        } catch (Exception ignored) { }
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
        return value != null && value.isObject()
                && ((value.path("capabilities").isObject()) || value.path("supportedVersions").isArray());
    }

    private static boolean validInitialize(JsonNode value) {
        return value != null && value.isObject()
                && value.path("protocolVersion").isTextual()
                && value.path("serverInfo").isObject();
    }

    private static boolean transportLike(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof ConnectException || current instanceof UnknownHostException
                    || current instanceof HttpTimeoutException || current instanceof SocketException
                    || current instanceof IOException) return true;
            current = current.getCause();
        }
        return false;
    }

    private static String credentialSource(GatewayRecord gateway, Map<String, String> headers) {
        if (headers != null && headers.keySet().stream().anyMatch(k -> "authorization".equalsIgnoreCase(k))) {
            return "form";
        }
        if (gateway != null && gateway.authType() != null && !"open".equalsIgnoreCase(gateway.authType())) {
            return "stored";
        }
        return "none";
    }

    private static HandshakeResult failure(long started, String credentialSource, String failureClass, String error) {
        return new HandshakeResult(false, elapsedMillis(started), null, null, null, null,
                null, Map.of(), false, credentialSource, failureClass, error, null);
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

    public record ConnectivityResult(int statusCode, JsonNode body, int latencyMs) { }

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
            String rawPreview) { }
}
