package icu.funkye.clever.mcp;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Strict MCP 2026-07-28 Streamable HTTP envelope/header validation. */
final class McpRequestValidator {
    static final int HEADER_MISMATCH = -32020;
    static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;
    private static final Set<String> NAMED_METHODS = Set.of(
            "tools/call", "resources/read", "prompts/get", "tasks/get", "tasks/update", "tasks/cancel");
    private static final Map<String, String> NAME_FIELDS = Map.of(
            "tools/call", "name",
            "resources/read", "uri",
            "prompts/get", "name",
            "tasks/get", "taskId",
            "tasks/update", "taskId",
            "tasks/cancel", "taskId");

    private final ObjectMapper json;
    private final String protocolVersion;

    McpRequestValidator(ObjectMapper json, String protocolVersion) {
        this.json = json;
        this.protocolVersion = protocolVersion;
    }

    McpEnvelope validate(GatewayRequest request) throws McpProtocolException {
        if (!"POST".equals(request.method())) {
            throw new McpProtocolException(405, -32600, "MCP endpoint only accepts POST in protocol 2026-07-28");
        }
        List<String> contentTypes = request.headerValues("content-type");
        // Content-Type is a singleton representation-metadata field. Never choose one value from conflicting duplicate
        // fields because an intermediary may choose or combine them differently from Clever.
        if (contentTypes.size() != 1 || !hasJsonContentType(contentTypes.getFirst())) {
            throw new McpProtocolException(415, -32600, "MCP requests must use application/json");
        }
        // Accept is a list field and repeated field lines are semantically equivalent to one comma-joined value.
        // Inspect every field line instead of only GatewayRequest.header(), which intentionally returns one value.
        if (!acceptsRequiredMediaTypes(request.headerValues("accept"))) {
            throw new McpProtocolException(406, -32600,
                    "Accept must include application/json and text/event-stream");
        }
        // Mcp-Session-Id and Last-Event-ID are legacy transport metadata. 2026-07-28 servers
        // ignore them rather than reviving session/resume semantics.

        JsonNode rpc;
        try {
            // A Streamable HTTP POST carries exactly one unambiguous JSON-RPC message. Reject a second root value and
            // duplicate object members: otherwise Clever may use Jackson's last-wins value while a WAF/intermediary
            // authorizes the first occurrence, creating a parser differential on method/name/_meta or arguments.
            rpc = json.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readValue(request.body());
        } catch (Exception e) {
            throw new McpProtocolException(400, -32700, "Invalid JSON");
        }
        if (rpc == null || !rpc.isObject() || !"2.0".equals(text(rpc, "jsonrpc"))) {
            throw new McpProtocolException(400, -32600, "Expected a JSON-RPC 2.0 object");
        }

        JsonNode id = rpc.get("id");
        if (id != null && !(id.isTextual() || id.isNumber())) {
            throw new McpProtocolException(400, -32600, "JSON-RPC id must be a string or number");
        }
        String method = text(rpc, "method");
        boolean notification = method != null && id == null;
        if (method == null || method.isBlank()) {
            throw new McpProtocolException(400, -32600, "JSON-RPC request is missing method", id);
        }

        JsonNode params = rpc.get("params");
        if (params == null) params = json.createObjectNode();
        if (!params.isObject()) {
            throw new McpProtocolException(400, -32602, "params must be an object", id);
        }

        // The core 2026-07-28 HTTP protocol has no client-to-server notifications, but the
        // transport defines how an extension notification POST is accepted. Header requirements
        // for notification POSTs are intentionally unspecified, so strict request metadata checks
        // apply to JSON-RPC requests only.
        if (!notification) {
            validateRequestMetadataHeaders(request, params, method, id);
            validatePerRequestMeta(params, id);
        }

        if ("initialize".equals(method) || "notifications/initialized".equals(method)) {
            throw new McpProtocolException(404, -32601,
                    method + " was removed in MCP 2026-07-28; use server/discover", id);
        }

        return new McpEnvelope(rpc, id, method, params, notification);
    }

    private void validateRequestMetadataHeaders(GatewayRequest request, JsonNode params,
                                                String method, JsonNode id) throws McpProtocolException {
        requireSingleHeader(request, "mcp-protocol-version", "MCP-Protocol-Version", id);
        requireSingleHeader(request, "mcp-method", "Mcp-Method", id);

        String headerVersion = request.header("mcp-protocol-version");
        if (headerVersion == null || headerVersion.isBlank()) {
            throw new McpProtocolException(400, HEADER_MISMATCH,
                    "Missing required MCP-Protocol-Version header", id);
        }

        JsonNode metaVersion = params.path("_meta").path("io.modelcontextprotocol/protocolVersion");
        if (!metaVersion.isTextual()) {
            throw new McpProtocolException(400, HEADER_MISMATCH,
                    "Missing required _meta.io.modelcontextprotocol/protocolVersion", id);
        }
        if (!headerVersion.equals(metaVersion.asText())) {
            throw new McpProtocolException(400, HEADER_MISMATCH,
                    "MCP-Protocol-Version header must match request _meta protocolVersion", id);
        }
        if (!protocolVersion.equals(headerVersion)) {
            ObjectNode data = json.createObjectNode();
            data.putArray("supported").add(protocolVersion);
            data.put("requested", headerVersion);
            throw new McpProtocolException(400, UNSUPPORTED_PROTOCOL_VERSION,
                    "Unsupported MCP protocol version", id, data);
        }

        String headerMethod = request.header("mcp-method");
        if (headerMethod == null || !method.equals(headerMethod)) {
            throw new McpProtocolException(400, HEADER_MISMATCH,
                    "Mcp-Method header must match JSON-RPC method", id);
        }
        if (NAMED_METHODS.contains(method)) {
            requireSingleHeader(request, "mcp-name", "Mcp-Name", id);
            String field = NAME_FIELDS.get(method);
            String bodyName = params.path(field).isTextual() ? params.path(field).asText() : null;
            String rawHeaderName = request.header("mcp-name");
            String headerName;
            try {
                headerName = McpHeaderCodec.decodeHeaderValue(rawHeaderName);
            } catch (IllegalArgumentException e) {
                throw new McpProtocolException(400, HEADER_MISMATCH,
                        "Malformed Mcp-Name header", id);
            }
            if (bodyName == null || headerName == null || !bodyName.equals(headerName)) {
                throw new McpProtocolException(400, HEADER_MISMATCH,
                        "Mcp-Name header must match params." + field, id);
            }
        }
    }

    private static void requireSingleHeader(GatewayRequest request, String name, String displayName, JsonNode id)
            throws McpProtocolException {
        if (request.headerValues(name).size() > 1) {
            throw new McpProtocolException(400, HEADER_MISMATCH,
                    displayName + " must appear exactly once", id);
        }
    }

    private static void validatePerRequestMeta(JsonNode params, JsonNode id) throws McpProtocolException {
        JsonNode meta = params.get("_meta");
        if (meta == null || !meta.isObject()) {
            throw new McpProtocolException(400, -32600, "Request params._meta is required", id);
        }
        JsonNode capabilities = meta.get("io.modelcontextprotocol/clientCapabilities");
        if (capabilities == null || !capabilities.isObject()) {
            throw new McpProtocolException(400, -32600,
                    "_meta.io.modelcontextprotocol/clientCapabilities must be an object", id);
        }
        JsonNode clientInfo = meta.get("io.modelcontextprotocol/clientInfo");
        if (clientInfo != null && !clientInfo.isNull()) {
            if (!clientInfo.isObject()
                    || !clientInfo.path("name").isTextual() || clientInfo.path("name").asText().isBlank()
                    || !clientInfo.path("version").isTextual() || clientInfo.path("version").asText().isBlank()) {
                throw new McpProtocolException(400, -32600,
                        "_meta.io.modelcontextprotocol/clientInfo must contain name and version", id);
            }
        }
    }

    private static boolean hasJsonContentType(String header) {
        if (header == null || header.isBlank() || header.indexOf(',') >= 0) return false;
        int semicolon = header.indexOf(';');
        String mediaType = (semicolon < 0 ? header : header.substring(0, semicolon)).trim();
        return "application/json".equalsIgnoreCase(mediaType);
    }

    private static boolean acceptsRequiredMediaTypes(List<String> headers) {
        if (headers == null || headers.isEmpty()) return false;
        boolean json = false;
        boolean sse = false;
        for (String header : headers) {
            if (header == null || header.isBlank()) continue;
            List<String> parts = splitOutsideQuotes(header, ',');
            if (parts == null) return false;
            for (String part : parts) {
                String token = part.trim();
                if (!positiveAcceptQuality(token)) continue;
                int semicolon = token.indexOf(';');
                String mediaType = (semicolon < 0 ? token : token.substring(0, semicolon)).trim()
                        .toLowerCase(Locale.ROOT);
                if ("application/json".equals(mediaType)) json = true;
                if ("text/event-stream".equals(mediaType)) sse = true;
            }
        }
        return json && sse;
    }

    private static boolean positiveAcceptQuality(String token) {
        List<String> sections = splitOutsideQuotes(token, ';');
        if (sections == null) return false;
        boolean qualitySeen = false;
        for (int i = 1; i < sections.size(); i++) {
            String parameter = sections.get(i).trim();
            if (parameter.isEmpty()) continue;
            int equals = parameter.indexOf('=');
            if (equals <= 0) {
                if ("q".equalsIgnoreCase(parameter)) return false;
                continue;
            }
            if (!"q".equalsIgnoreCase(parameter.substring(0, equals).trim())) continue;
            if (qualitySeen) return false;
            qualitySeen = true;
            String value = parameter.substring(equals + 1).trim();
            if (!value.matches("(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)")) return false;
            if (value.charAt(0) == '1') continue;
            for (int j = 1; j < value.length(); j++) {
                char ch = value.charAt(j);
                if (ch >= '1' && ch <= '9') return true;
            }
            return false;
        }
        return true;
    }

    /** Split an HTTP list/parameter sequence without treating delimiters inside quoted-string as syntax. */
    private static List<String> splitOutsideQuotes(String value, char delimiter) {
        List<String> result = new ArrayList<>();
        boolean quoted = false;
        boolean escaped = false;
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (quoted) {
                if (escaped) {
                    escaped = false;
                    continue;
                }
                if (ch == '\\') {
                    escaped = true;
                    continue;
                }
                if (ch == '"') quoted = false;
                continue;
            }
            if (ch == '"') {
                quoted = true;
                continue;
            }
            if (ch == delimiter) {
                result.add(value.substring(start, i));
                start = i + 1;
            }
        }
        if (quoted || escaped) return null;
        result.add(value.substring(start));
        return result;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
