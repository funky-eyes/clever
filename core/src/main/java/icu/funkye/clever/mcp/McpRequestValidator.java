package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.HttpMediaTypes;
import icu.funkye.clever.subscriptions.SubscriptionFilter;
import icu.funkye.clever.tasks.TaskCapability;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Strict MCP 2026-07-28 Streamable HTTP envelope/header validation. */
final class McpRequestValidator {
    static final int HEADER_MISMATCH = -32020;
    static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;
    private static final Set<String> LOG_LEVELS =
            Set.of("debug", "info", "notice", "warning", "error", "critical", "alert", "emergency");
    private static final Set<String> NAMED_METHODS =
            Set.of("tools/call", "resources/read", "prompts/get", "tasks/get", "tasks/update", "tasks/cancel");
    private static final Set<String> REQUEST_METHODS = Set.of(
            "server/discover",
            "tools/list",
            "tools/call",
            "resources/list",
            "resources/templates/list",
            "resources/read",
            "prompts/list",
            "prompts/get",
            "subscriptions/listen",
            "tasks/get",
            "tasks/update",
            "tasks/cancel");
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
        // Content-Type is singleton representation metadata. Never choose one value from conflicting duplicate fields
        // or
        // accept malformed parameters that another intermediary may parse differently from Clever.
        if (contentTypes.size() != 1 || !HttpMediaTypes.isApplicationJson(contentTypes.getFirst())) {
            throw new McpProtocolException(415, -32600, "MCP requests must use application/json");
        }
        // Accept is a list field and repeated field lines are semantically equivalent to one comma-joined value.
        // Inspect every field line instead of only GatewayRequest.header(), which intentionally returns one value.
        if (!acceptsRequiredMediaTypes(request.headerValues("accept"))) {
            throw new McpProtocolException(406, -32600, "Accept must include application/json and text/event-stream");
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
                    .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .readValue(request.body());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:85", e);
            throw new McpProtocolException(400, -32700, "Invalid JSON");
        }
        if (rpc == null || !rpc.isObject() || !"2.0".equals(text(rpc, "jsonrpc"))) {
            throw new McpProtocolException(400, -32600, "Expected a JSON-RPC 2.0 object");
        }

        JsonNode id = rpc.get("id");
        if (id != null && !validRequestId(id)) {
            throw new McpProtocolException(400, -32600, "JSON-RPC id must be a string or integer");
        }
        String method = text(rpc, "method");
        if (method == null || method.isBlank()) {
            throw new McpProtocolException(400, -32600, "JSON-RPC request is missing method", id);
        }
        boolean notification = id == null;
        if (notification && REQUEST_METHODS.contains(method)) {
            throw new McpProtocolException(400, -32600, method + " is a request and requires a JSON-RPC id");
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
            validateMethodParams(method, params, id);
            validateRequiredClientCapabilities(method, params, id);
            validateMultiRoundTripRetry(method, params, id);
        } else if ("notifications/cancelled".equals(method)) {
            validateCancelledNotification(params);
        }

        if ("initialize".equals(method) || "notifications/initialized".equals(method)) {
            throw new McpProtocolException(
                    404, -32601, method + " was removed in MCP 2026-07-28; use server/discover", id);
        }

        return new McpEnvelope(rpc, id, method, params, notification);
    }

    private static boolean validRequestId(JsonNode value) {
        return value != null && (value.isTextual() || value.isIntegralNumber());
    }

    private static void validateCancelledNotification(JsonNode params) throws McpProtocolException {
        JsonNode requestId = params.get("requestId");
        if (!validRequestId(requestId)) {
            throw new McpProtocolException(
                    400, -32602, "notifications/cancelled requestId must be a string or integer");
        }
        JsonNode reason = params.get("reason");
        if (reason != null && !reason.isTextual()) {
            throw new McpProtocolException(400, -32602, "notifications/cancelled reason must be a string");
        }
        JsonNode meta = params.get("_meta");
        if (meta == null) return;
        if (!meta.isObject() || !McpMetadataSemantics.validMetaObject(meta)) {
            throw new McpProtocolException(400, -32602, "notifications/cancelled _meta is invalid");
        }
        JsonNode subscriptionId = meta.get("io.modelcontextprotocol/subscriptionId");
        if (subscriptionId != null && !validRequestId(subscriptionId)) {
            throw new McpProtocolException(
                    400, -32602, "notifications/cancelled subscriptionId must be a string or integer");
        }
    }

    private void validateRequestMetadataHeaders(GatewayRequest request, JsonNode params, String method, JsonNode id)
            throws McpProtocolException {
        requireSingleHeader(request, "mcp-protocol-version", "MCP-Protocol-Version", id);
        requireSingleHeader(request, "mcp-method", "Mcp-Method", id);

        String headerVersion = request.header("mcp-protocol-version");
        if (headerVersion == null || headerVersion.isBlank()) {
            throw new McpProtocolException(400, HEADER_MISMATCH, "Missing required MCP-Protocol-Version header", id);
        }

        JsonNode metaVersion = params.path("_meta").path("io.modelcontextprotocol/protocolVersion");
        if (!metaVersion.isTextual()) {
            throw new McpProtocolException(
                    400, HEADER_MISMATCH, "Missing required _meta.io.modelcontextprotocol/protocolVersion", id);
        }
        if (!headerVersion.equals(metaVersion.asText())) {
            throw new McpProtocolException(
                    400, HEADER_MISMATCH, "MCP-Protocol-Version header must match request _meta protocolVersion", id);
        }
        if (!protocolVersion.equals(headerVersion)) {
            ObjectNode data = json.createObjectNode();
            data.putArray("supported").add(protocolVersion);
            data.put("requested", headerVersion);
            throw new McpProtocolException(
                    400, UNSUPPORTED_PROTOCOL_VERSION, "Unsupported MCP protocol version", id, data);
        }

        String headerMethod = request.header("mcp-method");
        if (headerMethod == null || !method.equals(headerMethod)) {
            throw new McpProtocolException(400, HEADER_MISMATCH, "Mcp-Method header must match JSON-RPC method", id);
        }
        if (NAMED_METHODS.contains(method)) {
            requireSingleHeader(request, "mcp-name", "Mcp-Name", id);
            String field = NAME_FIELDS.get(method);
            String bodyName =
                    params.path(field).isTextual() ? params.path(field).asText() : null;
            String rawHeaderName = request.header("mcp-name");
            String headerName;
            try {
                headerName = McpHeaderCodec.decodeHeaderValue(rawHeaderName);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:201", e);
                throw new McpProtocolException(400, HEADER_MISMATCH, "Malformed Mcp-Name header", id);
            }
            if (bodyName == null || headerName == null || !bodyName.equals(headerName)) {
                throw new McpProtocolException(400, HEADER_MISMATCH, "Mcp-Name header must match params." + field, id);
            }
        }
    }

    private static void requireSingleHeader(GatewayRequest request, String name, String displayName, JsonNode id)
            throws McpProtocolException {
        if (request.headerValues(name).size() > 1) {
            throw new McpProtocolException(400, HEADER_MISMATCH, displayName + " must appear exactly once", id);
        }
    }

    private static void validateMethodParams(String method, JsonNode params, JsonNode id) throws McpProtocolException {
        switch (method) {
            case "tools/call" -> validateOptionalObject(params, "arguments", "tools/call arguments", id);
            case "prompts/get" -> validatePromptArguments(params.get("arguments"), id);
            case "resources/read" -> validateUriParam(params.get("uri"), "resources/read uri", id);
            case "tools/list", "resources/list", "resources/templates/list", "prompts/list" -> {
                JsonNode cursor = params.get("cursor");
                if (cursor != null && !cursor.isTextual()) {
                    throw new McpProtocolException(400, -32602, method + " cursor must be a string", id);
                }
            }
            case "subscriptions/listen" -> validateSubscriptionFilter(params.get("notifications"), id);
            default -> {
                // Required routing fields are already validated against Mcp-Name above.
            }
        }
    }

    private static void validateOptionalObject(JsonNode parent, String field, String displayName, JsonNode id)
            throws McpProtocolException {
        JsonNode value = parent.get(field);
        if (value != null && !value.isObject()) {
            throw new McpProtocolException(400, -32602, displayName + " must be an object", id);
        }
    }

    private static void validateUriParam(JsonNode value, String displayName, JsonNode id) throws McpProtocolException {
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new McpProtocolException(400, -32602, displayName + " must be a URI string", id);
        }
        try {
            URI uri = new URI(value.asText());
            if (!uri.isAbsolute()) {
                throw new McpProtocolException(400, -32602, displayName + " must be an absolute URI", id);
            }
        } catch (java.net.URISyntaxException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:254", e);
            throw new McpProtocolException(400, -32602, displayName + " must be a valid URI", id);
        }
    }

    private static void validatePromptArguments(JsonNode arguments, JsonNode id) throws McpProtocolException {
        if (arguments == null) return;
        if (!arguments.isObject()) {
            throw new McpProtocolException(400, -32602, "prompts/get arguments must be an object", id);
        }
        java.util.Iterator<Map.Entry<String, JsonNode>> fields =
                arguments.properties().iterator();
        while (fields.hasNext()) {
            if (!fields.next().getValue().isTextual()) {
                throw new McpProtocolException(400, -32602, "prompts/get arguments values must be strings", id);
            }
        }
    }

    private static void validateSubscriptionFilter(JsonNode notifications, JsonNode id) throws McpProtocolException {
        if (notifications == null || !notifications.isObject()) {
            throw new McpProtocolException(400, -32602, "subscriptions/listen notifications must be an object", id);
        }
        for (String field : List.of("toolsListChanged", "promptsListChanged", "resourcesListChanged")) {
            JsonNode value = notifications.get(field);
            if (value != null && !value.isBoolean()) {
                throw new McpProtocolException(
                        400, -32602, "subscriptions/listen notifications." + field + " must be boolean", id);
            }
        }
        validateStringArrayIfPresent(
                notifications.get("resourceSubscriptions"),
                "subscriptions/listen notifications.resourceSubscriptions",
                id);
        // taskIds is defined by the Tasks extension rather than the core filter. Preserve the extension
        // while applying the same structural fail-closed rule before policy/plugin execution.
        JsonNode taskIds = notifications.get("taskIds");
        validateStringArrayIfPresent(taskIds, "subscriptions/listen notifications.taskIds", id);
        if (taskIds != null && taskIds.isArray() && taskIds.size() > SubscriptionFilter.MAX_TASK_IDS) {
            throw new McpProtocolException(
                    400,
                    -32602,
                    "subscriptions/listen notifications.taskIds exceeds " + SubscriptionFilter.MAX_TASK_IDS
                            + " entries",
                    id);
        }
        if (taskIds != null && taskIds.isArray()) {
            for (JsonNode entry : taskIds) {
                if (entry.isTextual() && entry.asText().length() > SubscriptionFilter.MAX_TASK_ID_CHARS) {
                    throw new McpProtocolException(
                            400,
                            -32602,
                            "subscriptions/listen notifications.taskIds entry exceeds "
                                    + SubscriptionFilter.MAX_TASK_ID_CHARS + " characters",
                            id);
                }
            }
        }
    }

    private static void validateStringArrayIfPresent(JsonNode value, String displayName, JsonNode id)
            throws McpProtocolException {
        if (value == null) return;
        if (!value.isArray()) {
            throw new McpProtocolException(400, -32602, displayName + " must be an array of strings", id);
        }
        for (JsonNode item : value) {
            if (!item.isTextual()) {
                throw new McpProtocolException(400, -32602, displayName + " must contain strings", id);
            }
        }
    }

    private static void validateRequiredClientCapabilities(String method, JsonNode params, JsonNode id)
            throws McpProtocolException {
        boolean requiresTasks =
                "tasks/get".equals(method) || "tasks/update".equals(method) || "tasks/cancel".equals(method);
        if ("subscriptions/listen".equals(method)) {
            JsonNode taskIds = params.path("notifications").get("taskIds");
            requiresTasks = taskIds != null && taskIds.isArray() && !taskIds.isEmpty();
        }
        if (!requiresTasks) return;
        try {
            TaskCapability.require(params);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:340", e);
            throw new McpProtocolException(400, e.code(), e.getMessage(), id, e.data());
        }
    }

    private static void validateMultiRoundTripRetry(String method, JsonNode params, JsonNode id)
            throws McpProtocolException {
        try {
            McpResultSemantics.validateRetryParams(method, params);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:351", e);
            throw new McpProtocolException(400, e.code(), e.getMessage(), id, e.data());
        }
    }

    private static void validatePerRequestMeta(JsonNode params, JsonNode id) throws McpProtocolException {
        JsonNode meta = params.get("_meta");
        if (meta == null || !meta.isObject()) {
            throw new McpProtocolException(400, -32602, "Request params._meta is required", id);
        }
        validateMetaKeys(meta, id);
        JsonNode capabilities = meta.get("io.modelcontextprotocol/clientCapabilities");
        if (capabilities == null || !capabilities.isObject()) {
            throw new McpProtocolException(
                    400, -32602, "_meta.io.modelcontextprotocol/clientCapabilities must be an object", id);
        }
        validateCapabilityObject(capabilities, "roots", id);
        JsonNode sampling = validateCapabilityObject(capabilities, "sampling", id);
        if (sampling != null) {
            validateCapabilityObject(
                    sampling, "context", id, "_meta.io.modelcontextprotocol/clientCapabilities.sampling");
            validateCapabilityObject(
                    sampling, "tools", id, "_meta.io.modelcontextprotocol/clientCapabilities.sampling");
        }
        JsonNode elicitation = validateCapabilityObject(capabilities, "elicitation", id);
        if (elicitation != null) {
            validateCapabilityObject(
                    elicitation, "form", id, "_meta.io.modelcontextprotocol/clientCapabilities.elicitation");
            validateCapabilityObject(
                    elicitation, "url", id, "_meta.io.modelcontextprotocol/clientCapabilities.elicitation");
        }
        validateCapabilityMap(capabilities, "experimental", id, false);
        validateCapabilityMap(capabilities, "extensions", id, true);
        JsonNode extensions = capabilities.get("extensions");
        JsonNode tasksExtension =
                extensions != null && extensions.isObject() ? extensions.get(TaskCapability.EXTENSION_ID) : null;
        if (tasksExtension != null && (!tasksExtension.isObject() || !tasksExtension.isEmpty())) {
            throw new McpProtocolException(
                    400,
                    -32602,
                    "_meta.io.modelcontextprotocol/clientCapabilities.extensions." + TaskCapability.EXTENSION_ID
                            + " must be an empty object",
                    id);
        }
        JsonNode clientInfo = meta.get("io.modelcontextprotocol/clientInfo");
        if (clientInfo != null) {
            try {
                McpResultSemantics.validateImplementation(clientInfo, "_meta.io.modelcontextprotocol/clientInfo");
            } catch (McpServiceException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpRequestValidator.java:401", e);
                throw new McpProtocolException(400, -32602, e.getMessage(), id);
            }
        }

        JsonNode progressToken = meta.get("progressToken");
        if (progressToken != null && !validRequestId(progressToken)) {
            throw new McpProtocolException(400, -32602, "_meta.progressToken must be a string or integer", id);
        }

        JsonNode logLevel = meta.get("io.modelcontextprotocol/logLevel");
        if (logLevel != null && (!logLevel.isTextual() || !LOG_LEVELS.contains(logLevel.asText()))) {
            throw new McpProtocolException(400, -32602, "_meta.io.modelcontextprotocol/logLevel is invalid", id);
        }
    }

    private static JsonNode validateCapabilityObject(JsonNode parent, String field, JsonNode id)
            throws McpProtocolException {
        return validateCapabilityObject(parent, field, id, "_meta.io.modelcontextprotocol/clientCapabilities");
    }

    private static JsonNode validateCapabilityObject(JsonNode parent, String field, JsonNode id, String parentPath)
            throws McpProtocolException {
        JsonNode value = parent.get(field);
        if (value == null) return null;
        if (!value.isObject()) {
            throw new McpProtocolException(400, -32602, parentPath + "." + field + " must be an object", id);
        }
        return value;
    }

    private static void validateCapabilityMap(
            JsonNode capabilities, String field, JsonNode id, boolean requirePrefixedKeys) throws McpProtocolException {
        JsonNode map = capabilities.get(field);
        if (map == null) return;
        if (!map.isObject()) {
            throw new McpProtocolException(
                    400,
                    -32602,
                    "_meta.io.modelcontextprotocol/clientCapabilities." + field + " must be an object",
                    id);
        }
        java.util.Iterator<Map.Entry<String, JsonNode>> fields =
                map.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (requirePrefixedKeys && !McpMetadataSemantics.validExtensionIdentifier(entry.getKey())) {
                throw new McpProtocolException(
                        400,
                        -32602,
                        "_meta.io.modelcontextprotocol/clientCapabilities.extensions keys must use a valid prefix",
                        id);
            }
            if (entry.getValue() == null || !entry.getValue().isObject()) {
                throw new McpProtocolException(
                        400,
                        -32602,
                        "_meta.io.modelcontextprotocol/clientCapabilities." + field + " values must be objects",
                        id);
            }
        }
    }

    private static void validateMetaKeys(JsonNode meta, JsonNode id) throws McpProtocolException {
        if (!McpMetadataSemantics.validMetaObject(meta)) {
            throw new McpProtocolException(400, -32602, "Request _meta contains an invalid key", id);
        }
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
                int quality = acceptQuality(token);
                if (quality < 0) return false;
                if (quality == 0) continue;
                int semicolon = token.indexOf(';');
                String mediaType = (semicolon < 0 ? token : token.substring(0, semicolon))
                        .trim()
                        .toLowerCase(Locale.ROOT);
                if ("application/json".equals(mediaType)) json = true;
                if ("text/event-stream".equals(mediaType)) sse = true;
            }
        }
        return json && sse;
    }

    /** Returns -1 for malformed syntax, 0 for q=0, and 1 for a positive/default quality. */
    private static int acceptQuality(String token) {
        List<String> sections = splitOutsideQuotes(token, ';');
        if (sections == null
                || sections.isEmpty()
                || !validMediaRange(sections.getFirst().trim())) return -1;
        Set<String> parameterNames = new HashSet<>();
        String quality = null;
        for (int i = 1; i < sections.size(); i++) {
            String parameter = sections.get(i).trim();
            if (parameter.isEmpty()) return -1;
            int equals = parameter.indexOf('=');
            if (equals <= 0) return -1;
            String name = parameter.substring(0, equals).trim();
            if (!token(name)) return -1;
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (!parameterNames.add(lowerName)) return -1;
            String value = parameter.substring(equals + 1).trim();
            if (!parameterValue(value)) return -1;
            if (!"q".equals(lowerName)) continue;
            if (value.startsWith("\"") || !validQValue(value)) return -1;
            quality = value;
        }
        if (quality == null || quality.charAt(0) == '1') return 1;
        for (int i = 1; i < quality.length(); i++) {
            char ch = quality.charAt(i);
            if (ch >= '1' && ch <= '9') return 1;
        }
        return 0;
    }

    private static boolean validMediaRange(String value) {
        int slash = value.indexOf('/');
        if (slash <= 0 || slash != value.lastIndexOf('/') || slash == value.length() - 1) return false;
        String type = value.substring(0, slash);
        String subtype = value.substring(slash + 1);
        if ("*".equals(type)) return "*".equals(subtype);
        return token(type) && ("*".equals(subtype) || token(subtype));
    }

    private static boolean parameterValue(String value) {
        if (value.isEmpty()) return false;
        if (value.charAt(0) != '"') return token(value);
        if (value.length() < 2 || value.charAt(value.length() - 1) != '"') return false;
        boolean escaped = false;
        for (int i = 1; i < value.length() - 1; i++) {
            char ch = value.charAt(i);
            if (escaped) {
                if (!quotedPairChar(ch)) return false;
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (!quotedTextChar(ch)) return false;
        }
        return !escaped;
    }

    private static boolean validQValue(String value) {
        return value.matches("(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)");
    }

    private static boolean token(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) if (!tokenChar(value.charAt(i))) return false;
        return true;
    }

    private static boolean tokenChar(char ch) {
        return (ch >= '0' && ch <= '9')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || switch (ch) {
                    case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true;
                    default -> false;
                };
    }

    private static boolean quotedTextChar(char ch) {
        return ch == '\t' || ch == ' ' || ch == '!' || (ch >= '#' && ch <= '[') || (ch >= ']' && ch <= '~');
    }

    private static boolean quotedPairChar(char ch) {
        return ch == '\t' || ch == ' ' || (ch >= '!' && ch <= '~');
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
