package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Opt-in local REST Tool Preview. No HTTP client, Tool executor, OAuth token
 * provider or Tool plugin pipeline is accessible: preview cannot dispatch.
 * Federated resolution and preview_safe plugin execution are not supported yet.
 */
public final class LocalToolPreviewApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader STRICT_REQUEST = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final BoundedJsonSchemaValidator VALIDATOR = new BoundedJsonSchemaValidator();
    private static final int MAX_PREVIEW_BODY_BYTES = 8 * 1024 * 1024;
    private static final List<String> ANNOTATION_HINTS = List.of(
            "readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint");

    private final LocalCatalogStore catalog;
    private final AuthService auth;
    private final boolean enabled;

    public LocalToolPreviewApi(LocalCatalogStore catalog, AuthService auth, boolean enabled) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.enabled = enabled;
    }

    /** Clever-specific setting takes precedence over the ContextForge alias; default is disabled. */
    public static LocalToolPreviewApi fromSystem(LocalCatalogStore catalog, AuthService auth) {
        String raw = System.getenv("CLEVER_TOOL_PREVIEW_ENABLED");
        if (raw == null || raw.isBlank()) raw = System.getenv("MCPGATEWAY_TOOL_PREVIEW_ENABLED");
        return new LocalToolPreviewApi(catalog, auth, "true".equalsIgnoreCase(raw));
    }

    public void register(Router router) {
        if (!enabled) return; // no registered route means HTTP 404
        router.post("/tools/preview/{name}", this::preview);
        router.post("/v1/tools/preview/{name}", this::preview);
    }

    private GatewayResponse preview(GatewayRequest request) {
        final Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException invalid) {
            return unauthorized();
        }
        if (!principal.authenticated()) return unauthorized();
        if (!principal.hasPermission("tools.preview")) {
            return error(403, "Missing permission: tools.preview");
        }
        try {
            String name = request.pathParam("name");
            if (name == null || name.isBlank()) return error(404, "Tool not found");
            LocalToolRecord tool = catalog.findToolByName(name).orElse(null);
            if (tool == null || !tool.enabled()
                    || !PermissionPolicy.can(principal, "tools.preview",
                            tool.visibility(), tool.teamId(), tool.ownerId())) {
                return error(404, "Tool not found");
            }

            ObjectNode arguments = arguments(request);
            JsonNode inputSchema = tool.inputSchema() == null
                    ? JSON.createObjectNode().put("type", "object") : tool.inputSchema();
            BoundedJsonSchemaValidator.Validation result = VALIDATOR.validate(inputSchema, arguments);
            ObjectNode response = JSON.createObjectNode();
            response.put("validated", result.valid());
            response.set("resolved_arguments", arguments);
            ObjectNode target = response.putObject("target");
            target.put("kind", "local");
            // Never reveal registered URLs, request headers or authentication.
            target.putNull("gateway_name");
            ObjectNode annotations = response.putObject("annotations");
            for (String hint : ANNOTATION_HINTS) {
                JsonNode value = tool.annotations() == null ? null : tool.annotations().get(hint);
                if (value != null && value.isBoolean()) annotations.put(hint, value.booleanValue());
                else annotations.putNull(hint);
            }
            response.putArray("pre_hooks_run"); // never run unsafe Tool hooks
            ArrayNode warnings = response.putArray("warnings");
            if (!result.valid()) {
                if (result.violations().isEmpty()) {
                    warnings.addObject().put("code", "invalid_arguments");
                } else {
                    for (BoundedJsonSchemaValidator.Violation violation :
                            result.violations().stream().limit(16).toList()) {
                        // Expose schema locations and keywords, not user values.
                        warnings.addObject().put("code", "invalid_arguments")
                                .put("path", violation.path()).put("keyword", violation.keyword());
                    }
                }
            }
            return GatewayResponse.json(200, response.toString()).withNoStore();
        } catch (IllegalArgumentException | IOException invalid) {
            return error(400, "Invalid Tool preview request");
        } catch (Exception unavailable) {
            return error(500, "Tool preview unavailable");
        }
    }

    private static ObjectNode arguments(GatewayRequest request) throws IOException {
        byte[] bytes = request.body();
        if (bytes.length == 0) return JSON.createObjectNode();
        if (bytes.length > MAX_PREVIEW_BODY_BYTES) {
            throw new IllegalArgumentException("Tool preview body exceeds size limit");
        }
        List<String> types = request.headerValues("content-type");
        if (types.size() != 1 || !isJsonContentType(types.getFirst())) {
            throw new IllegalArgumentException("Tool preview requires application/json");
        }
        try (Reader utf8 = new InputStreamReader(new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            JsonNode parsed = STRICT_REQUEST.readValue(utf8);
            if (!(parsed instanceof ObjectNode object)) {
                throw new IllegalArgumentException("Tool preview must be a JSON object");
            }
            JsonNode value = object.get("arguments");
            if (value == null) return JSON.createObjectNode();
            if (!(value instanceof ObjectNode args)) {
                throw new IllegalArgumentException("arguments must be a JSON object");
            }
            return args.deepCopy();
        }
    }

    private static boolean isJsonContentType(String raw) {
        String[] parts = raw.toLowerCase(Locale.ROOT).split(";", -1);
        if (!"application/json".equals(parts[0].trim())) return false;
        if (parts.length == 1) return true;
        return parts.length == 2 && "charset=utf-8".equals(parts[1].trim().replace(" ", ""));
    }

    private static GatewayResponse unauthorized() {
        GatewayResponse base = error(401, "Authentication required");
        Map<String, String> headers = new LinkedHashMap<>(base.headers());
        headers.put("www-authenticate", "Bearer");
        return base.withHeaders(headers);
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status,
                JSON.createObjectNode().put("error", message).toString()).withNoStore();
    }
}
