package icu.funkye.clever.mcp;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Shared 2026-07-28 polymorphic-result and multi-round-trip request semantics. */
public final class McpResultSemantics {
    public static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;
    private static final Set<String> INPUT_REQUIRED_METHODS = Set.of("tools/call", "prompts/get", "resources/read");
    private static final Set<String> EMBEDDED_INPUT_METHODS =
            Set.of("elicitation/create", "sampling/createMessage", "roots/list");
    private static final Set<String> SAMPLING_CONTEXT_VALUES = Set.of("none", "thisServer", "allServers");
    private static final Set<String> TASK_STATUSES =
            Set.of("working", "input_required", "completed", "failed", "cancelled");
    private static final String TASKS_EXTENSION_ID = "io.modelcontextprotocol/tasks";
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private McpResultSemantics() {}

    /** Validate the optional result _meta container and its MCP metadata keys. */
    public static void validateResultMeta(JsonNode result) throws McpServiceException {
        if (result == null || !result.isObject()) return;
        JsonNode meta = result.get("_meta");
        if (meta == null) return;
        if (!McpMetadataSemantics.validMetaObject(meta)) {
            throw new McpServiceException(-32603, "MCP result _meta is invalid");
        }
        JsonNode serverInfo = meta.get("io.modelcontextprotocol/serverInfo");
        if (serverInfo != null) {
            validateImplementation(serverInfo, "MCP result _meta.io.modelcontextprotocol/serverInfo");
        }
    }

    /** Enforce MCP 2026-07-28 cache hint shape for cacheable methods. */
    public static void validateCacheableResult(String method, JsonNode result) throws McpServiceException {
        if (!isCacheableMethod(method)
                || result == null
                || !"complete".equals(result.path("resultType").asString(""))) return;
        if (!result.isObject()) {
            throw new McpServiceException(-32603, "Upstream cacheable MCP result must be an object");
        }
        JsonNode ttlMs = result.get("ttlMs");
        if (ttlMs == null
                || !ttlMs.isIntegralNumber()
                || ttlMs.bigIntegerValue().signum() < 0) {
            throw new McpServiceException(-32603, "Upstream cacheable MCP result ttlMs must be a non-negative integer");
        }
        JsonNode cacheScope = result.get("cacheScope");
        if (cacheScope == null
                || !cacheScope.isTextual()
                || !("private".equals(cacheScope.asText()) || "public".equals(cacheScope.asText()))) {
            throw new McpServiceException(-32603, "Upstream cacheable MCP result cacheScope must be private or public");
        }
    }

    /** Validate required top-level fields for successful core 2026-07-28 results. */
    public static void validateCompleteResultShape(String method, JsonNode result) throws McpServiceException {
        if (result == null
                || !result.isObject()
                || !"complete".equals(result.path("resultType").asString(""))) return;
        switch (method) {
            case "tools/list" -> {
                requireArray(result, "tools", method);
                validateTools(result.get("tools"));
                validateOptionalCursor(result, method);
            }
            case "prompts/list" -> {
                requireArray(result, "prompts", method);
                validatePrompts(result.get("prompts"));
                validateOptionalCursor(result, method);
            }
            case "resources/list" -> {
                requireArray(result, "resources", method);
                validateResources(result.get("resources"));
                validateOptionalCursor(result, method);
            }
            case "resources/templates/list" -> {
                requireArray(result, "resourceTemplates", method);
                validateResourceTemplates(result.get("resourceTemplates"));
                validateOptionalCursor(result, method);
            }
            case "resources/read" -> {
                requireArray(result, "contents", method);
                validateResourceContents(result.get("contents"));
            }
            case "prompts/get" -> {
                requireOptionalTextual(result, "description", "prompts/get result");
                requireArray(result, "messages", method);
                validatePromptMessages(result.get("messages"));
            }
            case "tools/call" -> {
                requireArray(result, "content", method);
                validateContentBlocks(result.get("content"), "tools/call");
                JsonNode isError = result.get("isError");
                if (isError != null && !isError.isBoolean()) {
                    throw invalidCompleteResult(method, "isError must be boolean");
                }
            }
            case "server/discover" -> {
                requireArray(result, "supportedVersions", method);
                JsonNode capabilities = result.get("capabilities");
                validateServerCapabilities(capabilities);
                for (JsonNode version : result.path("supportedVersions")) {
                    if (!version.isTextual()) {
                        throw invalidCompleteResult(method, "supportedVersions must contain strings");
                    }
                }
                requireOptionalTextual(result, "instructions", "server/discover result");
            }
            case "tasks/get" -> validateTaskState(result, false);
            case "tasks/update", "tasks/cancel" -> validateEmptyTaskAcknowledgement(method, result);
            default -> {
                // Other extension methods own their result grammar.
            }
        }
    }

    /** Validate a result discriminator and method-specific shape before it crosses an MCP boundary. */
    public static void validateMethodResultShape(String method, JsonNode result) throws McpServiceException {
        if (result == null || !result.isObject() || !result.path("resultType").isTextual()) {
            throw new McpServiceException(-32603, "MCP 2026-07-28 result has no resultType");
        }
        String resultType = result.path("resultType").asText();
        if ("input_required".equals(resultType)) {
            validateInputRequiredResult(method, result);
            return;
        }
        if ("complete".equals(resultType)) {
            validateCompleteResultShape(method, result);
            return;
        }
        if ("task".equals(resultType) && "tools/call".equals(method)) {
            validateTaskState(result, true);
            return;
        }
        throw new McpServiceException(-32603, "MCP resultType is invalid for " + method);
    }

    /**
     * Validate the Tasks extension task state. This is shared by tools/call CreateTaskResult,
     * tasks/get, task persistence, and subscription notification production.
     */
    public static void validateTaskState(JsonNode task, boolean createResult) throws McpServiceException {
        if (task == null || !task.isObject()) {
            throw new McpServiceException(-32603, "Task result must be an object");
        }
        String expectedResultType = createResult ? "task" : "complete";
        if (!expectedResultType.equals(task.path("resultType").asString(""))) {
            throw new McpServiceException(-32603, "Task result must use resultType=" + expectedResultType);
        }

        JsonNode taskId = task.get("taskId");
        if (taskId == null || !taskId.isTextual() || taskId.asText().isBlank()) {
            throw new McpServiceException(-32603, "Task has invalid taskId");
        }
        JsonNode statusNode = task.get("status");
        if (statusNode == null || !statusNode.isTextual() || !TASK_STATUSES.contains(statusNode.asText())) {
            throw new McpServiceException(-32603, "Task has invalid status");
        }
        requireTaskTimestamp(task, "createdAt");
        requireTaskTimestamp(task, "lastUpdatedAt");

        JsonNode ttlMs = task.get("ttlMs");
        if (ttlMs == null) {
            throw new McpServiceException(-32603, "Task has no ttlMs");
        }
        if (!ttlMs.isNull()
                && (!ttlMs.isIntegralNumber()
                        || !ttlMs.canConvertToLong()
                        || ttlMs.asLong() < 0
                        || ttlMs.asLong() > MAX_SAFE_INTEGER)) {
            throw new McpServiceException(-32603, "Task ttlMs must be a non-negative safe integer or null");
        }

        JsonNode pollIntervalMs = task.get("pollIntervalMs");
        if (pollIntervalMs != null
                && (!pollIntervalMs.isIntegralNumber()
                        || !pollIntervalMs.canConvertToLong()
                        || pollIntervalMs.asLong() < 0
                        || pollIntervalMs.asLong() > MAX_SAFE_INTEGER)) {
            throw new McpServiceException(-32603, "Task pollIntervalMs must be a non-negative safe integer");
        }
        JsonNode statusMessage = task.get("statusMessage");
        if (statusMessage != null && !statusMessage.isTextual()) {
            throw new McpServiceException(-32603, "Task statusMessage must be a string");
        }

        // CreateTaskResult contains only the base Task shape. Status-specific payloads are required by
        // DetailedTask on tasks/get / notifications/tasks, not by the initial task handle.
        if (createResult) return;

        switch (statusNode.asText()) {
            case "input_required" -> validateTaskInputRequests(task.get("inputRequests"));
            case "completed" -> {
                JsonNode completedResult = task.get("result");
                if (completedResult == null || !completedResult.isObject()) {
                    throw new McpServiceException(-32603, "completed task must include object result");
                }
                JsonNode content = completedResult.get("content");
                if (content == null || !content.isArray()) {
                    throw new McpServiceException(-32603, "completed task result must contain tool content array");
                }
                validateContentBlocks(content, "completed task result");
                JsonNode isError = completedResult.get("isError");
                if (isError != null && !isError.isBoolean()) {
                    throw new McpServiceException(-32603, "completed task result isError must be boolean");
                }
            }
            case "failed" -> {
                JsonNode error = task.get("error");
                if (error == null
                        || !error.isObject()
                        || !error.path("code").isIntegralNumber()
                        || !error.path("message").isTextual()) {
                    throw new McpServiceException(-32603, "failed task must include a valid JSON-RPC error");
                }
            }
            default -> {
                // working/cancelled have no additional required payload.
            }
        }
    }

    private static void validateServerCapabilities(JsonNode capabilities) throws McpServiceException {
        if (capabilities == null || !capabilities.isObject()) {
            throw invalidCompleteResult("server/discover", "capabilities must be an object");
        }
        validateCapabilityObject(capabilities, "logging", "server/discover");
        validateCapabilityObject(capabilities, "completions", "server/discover");
        validateListChangedCapability(capabilities, "prompts");
        validateListChangedCapability(capabilities, "tools");

        JsonNode resources = capabilities.get("resources");
        if (resources != null) {
            if (!resources.isObject()) {
                throw invalidCompleteResult("server/discover", "capabilities.resources must be an object");
            }
            requireOptionalBoolean(resources, "subscribe", "capabilities.resources");
            requireOptionalBoolean(resources, "listChanged", "capabilities.resources");
        }

        validateCapabilityMap(capabilities, "experimental", false);
        validateCapabilityMap(capabilities, "extensions", true);
        JsonNode extensions = capabilities.get("extensions");
        JsonNode tasks = extensions != null && extensions.isObject() ? extensions.get(TASKS_EXTENSION_ID) : null;
        if (tasks != null && (!tasks.isObject() || !tasks.isEmpty())) {
            throw invalidCompleteResult(
                    "server/discover", "capabilities.extensions." + TASKS_EXTENSION_ID + " must be an empty object");
        }
    }

    private static void validateCapabilityObject(JsonNode capabilities, String field, String method)
            throws McpServiceException {
        JsonNode value = capabilities.get(field);
        if (value != null && !value.isObject()) {
            throw invalidCompleteResult(method, "capabilities." + field + " must be an object");
        }
    }

    private static void validateListChangedCapability(JsonNode capabilities, String field) throws McpServiceException {
        JsonNode value = capabilities.get(field);
        if (value == null) return;
        if (!value.isObject()) {
            throw invalidCompleteResult("server/discover", "capabilities." + field + " must be an object");
        }
        requireOptionalBoolean(value, "listChanged", "capabilities." + field);
    }

    private static void validateCapabilityMap(JsonNode capabilities, String field, boolean requirePrefix)
            throws McpServiceException {
        JsonNode value = capabilities.get(field);
        if (value == null) return;
        if (!value.isObject()) {
            throw invalidCompleteResult("server/discover", "capabilities." + field + " must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> entries = value.properties().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            if (requirePrefix && !McpMetadataSemantics.validExtensionIdentifier(entry.getKey())) {
                throw invalidCompleteResult(
                        "server/discover", "capabilities.extensions contains an invalid extension identifier");
            }
            if (entry.getValue() == null || !entry.getValue().isObject()) {
                throw invalidCompleteResult("server/discover", "capabilities." + field + " values must be objects");
            }
        }
    }

    private static void requireOptionalBoolean(JsonNode object, String field, String context)
            throws McpServiceException {
        JsonNode value = object.get(field);
        if (value != null && !value.isBoolean()) {
            throw invalidCompleteResult("server/discover", context + "." + field + " must be boolean");
        }
    }

    private static void validateTools(JsonNode tools) throws McpServiceException {
        for (JsonNode tool : tools) validateToolDescriptor(tool);
    }

    /**
     * Validate one released MCP Tool descriptor. Management/import code reuses this before persistence so a
     * malformed locally-authored Tool cannot poison the entire tools/list result after it has reached storage.
     */
    public static void validateToolDescriptor(JsonNode tool) throws McpServiceException {
        if (tool == null || !tool.isObject()) {
            throw invalidCompleteResult("tools/list", "tools entries must be objects");
        }
        requireTextual(tool, "name", "MCP tool");
        JsonNode inputSchema = tool.get("inputSchema");
        if (inputSchema == null
                || !inputSchema.isObject()
                || !inputSchema.path("type").isTextual()
                || !"object".equals(inputSchema.path("type").asText())) {
            throw invalidCompleteResult(
                    "tools/list", "tool inputSchema must be a JSON Schema object with root type=object");
        }
        requireOptionalTextual(inputSchema, "$schema", "MCP tool inputSchema");
        JsonNode outputSchema = tool.get("outputSchema");
        if (outputSchema != null) {
            if (!outputSchema.isObject()) {
                throw invalidCompleteResult("tools/list", "tool outputSchema must be a JSON Schema object");
            }
            requireOptionalTextual(outputSchema, "$schema", "MCP tool outputSchema");
        }
        requireOptionalTextual(tool, "title", "MCP tool");
        requireOptionalTextual(tool, "description", "MCP tool");
        validateToolAnnotations(tool.get("annotations"));
        validateIcons(tool, "MCP tool");
        validateOptionalMeta(tool);
        if (!McpHeaderCodec.validToolDefinition(tool)) {
            throw invalidCompleteResult("tools/list", "tool inputSchema contains invalid x-mcp-header metadata");
        }
    }

    private static void validatePrompts(JsonNode prompts) throws McpServiceException {
        for (JsonNode prompt : prompts) validatePromptDescriptor(prompt);
    }

    /** Validate one released MCP Prompt descriptor before it reaches a list result or durable local storage. */
    public static void validatePromptDescriptor(JsonNode prompt) throws McpServiceException {
        if (prompt == null || !prompt.isObject()) {
            throw invalidCompleteResult("prompts/list", "prompts entries must be objects");
        }
        requireTextual(prompt, "name", "MCP prompt");
        requireOptionalTextual(prompt, "title", "MCP prompt");
        requireOptionalTextual(prompt, "description", "MCP prompt");
        validateIcons(prompt, "MCP prompt");
        validateOptionalMeta(prompt);
        JsonNode arguments = prompt.get("arguments");
        if (arguments == null) return;
        if (!arguments.isArray()) {
            throw invalidCompleteResult("prompts/list", "prompt arguments must be an array");
        }
        for (JsonNode argument : arguments) {
            if (argument == null || !argument.isObject()) {
                throw invalidCompleteResult("prompts/list", "prompt arguments entries must be objects");
            }
            requireTextual(argument, "name", "MCP prompt argument");
            requireOptionalTextual(argument, "title", "MCP prompt argument");
            requireOptionalTextual(argument, "description", "MCP prompt argument");
            JsonNode required = argument.get("required");
            if (required != null && !required.isBoolean()) {
                throw invalidCompleteResult("prompts/list", "prompt argument required must be boolean");
            }
        }
    }

    private static void validateResources(JsonNode resources) throws McpServiceException {
        for (JsonNode resource : resources) validateResourceDescriptor(resource);
    }

    /** Validate one released MCP Resource descriptor before it reaches a list result or durable local storage. */
    public static void validateResourceDescriptor(JsonNode resource) throws McpServiceException {
        validateResourceDescriptor(resource, "resources/list");
    }

    private static void validateResourceDescriptor(JsonNode resource, String method) throws McpServiceException {
        if (resource == null || !resource.isObject()) {
            throw invalidCompleteResult(method, "resource entries must be objects");
        }
        requireUri(resource, "uri", "MCP resource");
        requireTextual(resource, "name", "MCP resource");
        requireOptionalTextual(resource, "title", "MCP resource");
        requireOptionalTextual(resource, "description", "MCP resource");
        requireOptionalTextual(resource, "mimeType", "MCP resource");
        JsonNode size = resource.get("size");
        if (size != null && !size.isIntegralNumber()) {
            throw invalidCompleteResult(method, "resource size must be an integer");
        }
        validateAnnotations(resource.get("annotations"), "MCP resource annotations");
        validateIcons(resource, "MCP resource");
        validateOptionalMeta(resource);
    }

    private static void validateResourceTemplates(JsonNode templates) throws McpServiceException {
        for (JsonNode template : templates) {
            if (template == null || !template.isObject()) {
                throw invalidCompleteResult("resources/templates/list", "resourceTemplates entries must be objects");
            }
            requireTextual(template, "uriTemplate", "MCP resource template");
            requireTextual(template, "name", "MCP resource template");
            requireOptionalTextual(template, "title", "MCP resource template");
            requireOptionalTextual(template, "description", "MCP resource template");
            requireOptionalTextual(template, "mimeType", "MCP resource template");
            validateAnnotations(template.get("annotations"), "MCP resource template annotations");
            validateIcons(template, "MCP resource template");
            validateOptionalMeta(template);
        }
    }

    /** Validate ResourceContents[] using the released 2026-07-28 anyOf semantics. */
    public static void validateResourceContents(JsonNode contents) throws McpServiceException {
        if (contents == null || !contents.isArray()) {
            throw new McpServiceException(-32603, "MCP resource contents must be an array");
        }
        for (JsonNode content : contents) {
            validateResourceContent(content);
        }
    }

    private static void validateResourceContent(JsonNode content) throws McpServiceException {
        if (content == null || !content.isObject()) {
            throw new McpServiceException(-32603, "MCP resource content must be an object");
        }
        requireUri(content, "uri", "MCP resource content");
        JsonNode mimeType = content.get("mimeType");
        if (mimeType != null && !mimeType.isTextual()) {
            throw new McpServiceException(-32603, "MCP resource content mimeType must be a string");
        }
        validateOptionalMeta(content);

        JsonNode text = content.get("text");
        JsonNode blob = content.get("blob");
        boolean hasText = text != null && !text.isNull();
        boolean hasBlob = blob != null && !blob.isNull();
        if (!hasText && !hasBlob) {
            throw new McpServiceException(-32603, "MCP resource content must contain text or blob");
        }
        if (hasText && !text.isTextual()) {
            throw new McpServiceException(-32603, "MCP resource content text must be a string");
        }
        if (hasBlob && !blob.isTextual()) {
            throw new McpServiceException(-32603, "MCP resource content blob must be a string");
        }
    }

    private static void validatePromptMessages(JsonNode messages) throws McpServiceException {
        for (JsonNode message : messages) {
            if (message == null || !message.isObject()) {
                throw new McpServiceException(-32603, "MCP prompt message must be an object");
            }
            JsonNode role = message.get("role");
            if (role == null
                    || !role.isTextual()
                    || !("user".equals(role.asText()) || "assistant".equals(role.asText()))) {
                throw new McpServiceException(-32603, "MCP prompt message role must be user or assistant");
            }
            JsonNode content = message.get("content");
            validateContentBlock(content, "prompt message content");
        }
    }

    private static void validateContentBlocks(JsonNode contents, String context) throws McpServiceException {
        if (contents == null || !contents.isArray()) {
            throw new McpServiceException(-32603, context + " content must be an array");
        }
        for (JsonNode content : contents) {
            validateContentBlock(content, context + " content");
        }
    }

    private static void validateContentBlock(JsonNode content, String context) throws McpServiceException {
        if (content == null || !content.isObject()) {
            throw new McpServiceException(-32603, context + " block must be an object");
        }
        JsonNode type = content.get("type");
        if (type == null || !type.isTextual()) {
            throw new McpServiceException(-32603, context + " block type is required");
        }
        validateAnnotations(content.get("annotations"), context + " annotations");
        validateOptionalMeta(content);
        switch (type.asText()) {
            case "text" -> requireTextual(content, "text", context + " text block");
            case "image", "audio" -> {
                requireTextual(content, "data", context + " " + type.asText() + " block");
                requireTextual(content, "mimeType", context + " " + type.asText() + " block");
            }
            case "resource_link" -> {
                requireUri(content, "uri", context + " resource_link block");
                requireTextual(content, "name", context + " resource_link block");
                requireOptionalTextual(content, "title", context + " resource_link block");
                requireOptionalTextual(content, "description", context + " resource_link block");
                requireOptionalTextual(content, "mimeType", context + " resource_link block");
                validateIcons(content, context + " resource_link block");
                JsonNode size = content.get("size");
                if (size != null && !size.isIntegralNumber()) {
                    throw new McpServiceException(-32603, context + " resource_link block size must be an integer");
                }
            }
            case "resource" -> {
                JsonNode resource = content.get("resource");
                if (resource == null || !resource.isObject()) {
                    throw new McpServiceException(-32603, context + " resource block resource must be an object");
                }
                validateResourceContent(resource);
            }
            default -> throw new McpServiceException(-32603, context + " block has unsupported type " + type.asText());
        }
    }

    public static void validateImplementation(JsonNode value, String context) throws McpServiceException {
        if (value == null || !value.isObject()) {
            throw new McpServiceException(-32603, context + " must be an object");
        }
        requireTextual(value, "name", context);
        requireTextual(value, "version", context);
        requireOptionalTextual(value, "title", context);
        requireOptionalTextual(value, "description", context);
        JsonNode websiteUrl = value.get("websiteUrl");
        if (websiteUrl != null) {
            requireUri(value, "websiteUrl", context);
        }
        validateIcons(value, context);
    }

    private static void validateToolAnnotations(JsonNode annotations) throws McpServiceException {
        if (annotations == null) return;
        if (!annotations.isObject()) {
            throw invalidCompleteResult("tools/list", "tool annotations must be an object");
        }
        requireOptionalTextual(annotations, "title", "MCP tool annotations");
        for (String field : java.util.List.of("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")) {
            JsonNode value = annotations.get(field);
            if (value != null && !value.isBoolean()) {
                throw invalidCompleteResult("tools/list", "tool annotations." + field + " must be boolean");
            }
        }
    }

    private static void validateAnnotations(JsonNode annotations, String context) throws McpServiceException {
        if (annotations == null) return;
        if (!annotations.isObject()) {
            throw new McpServiceException(-32603, context + " must be an object");
        }
        JsonNode audience = annotations.get("audience");
        if (audience != null) {
            if (!audience.isArray()) {
                throw new McpServiceException(-32603, context + ".audience must be an array");
            }
            for (JsonNode role : audience) {
                if (!role.isTextual() || !("user".equals(role.asText()) || "assistant".equals(role.asText()))) {
                    throw new McpServiceException(-32603, context + ".audience entries must be user or assistant");
                }
            }
        }
        JsonNode priority = annotations.get("priority");
        if (priority != null) {
            if (!priority.isNumber()
                    || priority.decimalValue().compareTo(java.math.BigDecimal.ZERO) < 0
                    || priority.decimalValue().compareTo(java.math.BigDecimal.ONE) > 0) {
                throw new McpServiceException(-32603, context + ".priority must be a number between 0 and 1");
            }
        }
        requireOptionalTextual(annotations, "lastModified", context);
    }

    private static void validateIcons(JsonNode object, String context) throws McpServiceException {
        JsonNode icons = object.get("icons");
        if (icons == null) return;
        if (!icons.isArray()) {
            throw new McpServiceException(-32603, context + " icons must be an array");
        }
        for (JsonNode icon : icons) {
            if (icon == null || !icon.isObject()) {
                throw new McpServiceException(-32603, context + " icons entries must be objects");
            }
            requireUri(icon, "src", context + " icon");
            requireOptionalTextual(icon, "mimeType", context + " icon");
            JsonNode sizes = icon.get("sizes");
            if (sizes != null) {
                if (!sizes.isArray()) {
                    throw new McpServiceException(-32603, context + " icon sizes must be an array");
                }
                for (JsonNode size : sizes) {
                    if (!size.isTextual()) {
                        throw new McpServiceException(-32603, context + " icon sizes entries must be strings");
                    }
                }
            }
            JsonNode theme = icon.get("theme");
            if (theme != null
                    && (!theme.isTextual() || !("light".equals(theme.asText()) || "dark".equals(theme.asText())))) {
                throw new McpServiceException(-32603, context + " icon theme must be light or dark");
            }
        }
    }

    private static void validateOptionalMeta(JsonNode object) throws McpServiceException {
        JsonNode meta = object.get("_meta");
        if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) {
            throw new McpServiceException(-32603, "MCP content _meta is invalid");
        }
    }

    private static void requireUri(JsonNode object, String field, String context) throws McpServiceException {
        JsonNode value = object.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new McpServiceException(-32603, context + " " + field + " must be a URI string");
        }
        try {
            URI uri = new URI(value.asText());
            if (!uri.isAbsolute()) {
                throw new McpServiceException(-32603, context + " " + field + " must be an absolute URI");
            }
        } catch (java.net.URISyntaxException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:623", e);
            throw new McpServiceException(-32603, context + " " + field + " must be a valid URI");
        }
    }

    private static void requireTextual(JsonNode object, String field, String context) throws McpServiceException {
        JsonNode value = object.get(field);
        if (value == null || !value.isTextual()) {
            throw new McpServiceException(-32603, context + " " + field + " must be a string");
        }
    }

    private static void requireOptionalTextual(JsonNode object, String field, String context)
            throws McpServiceException {
        JsonNode value = object.get(field);
        if (value != null && !value.isTextual()) {
            throw new McpServiceException(-32603, context + " " + field + " must be a string");
        }
    }

    private static void validateEmptyTaskAcknowledgement(String method, JsonNode result) throws McpServiceException {
        Iterator<String> fields = result.propertyNames().iterator();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!"resultType".equals(field) && !"_meta".equals(field)) {
                throw invalidCompleteResult(method, "success acknowledgement must be empty");
            }
        }
    }

    private static void requireTaskTimestamp(JsonNode task, String field) throws McpServiceException {
        JsonNode value = task.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new McpServiceException(-32603, "Task has invalid " + field);
        }
        try {
            Instant.parse(value.asText());
        } catch (DateTimeParseException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:662", e);
            throw new McpServiceException(-32603, "Task " + field + " must be an ISO-8601 instant");
        }
    }

    private static void requireArray(JsonNode result, String field, String method) throws McpServiceException {
        JsonNode value = result.get(field);
        if (value == null || !value.isArray()) {
            throw invalidCompleteResult(method, field + " must be an array");
        }
    }

    private static void validateOptionalCursor(JsonNode result, String method) throws McpServiceException {
        JsonNode cursor = result.get("nextCursor");
        if (cursor != null && !cursor.isTextual()) {
            throw invalidCompleteResult(method, "nextCursor must be a string");
        }
    }

    private static McpServiceException invalidCompleteResult(String method, String detail) {
        return new McpServiceException(-32603, "MCP result for " + method + " is invalid: " + detail);
    }

    private static boolean isCacheableMethod(String method) {
        return "server/discover".equals(method)
                || "tools/list".equals(method)
                || "prompts/list".equals(method)
                || "resources/list".equals(method)
                || "resources/templates/list".equals(method)
                || "resources/read".equals(method);
    }

    public static boolean isInputRequired(JsonNode result) {
        return result != null
                && result.isObject()
                && "input_required".equals(result.path("resultType").asString(""));
    }

    /**
     * Validate the generic MRTR envelope without interpreting requestState or the embedded request payloads.
     * Embedded payload contents remain opaque to Clever; capability closure is enforced separately at the final
     * server response seam before an input_required result is exposed to the caller.
     */
    public static void validateInputRequiredResult(String method, JsonNode result) throws McpServiceException {
        if (!isInputRequired(result)) {
            throw invalidResult("result is not input_required");
        }
        if (!INPUT_REQUIRED_METHODS.contains(method)) {
            throw invalidResult("input_required is not valid for " + method);
        }

        JsonNode inputRequests = result.get("inputRequests");
        JsonNode requestState = result.get("requestState");
        boolean hasRequests = inputRequests != null;
        boolean hasState = requestState != null;

        if (hasRequests) {
            validateInputRequests(inputRequests, false);
        }
        if (hasState && !requestState.isTextual()) {
            throw invalidResult("requestState must be an opaque string");
        }
        if (!hasRequests && !hasState) {
            throw invalidResult("input_required requires inputRequests or requestState");
        }
    }

    /** Validate task inputRequests using the same embedded-request grammar as MRTR. */
    public static void validateTaskInputRequests(JsonNode inputRequests) throws McpServiceException {
        validateInputRequests(inputRequests, true);
    }

    private static void validateInputRequests(JsonNode inputRequests, boolean taskContext) throws McpServiceException {
        if (inputRequests == null || !inputRequests.isObject()) {
            throw inputRequestError(taskContext, "inputRequests must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields =
                inputRequests.properties().iterator();
        while (fields.hasNext()) {
            JsonNode request = fields.next().getValue();
            if (request == null || !request.isObject()) {
                throw inputRequestError(taskContext, "inputRequests entries must be request objects");
            }
            JsonNode embeddedMethod = request.get("method");
            if (embeddedMethod == null
                    || !embeddedMethod.isTextual()
                    || !EMBEDDED_INPUT_METHODS.contains(embeddedMethod.asText())) {
                throw inputRequestError(taskContext, "inputRequests contains an unsupported request method");
            }
            JsonNode params = request.get("params");
            if (params != null && !params.isObject()) {
                throw inputRequestError(taskContext, "inputRequests request params must be an object when present");
            }
            validateEmbeddedInputRequest(embeddedMethod.asText(), params, taskContext);
        }
    }

    private static void validateEmbeddedInputRequest(String method, JsonNode params, boolean taskContext)
            throws McpServiceException {
        switch (method) {
            case "roots/list" -> {
                // The request has no required params. Preserve extension params, but any declared _meta
                // still uses the shared MCP metadata key grammar.
                JsonNode meta = params == null ? null : params.get("_meta");
                if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) {
                    throw inputRequestError(taskContext, "roots/list params._meta is invalid");
                }
            }
            case "sampling/createMessage" -> validateSamplingRequest(params, taskContext);
            case "elicitation/create" -> validateElicitationRequest(params, taskContext);
            default -> throw inputRequestError(taskContext, "inputRequests contains an unsupported request method");
        }
    }

    private static void validateSamplingRequest(JsonNode params, boolean taskContext) throws McpServiceException {
        if (params == null || !params.isObject()) {
            throw inputRequestError(taskContext, "sampling/createMessage requires object params");
        }
        JsonNode messages = params.get("messages");
        JsonNode maxTokens = params.get("maxTokens");
        if (messages == null || !messages.isArray()) {
            throw inputRequestError(taskContext, "sampling/createMessage messages must be an array");
        }
        for (JsonNode message : messages) {
            validateSamplingMessage(message, taskContext);
        }
        if (maxTokens == null || !maxTokens.isIntegralNumber()) {
            throw inputRequestError(taskContext, "sampling/createMessage maxTokens must be an integer");
        }

        JsonNode includeContext = params.get("includeContext");
        if (includeContext != null
                && (!includeContext.isTextual() || !SAMPLING_CONTEXT_VALUES.contains(includeContext.asText()))) {
            throw inputRequestError(taskContext, "sampling/createMessage includeContext is invalid");
        }
        requireTypeIfPresent(
                params, "metadata", JsonNode::isObject, "an object", taskContext, "sampling/createMessage");
        requireTypeIfPresent(
                params, "systemPrompt", JsonNode::isTextual, "a string", taskContext, "sampling/createMessage");
        requireTypeIfPresent(
                params, "temperature", JsonNode::isNumber, "a number", taskContext, "sampling/createMessage");

        JsonNode modelPreferences = params.get("modelPreferences");
        if (modelPreferences != null) {
            validateModelPreferences(modelPreferences, taskContext);
        }

        JsonNode tools = params.get("tools");
        if (tools != null) {
            if (!tools.isArray()) {
                throw inputRequestError(taskContext, "sampling/createMessage tools must be an array");
            }
            for (JsonNode tool : tools) {
                validateSamplingTool(tool, taskContext);
            }
        }

        JsonNode toolChoice = params.get("toolChoice");
        if (toolChoice != null) {
            if (!toolChoice.isObject()) {
                throw inputRequestError(taskContext, "sampling/createMessage toolChoice must be an object");
            }
            JsonNode mode = toolChoice.get("mode");
            if (mode != null
                    && (!mode.isTextual()
                            || !(("auto".equals(mode.asText()))
                                    || "required".equals(mode.asText())
                                    || "none".equals(mode.asText())))) {
                throw inputRequestError(taskContext, "sampling/createMessage toolChoice.mode is invalid");
            }
        }

        JsonNode stopSequences = params.get("stopSequences");
        if (stopSequences != null) {
            if (!stopSequences.isArray()) {
                throw inputRequestError(taskContext, "sampling/createMessage stopSequences must be an array");
            }
            for (JsonNode value : stopSequences) {
                if (!value.isTextual()) {
                    throw inputRequestError(taskContext, "sampling/createMessage stopSequences must contain strings");
                }
            }
        }
    }

    private static void validateSamplingMessage(JsonNode message, boolean taskContext) throws McpServiceException {
        if (message == null || !message.isObject()) {
            throw inputRequestError(taskContext, "sampling/createMessage messages entries must be objects");
        }
        JsonNode role = message.get("role");
        if (role == null || !role.isTextual() || !("user".equals(role.asText()) || "assistant".equals(role.asText()))) {
            throw inputRequestError(taskContext, "sampling/createMessage message role must be user or assistant");
        }
        JsonNode meta = message.get("_meta");
        if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) {
            throw inputRequestError(taskContext, "sampling/createMessage message _meta is invalid");
        }
        JsonNode content = message.get("content");
        if (content == null) {
            throw inputRequestError(taskContext, "sampling/createMessage message content is required");
        }
        if (content.isArray()) {
            for (JsonNode block : content) validateSamplingContentBlock(block, taskContext);
        } else {
            validateSamplingContentBlock(content, taskContext);
        }
    }

    private static void validateSamplingContentBlock(JsonNode block, boolean taskContext) throws McpServiceException {
        if (block == null || !block.isObject() || !block.path("type").isTextual()) {
            throw inputRequestError(taskContext, "sampling/createMessage content block type is required");
        }
        String type = block.path("type").asText();
        switch (type) {
            case "text", "image", "audio" -> {
                try {
                    validateContentBlock(block, "sampling/createMessage");
                } catch (McpServiceException e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:881", e);
                    throw inputRequestError(taskContext, e.getMessage());
                }
            }
            case "tool_use" -> {
                if (!block.path("id").isTextual()
                        || !block.path("name").isTextual()
                        || !block.path("input").isObject()) {
                    throw inputRequestError(
                            taskContext, "sampling/createMessage tool_use requires string id/name and object input");
                }
                validateSamplingMeta(block.get("_meta"), taskContext, "tool_use");
            }
            case "tool_result" -> {
                if (!block.path("toolUseId").isTextual()) {
                    throw inputRequestError(
                            taskContext, "sampling/createMessage tool_result requires string toolUseId");
                }
                JsonNode content = block.get("content");
                if (content == null || !content.isArray()) {
                    throw inputRequestError(taskContext, "sampling/createMessage tool_result content must be an array");
                }
                try {
                    validateContentBlocks(content, "sampling/createMessage tool_result");
                } catch (McpServiceException e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:907", e);
                    throw inputRequestError(taskContext, e.getMessage());
                }
                JsonNode isError = block.get("isError");
                if (isError != null && !isError.isBoolean()) {
                    throw inputRequestError(taskContext, "sampling/createMessage tool_result isError must be boolean");
                }
                validateSamplingMeta(block.get("_meta"), taskContext, "tool_result");
                // structuredContent is intentionally unconstrained: the schema permits any JSON value.
            }
            default -> throw inputRequestError(taskContext, "sampling/createMessage content block type is unsupported");
        }
    }

    private static void validateSamplingMeta(JsonNode meta, boolean taskContext, String context)
            throws McpServiceException {
        if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) {
            throw inputRequestError(taskContext, "sampling/createMessage " + context + " _meta is invalid");
        }
    }

    private static void validateModelPreferences(JsonNode preferences, boolean taskContext) throws McpServiceException {
        if (!preferences.isObject()) {
            throw inputRequestError(taskContext, "sampling/createMessage modelPreferences must be an object");
        }
        JsonNode hints = preferences.get("hints");
        if (hints != null) {
            if (!hints.isArray()) {
                throw inputRequestError(taskContext, "sampling/createMessage modelPreferences.hints must be an array");
            }
            for (JsonNode hint : hints) {
                if (hint == null || !hint.isObject()) {
                    throw inputRequestError(
                            taskContext, "sampling/createMessage modelPreferences.hints entries must be objects");
                }
                JsonNode name = hint.get("name");
                if (name != null && !name.isTextual()) {
                    throw inputRequestError(
                            taskContext, "sampling/createMessage modelPreferences hint name must be a string");
                }
            }
        }
        for (String field : java.util.List.of("costPriority", "speedPriority", "intelligencePriority")) {
            JsonNode value = preferences.get(field);
            if (value != null
                    && (!value.isNumber()
                            || value.decimalValue().compareTo(java.math.BigDecimal.ZERO) < 0
                            || value.decimalValue().compareTo(java.math.BigDecimal.ONE) > 0)) {
                throw inputRequestError(
                        taskContext,
                        "sampling/createMessage modelPreferences." + field + " must be a number between 0 and 1");
            }
        }
    }

    private static void validateSamplingTool(JsonNode tool, boolean taskContext) throws McpServiceException {
        if (tool == null || !tool.isObject() || !tool.path("name").isTextual()) {
            throw inputRequestError(
                    taskContext, "sampling/createMessage tools entries must be tool objects with string name");
        }
        JsonNode inputSchema = tool.get("inputSchema");
        if (inputSchema == null
                || !inputSchema.isObject()
                || !inputSchema.path("type").isTextual()
                || !"object".equals(inputSchema.path("type").asText())) {
            throw inputRequestError(taskContext, "sampling/createMessage tool inputSchema must have root type=object");
        }
        requireEmbeddedOptionalString(inputSchema, "$schema", taskContext, "sampling/createMessage tool inputSchema");
        requireEmbeddedOptionalString(tool, "title", taskContext, "sampling/createMessage tool");
        requireEmbeddedOptionalString(tool, "description", taskContext, "sampling/createMessage tool");
        JsonNode outputSchema = tool.get("outputSchema");
        if (outputSchema != null) {
            if (!outputSchema.isObject()) {
                throw inputRequestError(taskContext, "sampling/createMessage tool outputSchema must be an object");
            }
            requireEmbeddedOptionalString(
                    outputSchema, "$schema", taskContext, "sampling/createMessage tool outputSchema");
        }
        try {
            validateToolAnnotations(tool.get("annotations"));
            validateIcons(tool, "sampling/createMessage tool");
            validateOptionalMeta(tool);
        } catch (McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:991", e);
            throw inputRequestError(taskContext, e.getMessage());
        }
        if (!McpHeaderCodec.validToolDefinition(tool)) {
            throw inputRequestError(
                    taskContext, "sampling/createMessage tool inputSchema contains invalid x-mcp-header metadata");
        }
    }

    private static void validateElicitationRequest(JsonNode params, boolean taskContext) throws McpServiceException {
        if (params == null || !params.isObject()) {
            throw inputRequestError(taskContext, "elicitation/create requires object params");
        }
        JsonNode message = params.get("message");
        if (message == null || !message.isTextual()) {
            throw inputRequestError(taskContext, "elicitation/create message must be a string");
        }

        JsonNode modeNode = params.get("mode");
        String mode = modeNode == null ? "form" : modeNode.isTextual() ? modeNode.asText() : "";
        if ("url".equals(mode)) {
            JsonNode url = params.get("url");
            if (url == null || !url.isTextual() || url.asText().isBlank()) {
                throw inputRequestError(taskContext, "elicitation/create url mode requires string url");
            }
            try {
                URI parsed = new URI(url.asText());
                if (!parsed.isAbsolute()) {
                    throw inputRequestError(taskContext, "elicitation/create url mode requires an absolute URI");
                }
            } catch (java.net.URISyntaxException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:1023", e);
                throw inputRequestError(taskContext, "elicitation/create url mode requires a valid URI");
            }
            return;
        }
        if (!"form".equals(mode)) {
            throw inputRequestError(taskContext, "elicitation/create mode must be form or url");
        }

        JsonNode requestedSchema = params.get("requestedSchema");
        if (requestedSchema == null
                || !requestedSchema.isObject()
                || !requestedSchema.path("type").isTextual()
                || !"object".equals(requestedSchema.path("type").asText())
                || !requestedSchema.path("properties").isObject()) {
            throw inputRequestError(taskContext, "elicitation/create form mode requires an object requestedSchema");
        }
        JsonNode schemaUri = requestedSchema.get("$schema");
        if (schemaUri != null && !schemaUri.isTextual()) {
            throw inputRequestError(taskContext, "elicitation/create requestedSchema.$schema must be a string");
        }

        Iterator<Map.Entry<String, JsonNode>> properties =
                requestedSchema.path("properties").properties().iterator();
        while (properties.hasNext()) {
            Map.Entry<String, JsonNode> property = properties.next();
            validatePrimitiveElicitationSchema(property.getValue(), taskContext, property.getKey());
        }

        JsonNode required = requestedSchema.get("required");
        if (required != null) {
            if (!required.isArray()) {
                throw inputRequestError(taskContext, "elicitation/create requestedSchema.required must be an array");
            }
            for (JsonNode value : required) {
                if (!value.isTextual()) {
                    throw inputRequestError(
                            taskContext, "elicitation/create requestedSchema.required must contain strings");
                }
            }
        }
    }

    private static void validatePrimitiveElicitationSchema(JsonNode schema, boolean taskContext, String propertyName)
            throws McpServiceException {
        String prefix = "elicitation/create property " + propertyName;
        if (schema == null || !schema.isObject() || !schema.path("type").isTextual()) {
            throw inputRequestError(taskContext, prefix + " must be a primitive schema object");
        }
        requireEmbeddedOptionalString(schema, "title", taskContext, prefix);
        requireEmbeddedOptionalString(schema, "description", taskContext, prefix);

        switch (schema.path("type").asText()) {
            case "string" -> validateElicitationStringSchema(schema, taskContext, prefix);
            case "number", "integer" -> {
                requireEmbeddedOptionalNumber(schema, "minimum", taskContext, prefix);
                requireEmbeddedOptionalNumber(schema, "maximum", taskContext, prefix);
                requireEmbeddedOptionalNumber(schema, "default", taskContext, prefix);
            }
            case "boolean" -> {
                JsonNode value = schema.get("default");
                if (value != null && !value.isBoolean()) {
                    throw inputRequestError(taskContext, prefix + " default must be boolean");
                }
            }
            case "array" -> validateElicitationArraySchema(schema, taskContext, prefix);
            default ->
                throw inputRequestError(
                        taskContext, prefix + " type must be string, number, integer, boolean, or array enum");
        }
    }

    private static void validateElicitationStringSchema(JsonNode schema, boolean taskContext, String prefix)
            throws McpServiceException {
        requireEmbeddedOptionalInteger(schema, "minLength", taskContext, prefix);
        requireEmbeddedOptionalInteger(schema, "maxLength", taskContext, prefix);
        JsonNode format = schema.get("format");
        if (format != null
                && (!format.isTextual()
                        || !(java.util.Set.of("email", "uri", "date", "date-time")
                                .contains(format.asText())))) {
            throw inputRequestError(taskContext, prefix + " format is invalid");
        }
        JsonNode defaultValue = schema.get("default");
        if (defaultValue != null && !defaultValue.isTextual()) {
            throw inputRequestError(taskContext, prefix + " default must be a string");
        }
        // PrimitiveSchemaDefinition is anyOf and the ordinary StringSchema branch is open to extension fields.
        // enum/enumNames/oneOf therefore cannot be treated as mandatory enum-branch syntax merely because they
        // are present: a type=string object can validly match StringSchema while carrying those extra fields.
    }

    private static void validateElicitationArraySchema(JsonNode schema, boolean taskContext, String prefix)
            throws McpServiceException {
        requireEmbeddedOptionalInteger(schema, "minItems", taskContext, prefix);
        requireEmbeddedOptionalInteger(schema, "maxItems", taskContext, prefix);
        JsonNode defaultValue = schema.get("default");
        validateStringArrayField(defaultValue, taskContext, prefix + " default");

        JsonNode items = schema.get("items");
        if (items == null || !items.isObject()) {
            throw inputRequestError(taskContext, prefix + " items must be an object");
        }
        JsonNode values = items.get("enum");
        JsonNode titled = items.get("anyOf");
        boolean untitledBranch = "string".equals(items.path("type").asString("")) && isStringArray(values);
        boolean titledBranch = isTitledEnumEntries(titled);
        if (!untitledBranch && !titledBranch) {
            throw inputRequestError(taskContext, prefix + " items must match enum/type=string or titled anyOf");
        }
        // PrimitiveSchemaDefinition is an anyOf and schema objects remain open to extension fields.
        // Once one branch is valid, malformed fields belonging only to another branch are extension data,
        // not a reason to reject the object.
    }

    private static boolean isStringArray(JsonNode values) {
        if (values == null || !values.isArray()) return false;
        for (JsonNode value : values) {
            if (!value.isTextual()) return false;
        }
        return true;
    }

    private static boolean isTitledEnumEntries(JsonNode values) {
        if (values == null || !values.isArray()) return false;
        for (JsonNode option : values) {
            if (option == null
                    || !option.isObject()
                    || !option.path("const").isTextual()
                    || !option.path("title").isTextual()) {
                return false;
            }
        }
        return true;
    }

    private static void validateStringArrayField(JsonNode values, boolean taskContext, String prefix)
            throws McpServiceException {
        if (values == null) return;
        if (!values.isArray()) {
            throw inputRequestError(taskContext, prefix + " must be an array");
        }
        for (JsonNode value : values) {
            if (!value.isTextual()) {
                throw inputRequestError(taskContext, prefix + " must contain strings");
            }
        }
    }

    private static void requireEmbeddedOptionalString(JsonNode object, String field, boolean taskContext, String prefix)
            throws McpServiceException {
        JsonNode value = object.get(field);
        if (value != null && !value.isTextual()) {
            throw inputRequestError(taskContext, prefix + " " + field + " must be a string");
        }
    }

    private static void requireEmbeddedOptionalInteger(
            JsonNode object, String field, boolean taskContext, String prefix) throws McpServiceException {
        JsonNode value = object.get(field);
        if (value != null && !value.isIntegralNumber()) {
            throw inputRequestError(taskContext, prefix + " " + field + " must be an integer");
        }
    }

    private static void requireEmbeddedOptionalNumber(JsonNode object, String field, boolean taskContext, String prefix)
            throws McpServiceException {
        JsonNode value = object.get(field);
        if (value != null && !value.isNumber()) {
            throw inputRequestError(taskContext, prefix + " " + field + " must be a number");
        }
    }

    private static void requireTypeIfPresent(
            JsonNode parent,
            String field,
            java.util.function.Predicate<JsonNode> predicate,
            String expected,
            boolean taskContext,
            String method)
            throws McpServiceException {
        JsonNode value = parent.get(field);
        if (value != null && !predicate.test(value)) {
            throw inputRequestError(taskContext, method + " " + field + " must be " + expected);
        }
    }

    private static McpServiceException inputRequestError(boolean taskContext, String detail) {
        return taskContext
                ? new McpServiceException(-32603, "Upstream task has invalid inputRequests: " + detail)
                : invalidResult(detail);
    }

    /**
     * Enforce the capability closure of an input_required result at the final server seam.
     * Upstream servers receive the same per-request capabilities, but Clever must not trust an
     * upstream or local provider to emit client requests the caller did not declare it can fulfil.
     */
    public static void requireResultCapabilities(String method, JsonNode requestParams, JsonNode result)
            throws McpServiceException {
        JsonNode capabilities = requestParams == null
                ? null
                : requestParams.path("_meta").path("io.modelcontextprotocol/clientCapabilities");

        if ("tools/call".equals(method)
                && result != null
                && result.isObject()
                && "task".equals(result.path("resultType").asString(""))
                && !tasksCapabilityDeclared(capabilities)) {
            ObjectNode data = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            data.putObject("requiredCapabilities").putObject("extensions").putObject(TASKS_EXTENSION_ID);
            throw new McpServiceException(
                    MISSING_REQUIRED_CLIENT_CAPABILITY, "Client did not declare capabilities required by result", data);
        }

        JsonNode inputRequests = null;
        if (isInputRequired(result)) {
            validateInputRequiredResult(method, result);
            inputRequests = result.get("inputRequests");
        } else if ("tasks/get".equals(method)
                && result != null
                && result.isObject()
                && "input_required".equals(result.path("status").asString(""))) {
            inputRequests = result.get("inputRequests");
            validateTaskInputRequests(inputRequests);
        }
        if (inputRequests == null) return;

        ObjectNode required = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();

        Iterator<Map.Entry<String, JsonNode>> fields =
                inputRequests.properties().iterator();
        while (fields.hasNext()) {
            JsonNode request = fields.next().getValue();
            String embeddedMethod = request.path("method").asText();
            JsonNode embeddedParams = request.path("params");
            switch (embeddedMethod) {
                case "elicitation/create" -> requireElicitationCapability(capabilities, embeddedParams, required);
                case "sampling/createMessage" -> requireSamplingCapability(capabilities, embeddedParams, required);
                case "roots/list" -> {
                    if (capabilities == null || !capabilities.path("roots").isObject()) {
                        required.putObject("roots");
                    }
                }
                default -> {
                    // Shape validation above rejects unknown methods.
                }
            }
        }

        if (!required.isEmpty()) {
            ObjectNode data = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            data.set("requiredCapabilities", required);
            throw new McpServiceException(
                    MISSING_REQUIRED_CLIENT_CAPABILITY,
                    "Client did not declare capabilities required by input requests",
                    data);
        }
    }

    private static boolean tasksCapabilityDeclared(JsonNode capabilities) {
        if (capabilities == null || !capabilities.isObject()) return false;
        JsonNode extensions = capabilities.get("extensions");
        if (extensions == null || !extensions.isObject()) return false;
        JsonNode tasks = extensions.get(TASKS_EXTENSION_ID);
        return tasks != null && tasks.isObject() && tasks.isEmpty();
    }

    /** Backward-compatible name for callers that only need MRTR/task input-request capability closure. */
    public static void requireInputRequestCapabilities(String method, JsonNode requestParams, JsonNode result)
            throws McpServiceException {
        requireResultCapabilities(method, requestParams, result);
    }

    private static void requireElicitationCapability(JsonNode capabilities, JsonNode params, ObjectNode required) {
        JsonNode elicitation = capabilities == null ? null : capabilities.get("elicitation");
        String mode = params != null && params.path("mode").isTextual()
                ? params.path("mode").asText()
                : "form";
        if ("url".equals(mode)) {
            if (elicitation == null
                    || !elicitation.isObject()
                    || !elicitation.path("url").isObject()) {
                required.withObject("elicitation").putObject("url");
            }
            return;
        }

        boolean bareFormDeclaration = elicitation != null && elicitation.isObject() && elicitation.isEmpty();
        if (elicitation == null
                || !elicitation.isObject()
                || (!bareFormDeclaration && !elicitation.path("form").isObject())) {
            required.withObject("elicitation").putObject("form");
        }
    }

    private static void requireSamplingCapability(JsonNode capabilities, JsonNode params, ObjectNode required) {
        JsonNode sampling = capabilities == null ? null : capabilities.get("sampling");
        if (sampling == null || !sampling.isObject()) {
            required.putObject("sampling");
            sampling = null;
        }
        boolean requestsTools = params != null && (params.has("tools") || params.has("toolChoice"));
        if (requestsTools && (sampling == null || !sampling.path("tools").isObject())) {
            required.withObject("sampling").putObject("tools");
        }
    }

    /**
     * Validate a retried MRTR request before it crosses the gateway boundary. requestState remains fully opaque,
     * while inputResponses are checked against the released MCP input-response result union and then preserved
     * byte-for-JSON-value semantics for the originating server.
     */
    public static void validateRetryParams(String method, JsonNode params) throws McpServiceException {
        if (params == null || !params.isObject()) return;
        JsonNode inputResponses = params.get("inputResponses");
        JsonNode requestState = params.get("requestState");
        if ("tasks/update".equals(method)) {
            if (requestState != null) {
                throw invalidTaskUpdate("requestState is not valid for tasks/update");
            }
            if (inputResponses == null) {
                throw invalidTaskUpdate("inputResponses is required");
            }
            if (!inputResponses.isObject()) {
                throw invalidTaskUpdate("inputResponses must be an object");
            }
            // The outstanding request set is task state and is only available after authorization + tasks/get.
            // Do not validate entry result unions here: SEP-2663 says unknown/already-satisfied keys should be
            // ignored. TaskProxyService filters those keys first, then validates responses for still-outstanding
            // requests against the method that originally issued each request.
            return;
        }
        if (inputResponses == null && requestState == null) return;

        if (!INPUT_REQUIRED_METHODS.contains(method)) {
            throw invalidRetry("inputResponses/requestState are not valid for " + method);
        }
        if (requestState != null && !requestState.isTextual()) {
            throw invalidRetry("requestState must be an opaque string");
        }
        if (inputResponses != null) {
            validateInputResponses(inputResponses, false);
        }
    }

    /**
     * Keep only responses for input requests that are still outstanding and bind each response shape to the
     * method that originally issued the request. Unknown/already-satisfied keys are ignored per Tasks semantics.
     */
    public static ObjectNode filterTaskInputResponses(JsonNode inputRequests, JsonNode inputResponses)
            throws McpServiceException {
        if (inputResponses == null || !inputResponses.isObject()) {
            throw invalidTaskUpdate("inputResponses must be an object");
        }
        ObjectNode filtered = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (inputRequests == null || !inputRequests.isObject()) return filtered;

        Iterator<Map.Entry<String, JsonNode>> fields =
                inputResponses.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode request = inputRequests.get(entry.getKey());
            if (request == null || !request.isObject()) continue;

            String method =
                    request.path("method").isTextual() ? request.path("method").asText() : "";
            JsonNode response = entry.getValue();
            boolean matches =
                    switch (method) {
                        case "elicitation/create" -> matchesElicitResult(response);
                        case "roots/list" -> matchesRootsResult(response);
                        case "sampling/createMessage" -> matchesCreateMessageResult(response);
                        default ->
                            throw new McpServiceException(
                                    -32603, "Upstream task has unsupported inputRequest method " + method);
                    };
            if (!matches) {
                throw invalidTaskUpdate(
                        "inputResponses." + entry.getKey() + " does not match outstanding " + method + " request");
            }
            filtered.set(entry.getKey(), response.deepCopy());
        }
        return filtered;
    }

    private static void validateInputResponses(JsonNode inputResponses, boolean taskUpdate) throws McpServiceException {
        if (!inputResponses.isObject()) {
            throw taskUpdate
                    ? invalidTaskUpdate("inputResponses must be an object")
                    : invalidRetry("inputResponses must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields =
                inputResponses.properties().iterator();
        while (fields.hasNext()) {
            JsonNode response = fields.next().getValue();
            if (response == null || !response.isObject()) {
                throw taskUpdate
                        ? invalidTaskUpdate("inputResponses entries must be bare response objects")
                        : invalidRetry("inputResponses entries must be bare response objects");
            }
            if (!matchesInputResponse(response)) {
                throw taskUpdate
                        ? invalidTaskUpdate("inputResponses entries must match an MCP input response result")
                        : invalidRetry("inputResponses entries must match an MCP input response result");
            }
        }
    }

    private static boolean matchesInputResponse(JsonNode response) {
        return matchesElicitResult(response) || matchesRootsResult(response) || matchesCreateMessageResult(response);
    }

    private static boolean matchesElicitResult(JsonNode response) {
        JsonNode action = response.get("action");
        if (action == null
                || !action.isTextual()
                || !Set.of("accept", "decline", "cancel").contains(action.asText())) {
            return false;
        }
        JsonNode content = response.get("content");
        if (content == null) return true;
        if (!content.isObject()) return false;
        Iterator<JsonNode> values = content.values().iterator();
        while (values.hasNext()) {
            JsonNode value = values.next();
            if (value == null) return false;
            if (value.isTextual() || value.isIntegralNumber() || value.isBoolean()) continue;
            if (!value.isArray()) return false;
            for (JsonNode item : value) {
                if (!item.isTextual()) return false;
            }
        }
        return true;
    }

    private static boolean matchesRootsResult(JsonNode response) {
        JsonNode roots = response.get("roots");
        if (roots == null || !roots.isArray()) return false;
        for (JsonNode root : roots) {
            if (root == null || !root.isObject()) return false;
            JsonNode uri = root.get("uri");
            if (uri == null || !uri.isTextual() || !validFileUri(uri.asText())) return false;
            JsonNode name = root.get("name");
            if (name != null && !name.isTextual()) return false;
            JsonNode meta = root.get("_meta");
            if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) return false;
        }
        return true;
    }

    private static boolean matchesCreateMessageResult(JsonNode response) {
        JsonNode model = response.get("model");
        JsonNode role = response.get("role");
        JsonNode content = response.get("content");
        if (model == null
                || !model.isTextual()
                || role == null
                || !role.isTextual()
                || !("user".equals(role.asText()) || "assistant".equals(role.asText()))
                || content == null) {
            return false;
        }
        JsonNode stopReason = response.get("stopReason");
        if (stopReason != null && !stopReason.isTextual()) return false;
        JsonNode meta = response.get("_meta");
        if (meta != null && !McpMetadataSemantics.validMetaObject(meta)) return false;
        try {
            if (content.isArray()) {
                for (JsonNode block : content) validateSamplingContentBlock(block, false);
            } else {
                validateSamplingContentBlock(content, false);
            }
            return true;
        } catch (McpServiceException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:1499", invalid);
            return false;
        }
    }

    private static boolean validFileUri(String value) {
        return validAbsoluteUri(value) && value.regionMatches(true, 0, "file://", 0, "file://".length());
    }

    private static boolean validAbsoluteUri(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            return new URI(value).isAbsolute();
        } catch (java.net.URISyntaxException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpResultSemantics.java:1514", invalid);
            return false;
        }
    }

    public static boolean supportsInputRequired(String method) {
        return INPUT_REQUIRED_METHODS.contains(method);
    }

    private static McpServiceException invalidResult(String detail) {
        return new McpServiceException(-32603, "Upstream returned invalid input_required result: " + detail);
    }

    private static McpServiceException invalidRetry(String detail) {
        return new McpServiceException(-32602, "Invalid MRTR retry params: " + detail);
    }

    private static McpServiceException invalidTaskUpdate(String detail) {
        return new McpServiceException(-32602, "Invalid tasks/update params: " + detail);
    }
}
