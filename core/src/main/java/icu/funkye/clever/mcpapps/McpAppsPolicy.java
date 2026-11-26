package icu.funkye.clever.mcpapps;

import icu.funkye.clever.security.ResourceUriCanonicalizer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Security policy for the MCP Apps UI extension. This class is intentionally storage-neutral so the same
 * validation is reused by local catalog writes, federation ingest and future AppBridge session creation.
 */
public final class McpAppsPolicy {
    public static final String EXTENSION_ID = "io.modelcontextprotocol/ui";
    public static final String EXTENSION_VERSION = "2026-01-26";
    public static final String RESOURCE_MIME_TYPE = "text/html;profile=mcp-app";

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Set<String> VISIBILITIES = Set.of("model", "app");
    private static final Set<String> RESOURCE_PERMISSION_KEYS =
            Set.of("camera", "microphone", "geolocation", "clipboardWrite");
    private static final Set<String> CSP_KEYS =
            Set.of("baseUriDomains", "connectDomains", "frameDomains", "resourceDomains");
    private static final Set<String> HTTP_CSP_SCHEMES = Set.of("http", "https");
    private static final Set<String> CONNECT_CSP_SCHEMES = Set.of("http", "https", "ws", "wss");
    private static final Set<String> FORBIDDEN_CSP =
            Set.of("*", "javascript:", "file:", "data:", "'unsafe-inline'", "'unsafe-eval'");

    private final boolean enabled;

    public McpAppsPolicy(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    /** Stable MCP Apps server capability advertised under ServerCapabilities.extensions. */
    public ObjectNode capability() {
        if (!enabled) return JSON.createObjectNode();
        ObjectNode ui = JSON.createObjectNode();
        ui.putArray("mimeTypes").add(RESOURCE_MIME_TYPE);
        return ui;
    }

    public void validateToolExtensionMetadata(JsonNode extensionMetadata) {
        JsonNode ui = uiMetadata(extensionMetadata, false);
        if (ui == null) return;
        requireEnabled();
        toolVisibility(ui);
        if (ui.has("csp") || ui.has("permissions")) {
            throw new IllegalArgumentException(
                    "MCP Apps csp and permissions belong on UI resource metadata, not tool metadata");
        }
        JsonNode resourceUri = ui.get("resourceUri");
        if (resourceUri != null && (!resourceUri.isTextual() || !validUiUri(resourceUri.asText()))) {
            throw new IllegalArgumentException("MCP Apps resourceUri must be a valid ui:// URI");
        }
    }

    public void validateUiResource(String uri, String mimeType, JsonNode extensionMetadata) {
        if (uri == null || !hasUiScheme(uri)) return;
        requireEnabled();
        if (!validUiUri(uri)) throw new IllegalArgumentException("MCP Apps resource URI must be a valid ui:// URI");
        if (!isMcpAppHtml(mimeType)) {
            throw new IllegalArgumentException("ui:// resources require " + RESOURCE_MIME_TYPE);
        }

        // Stable MCP Apps makes resource _meta.ui optional. Missing CSP means restrictive host defaults, not an
        // invalid resource, and iframe sandboxing is a host obligation rather than server-declared metadata.
        JsonNode ui = uiMetadata(extensionMetadata, false);
        if (ui == null) return;

        JsonNode csp = ui.get("csp");
        if (csp != null) {
            if (!csp.isObject()) throw new IllegalArgumentException("MCP Apps csp must be an object");
            validateCsp(csp);
        }

        JsonNode permissions = ui.get("permissions");
        if (permissions != null) validatePermissions(permissions);

        JsonNode domain = ui.get("domain");
        if (domain != null
                && (!domain.isTextual()
                        || domain.asText().isBlank()
                        || domain.asText().length() > 2048)) {
            throw new IllegalArgumentException("MCP Apps domain must be a non-empty string");
        }
        JsonNode prefersBorder = ui.get("prefersBorder");
        if (prefersBorder != null && !prefersBorder.isBoolean()) {
            throw new IllegalArgumentException("MCP Apps prefersBorder must be boolean");
        }
    }

    public boolean modelVisible(JsonNode extensionMetadata) {
        return visibleTo(extensionMetadata, "model");
    }

    public boolean appVisible(JsonNode extensionMetadata) {
        return visibleTo(extensionMetadata, "app");
    }

    private boolean visibleTo(JsonNode extensionMetadata, String audience) {
        try {
            // Data-plane audience filtering is also the last line of defense for persisted/federated metadata that
            // may predate current write-time validation. When MCP Apps is enabled, validate the complete Tool UI
            // contract (resourceUri plus resource-only fields), not just the visibility array, before surfacing or
            // resolving a Tool by name. Missing UI metadata remains the stable model+app default.
            if (enabled) validateToolExtensionMetadata(extensionMetadata);
            JsonNode ui = uiMetadata(extensionMetadata, false);
            if (ui == null) return true;
            return toolVisibility(ui).contains(audience);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/McpAppsPolicy.java:121", invalid);
            // Persisted/federated metadata may predate current validation. Data-plane visibility must fail closed
            // rather than surfacing malformed extension metadata as a list/call 500.
            return false;
        }
    }

    private static Set<String> toolVisibility(JsonNode ui) {
        Set<String> standard = visibilityField(ui.get("visibility"), "visibility");
        Set<String> legacy = visibilityField(ui.get("audience"), "audience");
        if (standard != null && legacy != null && !standard.equals(legacy)) {
            throw new IllegalArgumentException("MCP Apps visibility conflicts with legacy audience");
        }
        if (standard != null) return standard;
        if (legacy != null) return legacy;
        // MCP Apps defaults tools to both audiences when visibility is omitted.
        return VISIBILITIES;
    }

    private static Set<String> visibilityField(JsonNode value, String field) {
        if (value == null) return null;
        if (!value.isArray() || value.isEmpty()) {
            throw new IllegalArgumentException("MCP Apps " + field + " must be a non-empty array");
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode entry : value) {
            if (!entry.isTextual() || !VISIBILITIES.contains(entry.asText())) {
                throw new IllegalArgumentException("MCP Apps " + field + " entries must be model or app");
            }
            result.add(entry.asText());
        }
        return Set.copyOf(result);
    }

    private static void validatePermissions(JsonNode permissions) {
        if (!permissions.isObject()) throw new IllegalArgumentException("MCP Apps permissions must be an object");
        var fields = permissions.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!RESOURCE_PERMISSION_KEYS.contains(entry.getKey())) {
                throw new IllegalArgumentException("unsupported MCP Apps permission: " + entry.getKey());
            }
            if (entry.getValue() == null || !entry.getValue().isObject()) {
                throw new IllegalArgumentException("MCP Apps permission values must be objects");
            }
            if (!entry.getValue().isEmpty()) {
                throw new IllegalArgumentException("MCP Apps permission values must be empty objects");
            }
        }
    }

    private void requireEnabled() {
        if (!enabled) throw new IllegalArgumentException("MCP Apps support is disabled");
    }

    private static JsonNode uiMetadata(JsonNode extensionMetadata, boolean required) {
        if (extensionMetadata == null || extensionMetadata.isNull() || extensionMetadata.isMissingNode()) {
            if (required) throw new IllegalArgumentException("MCP Apps extensionMetadata is required");
            return null;
        }
        if (!extensionMetadata.isObject()) throw new IllegalArgumentException("extensionMetadata must be an object");
        JsonNode ui = extensionMetadata.get(EXTENSION_ID);
        if (ui == null) {
            if (required) throw new IllegalArgumentException("MCP Apps UI extension metadata is required");
            return null;
        }
        // Optional means the field may be absent. An explicitly present null is malformed metadata and must not be
        // degraded into the permissive "metadata omitted" default, especially for Tool audience visibility.
        if (ui.isNull() || !ui.isObject()) {
            throw new IllegalArgumentException("MCP Apps UI extension metadata must be an object");
        }
        return ui;
    }

    private static void validateCsp(JsonNode csp) {
        csp.propertyNames().iterator().forEachRemaining(key -> {
            if (!CSP_KEYS.contains(key)) throw new IllegalArgumentException("unsupported MCP Apps CSP key: " + key);
            JsonNode values = csp.get(key);
            if (!values.isArray()) throw new IllegalArgumentException("MCP Apps CSP domain lists must be arrays");
            for (JsonNode value : values) {
                if (!value.isTextual()) throw new IllegalArgumentException("MCP Apps CSP sources must be strings");
                validateCspSource(key, value.asText());
            }
        });
    }

    private static void validateCspSource(String key, String raw) {
        String value = raw == null ? "" : raw.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (value.isEmpty() || FORBIDDEN_CSP.contains(lower)) {
            throw new IllegalArgumentException("forbidden MCP Apps CSP source: " + value);
        }
        // Hosts concatenate these values into CSP directives. Reject delimiter/source-injection characters before
        // URI parsing, matching the official MCP Apps host hardening rather than assuming URI syntax is sufficient.
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == ';' || ch == '\'' || ch == '"' || Character.isWhitespace(ch)) {
                throw new IllegalArgumentException("forbidden MCP Apps CSP source: " + value);
            }
        }

        int schemeSeparator = value.indexOf("://");
        int authorityStart = schemeSeparator < 0 ? -1 : schemeSeparator + 3;
        boolean wildcard = authorityStart >= 0 && value.startsWith("*.", authorityStart);
        int firstStar = value.indexOf('*');
        if (firstStar >= 0 && (!wildcard || value.indexOf('*', firstStar + 1) >= 0)) {
            throw new IllegalArgumentException("invalid MCP Apps CSP wildcard source");
        }
        if (wildcard && !"resourceDomains".equals(key)) {
            throw new IllegalArgumentException("MCP Apps CSP wildcard is only supported for resourceDomains");
        }

        String parsedValue = wildcard
                ? value.substring(0, authorityStart) + "wildcard." + value.substring(authorityStart + 2)
                : value;
        final URI uri;
        try {
            uri = URI.create(parsedValue);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/McpAppsPolicy.java:241", e);
            throw new IllegalArgumentException("invalid MCP Apps CSP source", e);
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Set<String> allowedSchemes = "connectDomains".equals(key) ? CONNECT_CSP_SCHEMES : HTTP_CSP_SCHEMES;
        if (!allowedSchemes.contains(scheme)) {
            throw new IllegalArgumentException("unsupported MCP Apps CSP source scheme for " + key);
        }
        if (uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("invalid MCP Apps CSP source authority");
        }
        try {
            // CSP is ultimately interpreted by a browser URL parser. Reuse the same strict host canonicalizer as
            // Resource/URL policy so legacy numeric IPv4, encoded zone ids and ambiguous IDN forms cannot acquire a
            // different network meaning after this validation step.
            ResourceUriCanonicalizer.canonicalHost(uri.getHost());
        } catch (IllegalArgumentException invalidHost) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/McpAppsPolicy.java:260", invalidHost);
            throw new IllegalArgumentException("invalid MCP Apps CSP source authority", invalidHost);
        }
        if (uri.getPort() > 65_535) {
            throw new IllegalArgumentException("invalid MCP Apps CSP source port");
        }
        if (uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("MCP Apps CSP sources must be origins without query or fragment");
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new IllegalArgumentException("MCP Apps CSP sources must be origins without a path");
        }

        if (wildcard) {
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!host.startsWith("wildcard.") || host.length() == "wildcard.".length()) {
                throw new IllegalArgumentException("invalid MCP Apps CSP wildcard source");
            }
            String baseHost = ResourceUriCanonicalizer.canonicalDomain(host.substring("wildcard.".length()));
            if (ResourceUriCanonicalizer.isIpLiteral(baseHost)) {
                throw new IllegalArgumentException("MCP Apps CSP wildcard source must target a DNS domain");
            }
        }
    }

    private static boolean hasUiScheme(String raw) {
        if (raw == null) return false;
        String value = raw.trim();
        int colon = value.indexOf(':');
        return colon == 2 && value.regionMatches(true, 0, "ui", 0, 2);
    }

    private static boolean validUiUri(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String value = raw.trim();
        if (!value.regionMatches(true, 0, "ui://", 0, 5)) return false;
        try {
            URI uri = URI.create(value);
            return "ui".equalsIgnoreCase(uri.getScheme())
                    && ((uri.getHost() != null && !uri.getHost().isBlank())
                            || (uri.getPath() != null && !uri.getPath().isBlank()));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/McpAppsPolicy.java:304", e);
            return false;
        }
    }

    private static boolean isMcpAppHtml(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) return false;
        String[] parts = mimeType.split(";", -1);
        if (!"text/html".equalsIgnoreCase(parts[0].trim())) return false;
        boolean profileSeen = false;
        for (int i = 1; i < parts.length; i++) {
            String parameter = parts[i].trim();
            if (parameter.isEmpty()) continue;
            int equals = parameter.indexOf('=');
            if (equals <= 0) continue;
            String key = parameter.substring(0, equals).trim();
            if (!"profile".equalsIgnoreCase(key)) continue;
            // A duplicated profile parameter is ambiguous across MIME parsers. Reject it even when both values are
            // mcp-app; the security-sensitive resource classification must have one unambiguous profile value.
            if (profileSeen) return false;
            profileSeen = true;
            String value = parameter.substring(equals + 1).trim();
            if (!"mcp-app".equalsIgnoreCase(value)) return false;
        }
        return profileSeen;
    }
}
