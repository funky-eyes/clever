package icu.funkye.clever.localcatalog;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Dependency-light OpenAPI/Swagger mapper that turns operations into durable local REST Tool definitions.
 * External $ref fetching is deliberately unsupported: import never performs network I/O.
 */
public final class OpenApiToolImportService {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectMapper YAML = new tools.jackson.dataformat.yaml.YAMLMapper();
    // Both JSON and YAML can express duplicate keys; accepting the last value
    // would make authentication, server URLs and imported operation settings ambiguous.
    // Also consume the entire input so a second JSON value/YAML document cannot be ignored.
    private static final ObjectReader STRICT_JSON_DOCUMENT = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final ObjectReader STRICT_YAML_DOCUMENT = YAML.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete", "head", "options");
    private static final int MAX_DOCUMENT_DEPTH = 256;
    private static final int MAX_DOCUMENT_NODES = 250_000;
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

    public Result generate(JsonNode document, Options options) {
        if (document == null || !document.isObject())
            throw new IllegalArgumentException("OpenAPI document must be an object");
        validateDocumentComplexity(document);
        Options resolved = options == null ? Options.defaults() : options;
        String openApi = text(document, "openapi");
        String swagger = text(document, "swagger");
        boolean swagger2 = swagger != null && swagger.startsWith("2.");
        if (!swagger2 && (openApi == null || !(openApi.startsWith("3.0") || openApi.startsWith("3.1")))) {
            throw new IllegalArgumentException("Only OpenAPI 3.0/3.1 and Swagger 2.0 documents are supported");
        }
        JsonNode paths = document.path("paths");
        if (!paths.isObject()) throw new IllegalArgumentException("OpenAPI paths must be an object");

        ArrayList<String> warnings = new ArrayList<>();
        ObjectNode defs = buildDefs(document, swagger2, warnings);
        ArrayList<ToolDefinition> tools = new ArrayList<>();
        LinkedHashSet<String> names = new LinkedHashSet<>();

        var pathFields = paths.properties().iterator();
        while (pathFields.hasNext()) {
            var pathEntry = pathFields.next();
            String path = pathEntry.getKey();
            if (!path.startsWith("/") || path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
                warnings.add(
                        "OpenAPI path '" + path
                                + "' skipped because path keys must start with '/' and cannot contain query/fragment components");
                continue;
            }
            JsonNode pathItem = resolveObjectRef(document, pathEntry.getValue(), warnings, "path " + path);
            if (pathItem == null || !pathItem.isObject()) continue;
            for (String method : METHODS) {
                JsonNode rawOperation = pathItem.get(method);
                if (rawOperation == null || !rawOperation.isObject()) continue;
                JsonNode operation = resolveObjectRef(
                        document, rawOperation, warnings, method.toUpperCase(Locale.ROOT) + " " + path);
                if (operation == null || !operation.isObject()) continue;
                if (!selectedOperation(operation, method, path, resolved)) continue;
                if (operation.path("deprecated").asBoolean(false) && !resolved.includeDeprecated()) {
                    warnings.add(method.toUpperCase(Locale.ROOT) + " " + path + " skipped because it is deprecated");
                    continue;
                }
                String baseUrl = resolveBaseUrl(
                        document,
                        pathItem,
                        operation,
                        resolved.baseUrlOverride(),
                        resolved.documentBaseUri(),
                        swagger2,
                        warnings);
                if (baseUrl == null) {
                    warnings.add(method.toUpperCase(Locale.ROOT) + " " + path
                            + " skipped because no absolute server/base URL is available");
                    continue;
                }
                ToolDefinition definition = mapOperation(
                        document, defs, swagger2, baseUrl, path, pathItem, method, operation, resolved, warnings);
                if (definition == null) continue;
                String uniqueName = uniqueName(definition.name(), names);
                if (!uniqueName.equals(definition.name())) {
                    warnings.add("Tool name '" + definition.name() + "' was renamed to '" + uniqueName
                            + "' to avoid an import collision");
                    definition = definition.withName(uniqueName);
                }
                if (tools.size() >= resolved.maxTools()) {
                    throw new IllegalArgumentException("OpenAPI import exceeds max_tools=" + resolved.maxTools());
                }
                names.add(definition.name());
                tools.add(definition);
            }
        }
        String version = swagger2 ? swagger : openApi;
        String title = text(document.path("info"), "title");
        return new Result(version, title, List.copyOf(tools), List.copyOf(warnings));
    }

    private static boolean selectedOperation(JsonNode operation, String method, String path, Options options) {
        String operationId = text(operation, "operationId");
        String methodPath = method.toUpperCase(Locale.ROOT) + " " + path;
        if (!options.includeOperations().isEmpty()
                && !matchesOperation(options.includeOperations(), operationId, methodPath)) return false;
        if (matchesOperation(options.excludeOperations(), operationId, methodPath)) return false;

        LinkedHashSet<String> operationTags = new LinkedHashSet<>();
        JsonNode tags = operation.get("tags");
        if (tags != null && tags.isArray()) {
            for (JsonNode tag : tags) if (tag.isTextual() && !tag.asText().isBlank()) operationTags.add(tag.asText());
        }
        if (!options.includeTags().isEmpty() && java.util.Collections.disjoint(operationTags, options.includeTags())) {
            return false;
        }
        return java.util.Collections.disjoint(operationTags, options.excludeTags());
    }

    private static boolean matchesOperation(Set<String> selectors, String operationId, String methodPath) {
        if (selectors == null || selectors.isEmpty()) return false;
        return (operationId != null && selectors.contains(operationId)) || selectors.contains(methodPath);
    }

    public JsonNode parse(String raw, String contentType) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("OpenAPI document is empty");
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        try {
            JsonNode parsed;
            if (type.contains("yaml") || type.contains("yml")) parsed = STRICT_YAML_DOCUMENT.readValue(raw);
            else {
                String trimmed = raw.stripLeading();
                parsed = trimmed.startsWith("{") || trimmed.startsWith("[")
                        ? STRICT_JSON_DOCUMENT.readValue(raw)
                        : STRICT_YAML_DOCUMENT.readValue(raw);
            }
            validateDocumentComplexity(parsed);
            return parsed;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:168", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:172", e);
            throw new IllegalArgumentException("OpenAPI document is not valid JSON/YAML", e);
        }
    }

    static void validateDocumentComplexity(JsonNode root) {
        if (root == null) return;
        ArrayDeque<NodeFrame> stack = new ArrayDeque<>();
        IdentityHashMap<JsonNode, Boolean> ancestors = new IdentityHashMap<>();
        stack.push(new NodeFrame(root, 0, false));
        int nodes = 0;
        while (!stack.isEmpty()) {
            NodeFrame current = stack.pop();
            JsonNode node = current.node();
            if (current.exit()) {
                if (node.isContainer()) ancestors.remove(node);
                continue;
            }
            if (current.depth() > MAX_DOCUMENT_DEPTH) {
                throw new IllegalArgumentException(
                        "OpenAPI document exceeds maximum nesting depth " + MAX_DOCUMENT_DEPTH);
            }
            if (++nodes > MAX_DOCUMENT_NODES) {
                throw new IllegalArgumentException("OpenAPI document exceeds maximum node count " + MAX_DOCUMENT_NODES);
            }
            if (!node.isContainer()) continue;
            if (ancestors.put(node, Boolean.TRUE) != null) {
                throw new IllegalArgumentException("OpenAPI document contains cyclic node references");
            }
            stack.push(new NodeFrame(node, current.depth(), true));
            var children = node.values().iterator();
            while (children.hasNext()) stack.push(new NodeFrame(children.next(), current.depth() + 1, false));
        }
    }

    private ToolDefinition mapOperation(
            JsonNode document,
            ObjectNode defs,
            boolean swagger2,
            String baseUrl,
            String path,
            JsonNode pathItem,
            String method,
            JsonNode operation,
            Options options,
            List<String> warnings) {
        String operationId = text(operation, "operationId");
        String sourceName = sanitizeName(operationId == null ? method + "_" + path : operationId);
        String name = sanitizeName(options.namePrefix() + sourceName);
        if (name.isBlank()) name = sanitizeName(options.namePrefix() + method + "_operation");
        String summary = firstText(operation, "summary", "operationId");
        String description = firstText(operation, "description", "summary");

        ObjectNode input = JSON.createObjectNode();
        input.put("type", "object");
        input.put("additionalProperties", false);
        ObjectNode properties = input.putObject("properties");
        ArrayNode required = input.putArray("required");
        LinkedHashSet<String> usedArguments = new LinkedHashSet<>();
        ObjectNode queryMapping = JSON.createObjectNode();
        ObjectNode headerMapping = JSON.createObjectNode();
        ObjectNode cookieMapping = JSON.createObjectNode();

        List<JsonNode> parameters =
                mergedParameters(document, pathItem.path("parameters"), operation.path("parameters"), warnings);
        JsonNode swaggerBodyParameter = null;
        for (JsonNode parameter : parameters) {
            String location = text(parameter, "in");
            String parameterName = text(parameter, "name");
            if (parameterName == null || location == null) continue;
            if (swagger2 && "body".equals(location)) {
                swaggerBodyParameter = parameter;
                continue;
            }
            if (swagger2 && "formData".equals(location)) continue; // handled together below
            if (!Set.of("path", "query", "header", "cookie").contains(location)) {
                warnings.add(name + ": unsupported parameter location '" + location + "' ignored");
                continue;
            }
            if ("header".equals(location) && PROTECTED_HEADERS.contains(parameterName.toLowerCase(Locale.ROOT))) {
                warnings.add(name + ": protected header parameter '" + parameterName
                        + "' was ignored; configure authentication/security through the Tool auth policy instead");
                continue;
            }
            String argument = argumentName(parameterName, location, usedArguments);
            usedArguments.add(argument);
            JsonNode schema = swagger2 ? swaggerParameterSchema(parameter) : parameter.get("schema");
            if ((schema == null || schema.isNull()) && parameter.path("content").isObject()) {
                schema = firstContentSchema(parameter.path("content"));
            }
            ObjectNode normalized = safeSchema(schema, swagger2, warnings, name + " parameter " + parameterName);
            ParameterSerialization serialization =
                    parameterSerialization(parameter, location, warnings, name, parameterName);
            normalized.put("x-clever-openapi-location", location);
            normalized.put("x-clever-openapi-style", serialization.style());
            normalized.put("x-clever-openapi-explode", serialization.explode());
            if (serialization.allowReserved()) normalized.put("x-clever-openapi-allow-reserved", true);
            String parameterDescription = text(parameter, "description");
            if (parameterDescription != null && normalized.get("description") == null)
                normalized.put("description", parameterDescription);
            properties.set(argument, normalized);
            if ("path".equals(location) || parameter.path("required").asBoolean(false)) required.add(argument);
            switch (location) {
                case "query" -> putParameterMapping(queryMapping, argument, parameterName, serialization);
                case "header" -> putParameterMapping(headerMapping, argument, parameterName, serialization);
                case "cookie" -> putParameterMapping(cookieMapping, argument, parameterName, serialization);
                default -> {}
            }
        }

        BodySpec body = swagger2
                ? swaggerBody(
                        document,
                        operation,
                        parameters,
                        swaggerBodyParameter,
                        usedArguments,
                        properties,
                        required,
                        warnings,
                        name)
                : openApi3Body(document, operation, usedArguments, properties, required, warnings, name);
        JsonNode outputSchema = outputSchema(document, operation, swagger2, warnings, name);
        ObjectNode operationDefs = referencedDefs(input, outputSchema, defs, warnings, name);
        if (!operationDefs.isEmpty()) {
            input.set("$defs", operationDefs.deepCopy());
            if (outputSchema instanceof ObjectNode outputObject) outputObject.set("$defs", operationDefs.deepCopy());
        }

        SecurityPlan security =
                securityPlan(document, operation, swagger2, options.authOverrides(), warnings, name, baseUrl);
        boolean enabled = security.usable();
        if (operation.path("deprecated").asBoolean(false)) enabled = false;

        ObjectNode annotations = JSON.createObjectNode();
        String upper = method.toUpperCase(Locale.ROOT);
        annotations.put("readOnlyHint", Set.of("GET", "HEAD", "OPTIONS").contains(upper));
        annotations.put("destructiveHint", "DELETE".equals(upper));
        annotations.put(
                "idempotentHint",
                Set.of("GET", "HEAD", "OPTIONS", "PUT", "DELETE").contains(upper));
        annotations.put("openWorldHint", true);
        if (operation.path("deprecated").asBoolean(false)) annotations.put("x-clever-openapi-deprecated", true);

        ArrayNode tags = JSON.createArrayNode();
        tags.add("openapi");
        if (operation.path("tags").isArray()) {
            for (JsonNode value : operation.path("tags")) if (value.isTextual()) addUnique(tags, value.asText());
        }
        if (options.tags() != null)
            for (JsonNode value : options.tags()) if (value.isTextual()) addUnique(tags, value.asText());

        ArrayNode allowlist = JSON.createArrayNode();
        String allow = originAllowlist(baseUrl);
        if (allow != null) allowlist.add(allow);

        String renderedUrl = joinUrl(baseUrl, path);
        String pathTemplate = path.startsWith("/") ? path : "/" + path;
        return new ToolDefinition(
                name,
                summary,
                renderedUrl,
                upper,
                description,
                JSON.createObjectNode(),
                input,
                outputSchema,
                annotations,
                tags,
                security.authType(),
                security.authConfig(),
                options.timeoutMs(),
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                cookieMapping,
                body.mode(),
                body.argument(),
                body.contentType(),
                options.exposePassthrough(),
                allowlist,
                enabled);
    }

    private static BodySpec openApi3Body(
            JsonNode document,
            JsonNode operation,
            Set<String> usedArguments,
            ObjectNode properties,
            ArrayNode required,
            List<String> warnings,
            String toolName) {
        JsonNode requestBody = operation.get("requestBody");
        if (requestBody == null || requestBody.isNull()) return BodySpec.none();
        requestBody = resolveObjectRef(document, requestBody, warnings, toolName + " requestBody");
        if (requestBody == null || !requestBody.isObject()) return BodySpec.none();
        JsonNode content = requestBody.path("content");
        if (!content.isObject() || content.isEmpty()) return BodySpec.none();
        String contentType = chooseContentType(content);
        JsonNode media = content.get(contentType);
        JsonNode schema = media == null ? null : media.get("schema");
        String argument = uniqueArgument("body", "body", usedArguments);
        usedArguments.add(argument);
        ObjectNode normalizedBody = safeSchema(schema, false, warnings, toolName + " request body");
        ObjectNode encoding = encodingMetadata(media == null ? null : media.get("encoding"), warnings, toolName);
        addDefaultBodyEncoding(document, schema, normalizedBody, contentType, encoding, warnings, toolName);
        if (!encoding.isEmpty()) normalizedBody.set("x-clever-openapi-encoding", encoding);
        properties.set(argument, normalizedBody);
        if (requestBody.path("required").asBoolean(false)) required.add(argument);
        return new BodySpec(bodyMode(contentType), argument, contentType);
    }

    private static BodySpec swaggerBody(
            JsonNode document,
            JsonNode operation,
            List<JsonNode> parameters,
            JsonNode bodyParameter,
            Set<String> usedArguments,
            ObjectNode properties,
            ArrayNode required,
            List<String> warnings,
            String toolName) {
        if (bodyParameter != null) {
            String argument = uniqueArgument("body", "body", usedArguments);
            usedArguments.add(argument);
            properties.set(
                    argument, safeSchema(bodyParameter.get("schema"), true, warnings, toolName + " request body"));
            if (bodyParameter.path("required").asBoolean(false)) required.add(argument);
            String contentType =
                    firstMediaType(operation.path("consumes"), document.path("consumes"), "application/json");
            return new BodySpec(bodyMode(contentType), argument, contentType);
        }
        ArrayList<JsonNode> form = new ArrayList<>();
        for (JsonNode parameter : parameters) if ("formData".equals(text(parameter, "in"))) form.add(parameter);
        if (form.isEmpty()) return BodySpec.none();
        String argument = uniqueArgument("body", "body", usedArguments);
        usedArguments.add(argument);
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        ObjectNode bodyProps = schema.putObject("properties");
        ArrayNode bodyRequired = schema.putArray("required");
        ObjectNode encoding = schema.putObject("x-clever-openapi-encoding");
        for (JsonNode parameter : form) {
            String name = text(parameter, "name");
            if (name == null) continue;
            ObjectNode property =
                    safeSchema(swaggerParameterSchema(parameter), true, warnings, toolName + " form parameter " + name);
            bodyProps.set(name, property);
            ParameterSerialization serialization =
                    parameterSerialization(parameter, "formData", warnings, toolName, name);
            ObjectNode metadata = encoding.putObject(name);
            metadata.put("name", name);
            metadata.put("style", serialization.style());
            metadata.put("explode", serialization.explode());
            if (parameter.path("type").asText("").equals("file")) {
                metadata.put("content_type", "application/octet-stream");
                warnings.add(
                        toolName + ": Swagger formData file field '" + name
                                + "' is accepted as textual content; automatic filesystem/network file loading is intentionally unsupported");
            }
            if (parameter.path("required").asBoolean(false)) bodyRequired.add(name);
        }
        properties.set(argument, schema);
        String contentType = firstMediaType(
                operation.path("consumes"), document.path("consumes"), "application/x-www-form-urlencoded");
        if (contentType.contains("multipart/form-data")) {
            warnings.add(
                    toolName
                            + ": Swagger formData file fields are sent as textual multipart parts; binary file upload is not synthesized from MCP JSON arguments");
        }
        return new BodySpec(bodyMode(contentType), argument, contentType);
    }

    private static JsonNode outputSchema(
            JsonNode document, JsonNode operation, boolean swagger2, List<String> warnings, String toolName) {
        JsonNode responses = operation.path("responses");
        if (!responses.isObject()) return null;
        JsonNode selected = null;
        String selectedCode = null;
        var fields = responses.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (entry.getKey().startsWith("2")) {
                selected = entry.getValue();
                selectedCode = entry.getKey();
                break;
            }
            if (selected == null && "default".equals(entry.getKey())) {
                selected = entry.getValue();
                selectedCode = entry.getKey();
            }
        }
        if (selected == null) return null;
        selected = resolveObjectRef(document, selected, warnings, toolName + " response " + selectedCode);
        if (selected == null) return null;
        JsonNode schema = swagger2 ? selected.get("schema") : firstContentSchema(selected.path("content"));
        if (schema == null) return null;
        return safeSchema(schema, swagger2, warnings, toolName + " response " + selectedCode);
    }

    private static SecurityPlan securityPlan(
            JsonNode document,
            JsonNode operation,
            boolean swagger2,
            JsonNode overrides,
            List<String> warnings,
            String toolName,
            String baseUrl) {
        JsonNode security = operation.has("security") ? operation.get("security") : document.get("security");
        if (security == null || security.isNull() || (security.isArray() && security.isEmpty()))
            return SecurityPlan.open();
        if (!security.isArray()) return SecurityPlan.open();
        // Security Requirement Objects in the array are OR alternatives. An empty object means anonymous access,
        // regardless of its position in the array, so detect it before preferring a credentialed alternative.
        for (JsonNode requirement : security)
            if (requirement.isObject() && requirement.isEmpty()) return SecurityPlan.open();

        JsonNode schemes = swagger2
                ? document.path("securityDefinitions")
                : document.path("components").path("securitySchemes");
        SecurityPlan fallback = null;
        for (JsonNode requirement : security) {
            if (!requirement.isObject()) continue;
            SecurityPlan plan = securityPlanForRequirement(
                    document, schemes, requirement, overrides, warnings, toolName, swagger2, baseUrl);
            if (plan == null) continue;
            if (plan.usable()) return plan;
            if (fallback == null) fallback = plan;
        }
        if (fallback != null) return fallback;
        warnings.add(toolName + ": OpenAPI security requirement could not be resolved; imported Tool is disabled");
        return new SecurityPlan("unsupported", JSON.createObjectNode(), false);
    }

    private static SecurityPlan securityPlanForRequirement(
            JsonNode document,
            JsonNode schemes,
            JsonNode requirement,
            JsonNode overrides,
            List<String> warnings,
            String toolName,
            boolean swagger2,
            String baseUrl) {
        ArrayList<SchemePlan> resolved = new ArrayList<>();
        var fields = requirement.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            SecurityPlan plan = securityPlanForScheme(
                    document,
                    schemes,
                    entry.getKey(),
                    entry.getValue(),
                    overrides,
                    warnings,
                    toolName,
                    swagger2,
                    baseUrl);
            if (plan == null) {
                warnings.add(toolName + ": security scheme '" + entry.getKey()
                        + "' could not be resolved; this security alternative is unusable");
                return new SecurityPlan("unsupported", JSON.createObjectNode(), false);
            }
            resolved.add(new SchemePlan(entry.getKey(), plan));
        }
        if (resolved.isEmpty()) return SecurityPlan.open();
        if (resolved.size() == 1) return resolved.getFirst().plan();

        int authorizationHeaderSchemes = 0;
        LinkedHashSet<String> apiKeyTargets = new LinkedHashSet<>();
        boolean usable = true;
        ArrayNode values = JSON.createArrayNode();
        for (SchemePlan scheme : resolved) {
            SecurityPlan plan = scheme.plan();
            usable &= plan.usable();
            String type = plan.authType() == null ? "" : plan.authType().toLowerCase(Locale.ROOT);
            if ("bearer".equals(type) || "basic".equals(type)) authorizationHeaderSchemes++;
            if ("api_key".equals(type) || "apikey".equals(type)) {
                String location = firstText(plan.authConfig(), "in", "location");
                String name = firstText(plan.authConfig(), "name", "header", "parameter");
                if (location == null) location = "header";
                if (name != null
                        && !apiKeyTargets.add(
                                location.toLowerCase(Locale.ROOT) + "\u0000" + name.toLowerCase(Locale.ROOT))) {
                    warnings.add(toolName + ": composite security repeats API key target '" + location + ":" + name
                            + "'; imported Tool is disabled");
                    usable = false;
                }
            }
            ObjectNode value = values.addObject();
            value.put("scheme", scheme.name());
            value.put("auth_type", plan.authType());
            value.set("auth_config", copyObject(plan.authConfig()));
        }
        if (authorizationHeaderSchemes > 1) {
            warnings.add(toolName
                    + ": composite security requires multiple Authorization-header schemes; imported Tool is disabled");
            usable = false;
        }
        ObjectNode config = JSON.createObjectNode();
        config.set("schemes", values);
        return new SecurityPlan("composite", config, usable);
    }

    private static SecurityPlan securityPlanForScheme(
            JsonNode document,
            JsonNode schemes,
            String schemeName,
            JsonNode requiredScopes,
            JsonNode overrides,
            List<String> warnings,
            String toolName,
            boolean swagger2,
            String baseUrl) {
        JsonNode override = overrides != null && overrides.isObject() ? overrides.get(schemeName) : null;
        if (override != null && !override.isObject()) {
            warnings.add(toolName + ": auth_overrides['" + schemeName
                    + "'] must be an object; secured Tool remains disabled");
            return new SecurityPlan("unsupported", JSON.createObjectNode(), false);
        }
        if (override != null) {
            String authType = firstText(override, "auth_type", "type");
            if (authType == null) {
                warnings.add(toolName + ": auth override for secured scheme '" + schemeName
                        + "' is missing auth_type; secured Tool remains disabled");
                return new SecurityPlan("unsupported", JSON.createObjectNode(), false);
            }
            if ("open".equalsIgnoreCase(authType) || "none".equalsIgnoreCase(authType)) {
                warnings.add(toolName + ": auth override for secured scheme '" + schemeName
                        + "' cannot downgrade the operation to open access; secured Tool remains disabled");
                return new SecurityPlan("unsupported", JSON.createObjectNode(), false);
            }
            JsonNode authConfig = override.get("auth_config");
            if (authConfig == null) authConfig = override.get("config");
            authConfig = mergeOAuthClientCredentialsMetadata(
                    document,
                    schemes,
                    schemeName,
                    requiredScopes,
                    authType,
                    authConfig,
                    warnings,
                    toolName,
                    swagger2,
                    baseUrl);
            boolean usable = hasUsableAuth(authType, authConfig);
            if (!usable)
                warnings.add(toolName + ": auth override for scheme '" + schemeName
                        + "' is incomplete; imported Tool remains disabled");
            return new SecurityPlan(authType, copyObject(authConfig), usable);
        }
        JsonNode scheme = schemes.get(schemeName);
        scheme = resolveObjectRef(document, scheme, warnings, toolName + " security scheme " + schemeName);
        if (scheme == null || !scheme.isObject()) return null;
        String type = text(scheme, "type");
        if ("apiKey".equals(type)) {
            ObjectNode config = JSON.createObjectNode();
            String name = text(scheme, "name");
            String location = text(scheme, "in");
            putIfText(config, "name", name);
            putIfText(config, "in", location);
            if ("header".equalsIgnoreCase(location)
                    && name != null
                    && PROTECTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                warnings.add(toolName + ": security scheme '" + schemeName + "' targets protected header '" + name
                        + "'; imported Tool is disabled until an explicit safe auth override is configured");
                return new SecurityPlan("api_key", config, false);
            }
            warnings.add(toolName + ": security scheme '" + schemeName
                    + "' requires an API key value; imported Tool is disabled until credentials are configured");
            return new SecurityPlan("api_key", config, false);
        }
        if ("basic".equals(type) || ("http".equals(type) && "basic".equalsIgnoreCase(text(scheme, "scheme")))) {
            warnings.add(toolName + ": security scheme '" + schemeName
                    + "' requires Basic credentials; imported Tool is disabled until credentials are configured");
            return new SecurityPlan("basic", JSON.createObjectNode(), false);
        }
        if ("oauth2".equals(type)) {
            JsonNode clientCredentials = swagger2
                    ? ("application".equalsIgnoreCase(text(scheme, "flow")) ? scheme : null)
                    : scheme.path("flows").path("clientCredentials");
            if (clientCredentials != null && clientCredentials.isObject()) {
                String rawTokenUrl = text(clientCredentials, "tokenUrl");
                String tokenUrl = resolveOAuthUrl(rawTokenUrl, baseUrl);
                ObjectNode config = JSON.createObjectNode();
                if (tokenUrl != null) config.put("token_url", tokenUrl);
                ArrayNode scopes = config.putArray("scopes");
                boolean validScopes = appendRequiredScopes(
                        scopes, requiredScopes, clientCredentials.path("scopes"), warnings, toolName, schemeName);
                if (!validScopes) {
                    warnings.add(toolName + ": OAuth client credentials scheme '" + schemeName
                            + "' has an invalid required-scope declaration; imported Tool is disabled");
                }
                if (tokenUrl == null) {
                    warnings.add(toolName + ": OAuth client credentials scheme '" + schemeName
                            + "' has no resolvable tokenUrl; imported Tool is disabled");
                } else {
                    warnings.add(
                            toolName + ": OAuth client credentials scheme '" + schemeName
                                    + "' requires client_id/client_secret; imported Tool is disabled until credentials are configured");
                }
                return new SecurityPlan("oauth_client_credentials", config, false);
            }
            warnings.add(
                    toolName + ": OAuth2 scheme '" + schemeName
                            + "' does not expose a supported clientCredentials flow; imported Tool is disabled until an auth override is configured");
            return new SecurityPlan("bearer", JSON.createObjectNode(), false);
        }
        if ("openIdConnect".equals(type)
                || ("http".equals(type) && "bearer".equalsIgnoreCase(text(scheme, "scheme")))) {
            warnings.add(toolName + ": security scheme '" + schemeName
                    + "' requires a bearer token; imported Tool is disabled until credentials are configured");
            return new SecurityPlan("bearer", JSON.createObjectNode(), false);
        }
        return null;
    }

    private static JsonNode mergeOAuthClientCredentialsMetadata(
            JsonNode document,
            JsonNode schemes,
            String schemeName,
            JsonNode requiredScopes,
            String authType,
            JsonNode authConfig,
            List<String> warnings,
            String toolName,
            boolean swagger2,
            String baseUrl) {
        String normalized = authType == null ? "" : authType.trim().toLowerCase(Locale.ROOT);
        if (!("oauth_client_credentials".equals(normalized) || "client_credentials".equals(normalized))) {
            return authConfig;
        }
        JsonNode scheme = resolveObjectRef(
                document, schemes.get(schemeName), warnings, toolName + " security scheme " + schemeName);
        if (scheme == null || !scheme.isObject() || !"oauth2".equals(text(scheme, "type"))) return authConfig;
        JsonNode clientCredentials = swagger2
                ? ("application".equalsIgnoreCase(text(scheme, "flow")) ? scheme : null)
                : scheme.path("flows").path("clientCredentials");
        if (clientCredentials == null || !clientCredentials.isObject()) return authConfig;

        ObjectNode merged = JSON.createObjectNode();
        String tokenUrl = resolveOAuthUrl(text(clientCredentials, "tokenUrl"), baseUrl);
        if (tokenUrl != null) merged.put("token_url", tokenUrl);
        boolean explicitTokenUrl =
                authConfig != null && authConfig.isObject() && firstText(authConfig, "token_url") != null;
        boolean trustedByOperator = authConfig != null
                && authConfig.isObject()
                && authConfig.path("trust_token_url").asBoolean(false);
        boolean crossOrigin = tokenUrl != null && !sameOrigin(tokenUrl, baseUrl);
        boolean insecureTransport = tokenUrl != null && !isHttps(tokenUrl);
        if (tokenUrl != null && !explicitTokenUrl && !trustedByOperator && (crossOrigin || insecureTransport)) {
            merged.put("_clever_token_url_requires_trust", true);
            String reason = crossOrigin && insecureTransport
                    ? "cross-origin, non-HTTPS"
                    : crossOrigin ? "cross-origin" : "non-HTTPS";
            warnings.add(toolName + ": OAuth client credentials scheme '" + schemeName + "' uses a " + reason
                    + " tokenUrl; imported Tool remains disabled until auth_overrides explicitly sets token_url or "
                    + "trust_token_url=true");
        }
        ArrayNode scopes = merged.putArray("scopes");
        appendRequiredScopes(scopes, requiredScopes, clientCredentials.path("scopes"), warnings, toolName, schemeName);
        if (authConfig != null && authConfig.isObject()) merged.setAll((ObjectNode) authConfig);
        if (explicitTokenUrl || trustedByOperator) merged.remove("_clever_token_url_requires_trust");
        return merged;
    }

    private static boolean hasUsableAuth(String rawType, JsonNode config) {
        String type = rawType == null ? "open" : rawType.toLowerCase(Locale.ROOT);
        if ("open".equals(type) || "none".equals(type)) return true;
        if (config == null || !config.isObject()) return false;
        return switch (type) {
            case "bearer" -> firstText(config, "token", "access_token", "value") != null;
            case "basic" ->
                firstText(config, "username", "user") != null && firstText(config, "password", "pass") != null;
            case "api_key", "apikey" ->
                firstText(config, "name", "header") != null && firstText(config, "value", "key", "token") != null;
            case "oauth_client_credentials", "client_credentials" -> hasUsableClientCredentials(config);
            case "composite" -> {
                JsonNode schemes = config.get("schemes");
                if (schemes == null || !schemes.isArray() || schemes.isEmpty()) yield false;
                boolean all = true;
                for (JsonNode scheme : schemes) {
                    if (!scheme.isObject()) {
                        all = false;
                        break;
                    }
                    String childType = firstText(scheme, "auth_type", "type");
                    JsonNode childConfig = scheme.get("auth_config");
                    if (childConfig == null) childConfig = scheme.get("config");
                    if (childType == null || !hasUsableAuth(childType, childConfig)) {
                        all = false;
                        break;
                    }
                }
                yield all;
            }
            default -> false;
        };
    }

    private static boolean hasUsableClientCredentials(JsonNode config) {
        if (firstText(config, "token_url") == null || firstText(config, "client_id") == null) return false;
        if (config.path("_clever_token_url_requires_trust").asBoolean(false)
                && !config.path("trust_token_url").asBoolean(false)) return false;
        String method = firstText(config, "token_endpoint_auth_method");
        if (method == null) method = "client_secret_basic";
        return "none".equalsIgnoreCase(method) || firstText(config, "client_secret") != null;
    }

    private static boolean sameOrigin(String candidate, String baseUrl) {
        if (candidate == null || baseUrl == null || baseUrl.isBlank()) return false;
        try {
            URI left = URI.create(candidate);
            URI right = URI.create(baseUrl);
            if (!left.isAbsolute() || !right.isAbsolute() || left.getHost() == null || right.getHost() == null)
                return false;
            return left.getScheme().equalsIgnoreCase(right.getScheme())
                    && left.getHost().equalsIgnoreCase(right.getHost())
                    && effectivePort(left) == effectivePort(right);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:793", invalid);
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    private static boolean isHttps(String raw) {
        try {
            return "https".equalsIgnoreCase(URI.create(raw).getScheme());
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:808", invalid);
            return false;
        }
    }

    private static String resolveOAuthUrl(String raw, String baseUrl) {
        if (raw == null || raw.isBlank()) return null;
        try {
            URI candidate = URI.create(raw);
            if (!candidate.isAbsolute()) {
                if (baseUrl == null || baseUrl.isBlank()) return null;
                candidate = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/")
                        .resolve(candidate);
            }
            candidate = candidate.normalize();
            if (candidate.getHost() == null
                    || !("http".equalsIgnoreCase(candidate.getScheme())
                            || "https".equalsIgnoreCase(candidate.getScheme()))
                    || candidate.getRawUserInfo() != null
                    || candidate.getRawFragment() != null) return null;
            return candidate.toASCIIString();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:831", ignored);
            return null;
        }
    }

    private static boolean appendRequiredScopes(
            ArrayNode target,
            JsonNode requiredScopes,
            JsonNode declaredScopes,
            List<String> warnings,
            String toolName,
            String schemeName) {
        if (requiredScopes == null || requiredScopes.isNull()) return true;
        if (!requiredScopes.isArray()) {
            warnings.add(toolName + ": OAuth security requirement for '" + schemeName + "' has invalid scopes");
            return false;
        }
        boolean valid = true;
        for (JsonNode scope : requiredScopes) {
            if (!scope.isTextual() || scope.asText().isBlank()) {
                valid = false;
                continue;
            }
            String value = scope.asText().trim();
            target.add(value);
            if (declaredScopes != null && declaredScopes.isObject() && !declaredScopes.has(value)) {
                warnings.add(toolName + ": OAuth required scope '" + value + "' is not declared by scheme '"
                        + schemeName + "'");
            }
        }
        return valid;
    }

    private static List<JsonNode> mergedParameters(
            JsonNode document, JsonNode pathParameters, JsonNode operationParameters, List<String> warnings) {
        LinkedHashMap<String, JsonNode> merged = new LinkedHashMap<>();
        addParameters(document, pathParameters, merged, warnings);
        addParameters(document, operationParameters, merged, warnings);
        return List.copyOf(merged.values());
    }

    private static void addParameters(
            JsonNode document, JsonNode values, Map<String, JsonNode> target, List<String> warnings) {
        if (!values.isArray()) return;
        for (JsonNode raw : values) {
            JsonNode parameter = resolveObjectRef(document, raw, warnings, "parameter");
            if (parameter == null || !parameter.isObject()) continue;
            String name = text(parameter, "name");
            String in = text(parameter, "in");
            if (name != null && in != null) target.put(in + "\u0000" + name, parameter);
        }
    }

    private static ObjectNode referencedDefs(
            JsonNode input, JsonNode output, ObjectNode allDefs, List<String> warnings, String context) {
        ObjectNode selected = JSON.createObjectNode();
        if (allDefs == null || allDefs.isEmpty()) return selected;
        LinkedHashSet<String> pending = new LinkedHashSet<>();
        collectDefRefs(input, pending);
        collectDefRefs(output, pending);
        LinkedHashSet<String> visited = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            String name = pending.iterator().next();
            pending.remove(name);
            if (!visited.add(name)) continue;
            JsonNode definition = allDefs.get(name);
            if (definition == null) {
                warnings.add(context + ": unresolved local schema reference '#/$defs/" + pointerToken(name) + "'");
                continue;
            }
            JsonNode copy = definition.deepCopy();
            selected.set(name, copy);
            LinkedHashSet<String> nested = new LinkedHashSet<>();
            collectDefRefs(copy, nested);
            for (String child : nested) if (!visited.contains(child)) pending.add(child);
        }
        return selected;
    }

    private static void collectDefRefs(JsonNode node, Set<String> names) {
        if (node == null) return;
        if (node.isObject()) {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isTextual() && ref.asText().startsWith("#/$defs/")) {
                names.add(pointerTokenDecode(ref.asText().substring("#/$defs/".length())));
            }
            var fields = node.properties().iterator();
            while (fields.hasNext()) collectDefRefs(fields.next().getValue(), names);
        } else if (node.isArray()) {
            for (JsonNode child : node) collectDefRefs(child, names);
        }
    }

    private static String pointerTokenDecode(String value) {
        return value.replace("~1", "/").replace("~0", "~");
    }

    private static String pointerToken(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }

    private static ObjectNode buildDefs(JsonNode document, boolean swagger2, List<String> warnings) {
        JsonNode schemas = swagger2
                ? document.path("definitions")
                : document.path("components").path("schemas");
        ObjectNode defs = JSON.createObjectNode();
        if (!schemas.isObject()) return defs;
        schemas.properties()
                .iterator()
                .forEachRemaining(entry -> defs.set(
                        entry.getKey(), safeSchema(entry.getValue(), swagger2, warnings, "schema " + entry.getKey())));
        return defs;
    }

    private static ObjectNode safeSchema(JsonNode schema, boolean swagger2, List<String> warnings, String context) {
        ObjectNode normalized = normalizeSchema(schema, swagger2);
        sanitizeSchemaReferences(normalized, warnings, context);
        return normalized;
    }

    /**
     * Imported schemas are served to arbitrary MCP clients. Leaving an external JSON-Schema reference in the
     * generated Tool schema could make a client-side validator fetch attacker-controlled URLs even though Clever
     * itself never dereferences them. Keep only the local $defs references produced by this importer.
     */
    private static void sanitizeSchemaReferences(JsonNode node, List<String> warnings, String context) {
        if (node == null) return;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (String key : List.of("$ref", "$dynamicRef")) {
                JsonNode ref = object.get(key);
                if (ref != null && ref.isTextual() && !ref.asText().startsWith("#/$defs/")) {
                    String value = ref.asText();
                    object.remove(key);
                    warnings.add(context + ": schema " + key + " '" + value
                            + "' was omitted; imported MCP Tool schemas only retain local component references");
                }
            }
            JsonNode id = object.get("$id");
            if (id != null && id.isTextual() && isAbsoluteUri(id.asText())) {
                object.remove("$id");
                warnings.add(context + ": external schema $id was omitted to prevent reference rebasing");
            }
            JsonNode schemaDialect = object.get("$schema");
            if (schemaDialect != null && schemaDialect.isTextual() && isAbsoluteUri(schemaDialect.asText())) {
                object.remove("$schema");
            }
            var fields = object.properties().iterator();
            while (fields.hasNext()) sanitizeSchemaReferences(fields.next().getValue(), warnings, context);
        } else if (node.isArray()) {
            for (JsonNode child : node) sanitizeSchemaReferences(child, warnings, context);
        }
    }

    private static boolean isAbsoluteUri(String value) {
        try {
            return URI.create(value).isAbsolute();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:990", ignored);
            return false;
        }
    }

    private static ParameterSerialization parameterSerialization(
            JsonNode parameter, String location, List<String> warnings, String toolName, String parameterName) {
        String defaultStyle = ("query".equals(location) || "cookie".equals(location) || "formData".equals(location))
                ? "form"
                : "simple";
        String style = text(parameter, "style");
        Boolean collectionExplode = null;
        String collectionFormat = text(parameter, "collectionFormat");
        if (style == null && collectionFormat != null) {
            switch (collectionFormat) {
                case "multi" -> {
                    style = "form";
                    collectionExplode = true;
                }
                case "csv" -> {
                    style = defaultStyle;
                    collectionExplode = false;
                }
                case "ssv" -> {
                    if ("query".equals(location) || "formData".equals(location)) {
                        style = "spaceDelimited";
                        collectionExplode = false;
                    } else
                        warnings.add(toolName + ": " + location + " parameter '" + parameterName
                                + "' uses Swagger collectionFormat=ssv; falling back to csv/simple serialization");
                }
                case "pipes" -> {
                    if ("query".equals(location) || "formData".equals(location)) {
                        style = "pipeDelimited";
                        collectionExplode = false;
                    } else
                        warnings.add(toolName + ": " + location + " parameter '" + parameterName
                                + "' uses Swagger collectionFormat=pipes; falling back to csv/simple serialization");
                }
                case "tsv" ->
                    warnings.add(
                            toolName + ": parameter '" + parameterName
                                    + "' uses Swagger collectionFormat=tsv, which is not represented by OpenAPI 3 serialization; falling back to csv/form");
                default ->
                    warnings.add(
                            toolName + ": parameter '" + parameterName + "' uses unsupported Swagger collectionFormat="
                                    + collectionFormat + "; falling back to defaults");
            }
        }
        if (style == null) style = defaultStyle;
        Set<String> allowed =
                switch (location) {
                    case "path" -> Set.of("simple", "label", "matrix");
                    case "query", "formData" -> Set.of("form", "spaceDelimited", "pipeDelimited", "deepObject");
                    case "header" -> Set.of("simple");
                    case "cookie" -> Set.of("form");
                    default -> Set.of(defaultStyle);
                };
        if (!allowed.contains(style)) {
            warnings.add(toolName + ": " + location + " parameter '" + parameterName + "' uses unsupported style="
                    + style + "; falling back to " + defaultStyle);
            style = defaultStyle;
            collectionExplode = null;
        }
        boolean defaultExplode = "form".equals(style);
        boolean explode = parameter.has("explode")
                ? parameter.path("explode").asBoolean(defaultExplode)
                : collectionExplode != null ? collectionExplode : defaultExplode;
        if ("deepObject".equals(style) && !explode) {
            warnings.add(toolName + ": query parameter '" + parameterName
                    + "' uses deepObject with explode=false; OpenAPI deepObject is treated as explode=true");
            explode = true;
        }
        boolean allowReserved =
                "query".equals(location) && parameter.path("allowReserved").asBoolean(false);
        return new ParameterSerialization(style, explode, allowReserved);
    }

    private static void putParameterMapping(
            ObjectNode mapping, String argument, String wireName, ParameterSerialization serialization) {
        ObjectNode spec = mapping.putObject(argument);
        spec.put("name", wireName);
        spec.put("style", serialization.style());
        spec.put("explode", serialization.explode());
        if (serialization.allowReserved()) spec.put("allow_reserved", true);
    }

    private static ObjectNode normalizeSchema(JsonNode schema, boolean swagger2) {
        if (schema == null || schema.isNull()) return JSON.createObjectNode();
        if (schema.isBoolean()) {
            ObjectNode result = JSON.createObjectNode();
            if (!schema.asBoolean()) result.set("not", JSON.createObjectNode());
            return result;
        }
        if (!schema.isObject()) return JSON.createObjectNode();
        ObjectNode result = ((ObjectNode) schema).deepCopy();
        rewriteRefs(result, swagger2);
        if (result.has("nullable") || result.has("x-nullable")) normalizeNullable(result);
        normalizeExclusiveBounds(result);
        if (swagger2 && "file".equals(text(result, "type"))) {
            result.put("type", "string");
            result.put("format", "binary");
        }
        normalizeChildren(result, swagger2);
        return result;
    }

    private static void normalizeChildren(ObjectNode node, boolean swagger2) {
        JsonNode properties = node.get("properties");
        if (properties != null && properties.isObject()) {
            ObjectNode copy = JSON.createObjectNode();
            properties
                    .properties()
                    .iterator()
                    .forEachRemaining(entry -> copy.set(entry.getKey(), normalizeSchema(entry.getValue(), swagger2)));
            node.set("properties", copy);
        }
        if (node.has("items")) node.set("items", normalizeSchema(node.get("items"), swagger2));
        for (String key : List.of("allOf", "oneOf", "anyOf", "prefixItems")) {
            JsonNode array = node.get(key);
            if (array != null && array.isArray()) {
                ArrayNode normalized = JSON.createArrayNode();
                for (JsonNode child : array) normalized.add(normalizeSchema(child, swagger2));
                node.set(key, normalized);
            }
        }
        JsonNode additional = node.get("additionalProperties");
        if (additional != null && additional.isObject())
            node.set("additionalProperties", normalizeSchema(additional, swagger2));
    }

    private static void normalizeNullable(ObjectNode schema) {
        boolean nullable =
                schema.path("nullable").asBoolean(schema.path("x-nullable").asBoolean(false));
        schema.remove("nullable");
        schema.remove("x-nullable");
        if (!nullable) return;
        JsonNode type = schema.get("type");
        if (type != null && type.isTextual()) {
            ArrayNode types = JSON.createArrayNode();
            types.add(type.asText());
            types.add("null");
            schema.set("type", types);
            return;
        }
        if (type != null && type.isArray()) {
            boolean hasNull = false;
            for (JsonNode value : type) if ("null".equals(value.asText())) hasNull = true;
            if (!hasNull) ((ArrayNode) type).add("null");
            return;
        }
        // OAS 3.0 commonly combines nullable with $ref/composition and no explicit type. Represent that
        // faithfully in JSON Schema rather than silently dropping nullability.
        ObjectNode nonNull = schema.deepCopy();
        schema.removeAll();
        ArrayNode anyOf = schema.putArray("anyOf");
        anyOf.add(nonNull);
        anyOf.addObject().put("type", "null");
    }

    private static void normalizeExclusiveBounds(ObjectNode schema) {
        JsonNode exclusiveMinimum = schema.get("exclusiveMinimum");
        if (exclusiveMinimum != null && exclusiveMinimum.isBoolean()) {
            if (exclusiveMinimum.asBoolean(false) && schema.has("minimum")) {
                schema.set("exclusiveMinimum", schema.get("minimum").deepCopy());
                schema.remove("minimum");
            } else {
                schema.remove("exclusiveMinimum");
            }
        }
        JsonNode exclusiveMaximum = schema.get("exclusiveMaximum");
        if (exclusiveMaximum != null && exclusiveMaximum.isBoolean()) {
            if (exclusiveMaximum.asBoolean(false) && schema.has("maximum")) {
                schema.set("exclusiveMaximum", schema.get("maximum").deepCopy());
                schema.remove("maximum");
            } else {
                schema.remove("exclusiveMaximum");
            }
        }
    }

    private static void rewriteRefs(JsonNode node, boolean swagger2) {
        if (node == null) return;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            JsonNode ref = object.get("$ref");
            if (ref != null && ref.isTextual()) {
                String value = ref.asText();
                String prefix = swagger2 ? "#/definitions/" : "#/components/schemas/";
                if (value.startsWith(prefix)) object.put("$ref", "#/$defs/" + value.substring(prefix.length()));
            }
            object.values().iterator().forEachRemaining(child -> rewriteRefs(child, swagger2));
        } else if (node.isArray()) {
            node.values().iterator().forEachRemaining(child -> rewriteRefs(child, swagger2));
        }
    }

    private static JsonNode resolveObjectRef(JsonNode document, JsonNode value, List<String> warnings, String context) {
        if (value == null || !value.isObject() || !value.has("$ref")) return value;
        String ref = text(value, "$ref");
        if (ref == null) return value;
        if (!ref.startsWith("#/")) {
            warnings.add(context + ": external $ref '" + ref + "' is not fetched for SSRF/supply-chain safety");
            return null;
        }
        JsonNode resolved = pointer(document, ref.substring(1));
        if (resolved == null || resolved.isMissingNode()) {
            warnings.add(context + ": unresolved local $ref '" + ref + "'");
            return null;
        }
        // OpenAPI 3.1 allows useful siblings next to $ref (for example summary/description). Preserve them
        // without mutating the source document. OpenAPI 3.0 callers also benefit from the conservative merge.
        if (resolved.isObject() && value.size() > 1) {
            ObjectNode merged = ((ObjectNode) resolved).deepCopy();
            var siblings = value.properties().iterator();
            while (siblings.hasNext()) {
                var sibling = siblings.next();
                if (!"$ref".equals(sibling.getKey()))
                    merged.set(sibling.getKey(), sibling.getValue().deepCopy());
            }
            return merged;
        }
        return resolved;
    }

    private static JsonNode pointer(JsonNode root, String pointer) {
        try {
            return root.at(pointer);
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1220", ignored);
            return null;
        }
    }

    private static String resolveBaseUrl(
            JsonNode document,
            JsonNode pathItem,
            JsonNode operation,
            String override,
            String documentBaseUri,
            boolean swagger2,
            List<String> warnings) {
        if (override != null && !override.isBlank()) return absoluteHttpUrl(override, "base_url override");
        if (swagger2) {
            String host = text(document, "host");
            if (host == null) return null;
            String scheme = document.path("schemes").isArray()
                            && !document.path("schemes").isEmpty()
                    ? document.path("schemes").get(0).asText("https")
                    : "https";
            String basePath = text(document, "basePath");
            return absoluteHttpUrl(scheme + "://" + host + (basePath == null ? "" : basePath), "Swagger base URL");
        }
        for (JsonNode owner : List.of(operation, pathItem, document)) {
            if (owner == null) continue;
            JsonNode servers = owner.path("servers");
            if (!servers.isArray() || servers.isEmpty()) continue;
            JsonNode server = servers.get(0);
            String raw = text(server, "url");
            if (raw == null) return null;
            raw = renderServerVariables(raw, server.path("variables"), warnings);
            if (isAbsoluteHttp(raw)) return absoluteHttpUrl(raw, "OpenAPI server URL");
            String resolved = resolveAgainstDocument(raw, documentBaseUri);
            if (resolved != null) return absoluteHttpUrl(resolved, "OpenAPI server URL");
            warnings.add("Relative OpenAPI server URL '" + raw
                    + "' requires a remote source_url/document_base_url or explicit base_url override");
            // A servers array at the nearest scope overrides parent scopes. Do not silently fall back to a root server
            // merely because Clever lacks the referring-document URI required to resolve this more specific server.
            return null;
        }
        // OAS 3.x defines a default root Server Object with url="/" when servers is absent or empty.
        String defaultServer = resolveAgainstDocument("/", documentBaseUri);
        if (defaultServer != null) return absoluteHttpUrl(defaultServer, "OpenAPI default server URL");
        return null;
    }

    private static String resolveAgainstDocument(String raw, String documentBaseUri) {
        if (raw == null || raw.isBlank() || documentBaseUri == null || documentBaseUri.isBlank()) return null;
        try {
            URI base = URI.create(documentBaseUri);
            if (!base.isAbsolute()
                    || base.getHost() == null
                    || !("http".equalsIgnoreCase(base.getScheme()) || "https".equalsIgnoreCase(base.getScheme()))
                    || base.getRawUserInfo() != null
                    || base.getRawFragment() != null) return null;
            URI resolved = base.resolve(raw);
            if (resolved.getHost() == null || resolved.getRawQuery() != null || resolved.getRawFragment() != null)
                return null;
            return resolved.toASCIIString();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1282", ignored);
            return null;
        }
    }

    private static String renderServerVariables(String raw, JsonNode variables, List<String> warnings) {
        String rendered = raw;
        if (variables != null && variables.isObject()) {
            var fields = variables.properties().iterator();
            while (fields.hasNext()) {
                var entry = fields.next();
                String defaultValue = text(entry.getValue(), "default");
                if (defaultValue != null) rendered = rendered.replace("{" + entry.getKey() + "}", defaultValue);
            }
        }
        if (rendered.contains("{")) warnings.add("OpenAPI server URL still contains unresolved variables: " + raw);
        return rendered;
    }

    private static String absoluteHttpUrl(String raw, String field) {
        try {
            URI uri = URI.create(raw);
            if (!isAbsoluteHttp(raw)
                    || uri.getHost() == null
                    || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) throw new IllegalArgumentException();
            return stripTrailingSlash(raw);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1312", e);
            throw new IllegalArgumentException(field + " must be an absolute http/https URL");
        }
    }

    private static boolean isAbsoluteHttp(String raw) {
        try {
            URI uri = URI.create(raw);
            return uri.getHost() != null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1324", e);
            return false;
        }
    }

    private static String joinUrl(String baseUrl, String path) {
        return stripTrailingSlash(baseUrl) + (path.startsWith("/") ? path : "/" + path);
    }

    private static String stripTrailingSlash(String value) {
        String result = value;
        while (result.length() > 1 && result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    private static String originAllowlist(String raw) {
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() == null) return null;
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1346", e);
            return null;
        }
    }

    private static JsonNode swaggerParameterSchema(JsonNode parameter) {
        if (parameter == null) return null;
        JsonNode schema = parameter.get("schema");
        if (schema != null) return schema;
        ObjectNode result = JSON.createObjectNode();
        for (String key : List.of(
                "type",
                "format",
                "items",
                "enum",
                "default",
                "minimum",
                "maximum",
                "minLength",
                "maxLength",
                "pattern")) {
            if (parameter.has(key)) result.set(key, parameter.get(key).deepCopy());
        }
        return result;
    }

    private static JsonNode firstContentSchema(JsonNode content) {
        if (content == null || !content.isObject() || content.isEmpty()) return null;
        String type = chooseContentType(content);
        JsonNode media = content.get(type);
        return media == null ? null : media.get("schema");
    }

    private static String chooseContentType(JsonNode content) {
        for (String preferred :
                List.of("application/json", "application/x-www-form-urlencoded", "multipart/form-data", "text/plain")) {
            if (content.has(preferred)) return preferred;
        }
        return content.propertyNames().iterator().next();
    }

    private static void addDefaultBodyEncoding(
            JsonNode document,
            JsonNode sourceSchema,
            ObjectNode normalizedSchema,
            String contentType,
            ObjectNode encoding,
            List<String> warnings,
            String toolName) {
        String lower = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("application/x-www-form-urlencoded") && !lower.startsWith("multipart/form-data")) return;

        JsonNode schemaForProperties = sourceSchema;
        if (schemaForProperties != null && schemaForProperties.isObject() && schemaForProperties.has("$ref")) {
            JsonNode resolved =
                    resolveObjectRef(document, schemaForProperties, warnings, toolName + " request body schema");
            if (resolved != null) schemaForProperties = resolved;
        }
        JsonNode sourceProperties = schemaForProperties == null ? null : schemaForProperties.get("properties");
        JsonNode normalizedProperties = normalizedSchema.get("properties");
        JsonNode properties =
                sourceProperties != null && sourceProperties.isObject() ? sourceProperties : normalizedProperties;
        if (properties == null || !properties.isObject()) return;

        var fields = properties.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (encoding.has(entry.getKey())) continue;
            ObjectNode metadata = encoding.putObject(entry.getKey());
            metadata.put("name", entry.getKey());
            metadata.put("style", "form");
            metadata.put("explode", true);
            if (lower.startsWith("multipart/form-data")) {
                metadata.put("content_type", defaultMultipartContentType(entry.getValue()));
            }
        }
    }

    private static String defaultMultipartContentType(JsonNode schema) {
        if (schema == null || !schema.isObject()) return "text/plain";
        String format = text(schema, "format");
        if ("binary".equals(format) || "byte".equals(format) || "base64".equals(format))
            return "application/octet-stream";
        String type = text(schema, "type");
        if ("object".equals(type)) return "application/json";
        if ("array".equals(type)) {
            JsonNode items = schema.get("items");
            String itemType = items == null ? null : text(items, "type");
            if ("object".equals(itemType) || "array".equals(itemType)) return "application/json";
            String itemFormat = items == null ? null : text(items, "format");
            if ("binary".equals(itemFormat) || "byte".equals(itemFormat) || "base64".equals(itemFormat)) {
                return "application/octet-stream";
            }
            return "text/plain";
        }
        return "text/plain";
    }

    private static ObjectNode encodingMetadata(JsonNode encoding, List<String> warnings, String toolName) {
        ObjectNode result = JSON.createObjectNode();
        if (encoding == null || encoding.isNull()) return result;
        if (!encoding.isObject()) {
            warnings.add(toolName + ": requestBody encoding must be an object and was ignored");
            return result;
        }
        var fields = encoding.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!entry.getValue().isObject()) continue;
            JsonNode value = entry.getValue();
            ObjectNode metadata = result.putObject(entry.getKey());
            metadata.put("name", entry.getKey());
            String style = text(value, "style");
            if (style == null) style = "form";
            if (!Set.of("form", "spaceDelimited", "pipeDelimited", "deepObject").contains(style)) {
                warnings.add(toolName + ": requestBody encoding for '" + entry.getKey() + "' uses unsupported style="
                        + style + "; falling back to form");
                style = "form";
            }
            metadata.put("style", style);
            metadata.put(
                    "explode",
                    value.has("explode")
                            ? value.path("explode").asBoolean("form".equals(style))
                            : "form".equals(style));
            if (value.path("allowReserved").asBoolean(false)) metadata.put("allow_reserved", true);
            putIfText(metadata, "content_type", text(value, "contentType"));
            if (value.path("headers").isObject() && !value.path("headers").isEmpty()) {
                warnings.add(
                        toolName + ": requestBody encoding headers for '" + entry.getKey()
                                + "' are not synthesized because OpenAPI Header Objects describe schemas, not credential values");
            }
        }
        return result;
    }

    private static String bodyMode(String contentType) {
        if (contentType == null) return "json";
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (lower.contains("json") || lower.endsWith("+json")) return "json";
        if (lower.startsWith("application/x-www-form-urlencoded")) return "form";
        if (lower.startsWith("multipart/form-data")) return "multipart";
        return "raw";
    }

    private static String firstMediaType(JsonNode primary, JsonNode fallback, String defaultValue) {
        if (primary != null && primary.isArray() && !primary.isEmpty())
            return primary.get(0).asText(defaultValue);
        if (fallback != null && fallback.isArray() && !fallback.isEmpty())
            return fallback.get(0).asText(defaultValue);
        return defaultValue;
    }

    private static String argumentName(String parameterName, String location, Set<String> used) {
        if (!used.contains(parameterName)) return parameterName;
        return uniqueArgument(location + "_" + parameterName, location, used);
    }

    private static String uniqueArgument(String candidate, String prefix, Set<String> used) {
        String value = candidate;
        int index = 2;
        while (used.contains(value)) value = prefix + "_" + candidate + "_" + index++;
        return value;
    }

    private static String uniqueName(String candidate, Set<String> used) {
        if (!used.contains(candidate)) return candidate;
        int index = 2;
        String value;
        do {
            String suffix = "_" + index++;
            String base = candidate.length() + suffix.length() <= 128
                    ? candidate
                    : candidate.substring(0, Math.max(1, 128 - suffix.length()));
            value = base + suffix;
        } while (used.contains(value));
        return value;
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String value = raw.trim().replaceAll("[^A-Za-z0-9_.-]+", "_");
        value = value.replaceAll("_+", "_");
        value = value.replaceAll("^[_.-]+|[_.-]+$", "");
        return value.length() <= 128 ? value : value.substring(0, 128);
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        if (value == null || !value.isValueNode()) return null;
        String text = value.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) return value;
        }
        return null;
    }

    private static ObjectNode copyObject(JsonNode node) {
        return node != null && node.isObject() ? ((ObjectNode) node).deepCopy() : JSON.createObjectNode();
    }

    private static void putIfText(ObjectNode target, String field, String value) {
        if (value != null) target.put(field, value);
    }

    private static void addUnique(ArrayNode target, String value) {
        for (JsonNode existing : target) if (value.equals(existing.asText())) return;
        target.add(value);
    }

    private record NodeFrame(JsonNode node, int depth, boolean exit) {}

    public record Options(
            String baseUrlOverride,
            String namePrefix,
            boolean includeDeprecated,
            JsonNode authOverrides,
            ArrayNode tags,
            Long timeoutMs,
            boolean exposePassthrough,
            int maxTools,
            Set<String> includeOperations,
            Set<String> excludeOperations,
            Set<String> includeTags,
            Set<String> excludeTags,
            String documentBaseUri) {
        public Options(
                String baseUrlOverride,
                String namePrefix,
                boolean includeDeprecated,
                JsonNode authOverrides,
                ArrayNode tags,
                Long timeoutMs,
                boolean exposePassthrough,
                int maxTools,
                Set<String> includeOperations,
                Set<String> excludeOperations,
                Set<String> includeTags,
                Set<String> excludeTags) {
            this(
                    baseUrlOverride,
                    namePrefix,
                    includeDeprecated,
                    authOverrides,
                    tags,
                    timeoutMs,
                    exposePassthrough,
                    maxTools,
                    includeOperations,
                    excludeOperations,
                    includeTags,
                    excludeTags,
                    null);
        }

        public Options(
                String baseUrlOverride,
                String namePrefix,
                boolean includeDeprecated,
                JsonNode authOverrides,
                ArrayNode tags,
                Long timeoutMs,
                boolean exposePassthrough,
                int maxTools) {
            this(
                    baseUrlOverride,
                    namePrefix,
                    includeDeprecated,
                    authOverrides,
                    tags,
                    timeoutMs,
                    exposePassthrough,
                    maxTools,
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    null);
        }

        public Options(
                String baseUrlOverride,
                String namePrefix,
                boolean includeDeprecated,
                JsonNode authOverrides,
                ArrayNode tags,
                Long timeoutMs,
                boolean exposePassthrough) {
            this(
                    baseUrlOverride,
                    namePrefix,
                    includeDeprecated,
                    authOverrides,
                    tags,
                    timeoutMs,
                    exposePassthrough,
                    2048);
        }

        public Options {
            namePrefix = namePrefix == null ? "" : sanitizeName(namePrefix);
            if (!namePrefix.isBlank() && !namePrefix.endsWith("_")) namePrefix += "_";
            authOverrides = authOverrides == null ? JSON.createObjectNode() : authOverrides.deepCopy();
            tags = tags == null ? JSON.createArrayNode() : tags.deepCopy();
            includeOperations = immutableSelectors(includeOperations, "include_operations");
            excludeOperations = immutableSelectors(excludeOperations, "exclude_operations");
            includeTags = immutableSelectors(includeTags, "include_tags");
            excludeTags = immutableSelectors(excludeTags, "exclude_tags");
            if (documentBaseUri != null && !documentBaseUri.isBlank()) {
                try {
                    URI base = URI.create(documentBaseUri);
                    if (!base.isAbsolute()
                            || base.getHost() == null
                            || !("http".equalsIgnoreCase(base.getScheme())
                                    || "https".equalsIgnoreCase(base.getScheme()))
                            || base.getRawUserInfo() != null
                            || base.getRawFragment() != null) throw new IllegalArgumentException();
                    documentBaseUri = base.toASCIIString();
                } catch (Exception invalid) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java:1672",
                            invalid);
                    throw new IllegalArgumentException(
                            "document_base_url must be an absolute http/https URI without user-info or fragment");
                }
            } else documentBaseUri = null;
            if (timeoutMs != null && timeoutMs <= 0) throw new IllegalArgumentException("timeout_ms must be positive");
            if (maxTools <= 0 || maxTools > 10_000)
                throw new IllegalArgumentException("max_tools must be between 1 and 10000");
        }

        public static Options defaults() {
            return new Options(null, "", false, null, null, null, true, 2048);
        }

        private static Set<String> immutableSelectors(Set<String> raw, String field) {
            if (raw == null || raw.isEmpty()) return Set.of();
            LinkedHashSet<String> result = new LinkedHashSet<>();
            for (String value : raw) {
                if (value == null || value.isBlank())
                    throw new IllegalArgumentException(field + " must contain non-empty strings");
                if (result.size() >= 10_000) throw new IllegalArgumentException(field + " exceeds 10000 entries");
                result.add(value.trim());
            }
            return java.util.Collections.unmodifiableSet(result);
        }
    }

    public record ToolDefinition(
            String name,
            String displayName,
            String url,
            String requestType,
            String description,
            JsonNode headers,
            JsonNode inputSchema,
            JsonNode outputSchema,
            JsonNode annotations,
            JsonNode tags,
            String authType,
            JsonNode authConfig,
            Long timeoutMs,
            String baseUrl,
            String pathTemplate,
            JsonNode queryMapping,
            JsonNode headerMapping,
            JsonNode cookieMapping,
            String bodyMode,
            String bodyArgument,
            String bodyContentType,
            boolean exposePassthrough,
            JsonNode allowlist,
            boolean enabled) {
        ToolDefinition withName(String value) {
            return new ToolDefinition(
                    value,
                    displayName,
                    url,
                    requestType,
                    description,
                    headers,
                    inputSchema,
                    outputSchema,
                    annotations,
                    tags,
                    authType,
                    authConfig,
                    timeoutMs,
                    baseUrl,
                    pathTemplate,
                    queryMapping,
                    headerMapping,
                    cookieMapping,
                    bodyMode,
                    bodyArgument,
                    bodyContentType,
                    exposePassthrough,
                    allowlist,
                    enabled);
        }
    }

    public record Result(String version, String title, List<ToolDefinition> tools, List<String> warnings) {}

    private record ParameterSerialization(String style, boolean explode, boolean allowReserved) {}

    private record BodySpec(String mode, String argument, String contentType) {
        static BodySpec none() {
            return new BodySpec("none", null, null);
        }
    }

    private record SecurityPlan(String authType, JsonNode authConfig, boolean usable) {
        static SecurityPlan open() {
            return new SecurityPlan(null, JSON.createObjectNode(), true);
        }
    }

    private record SchemePlan(String name, SecurityPlan plan) {}
}
