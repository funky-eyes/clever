package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePolicyBoundary;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** ContextForge-compatible resource file type allowlist with optional fail-closed evidence requirements. */
public final class FileTypeAllowlistPlugin implements ResourcePolicyBoundary {
    private final Config config;

    public FileTypeAllowlistPlugin() {
        this(Config.fromSystem());
    }

    public FileTypeAllowlistPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
    }

    @Override
    public String name() {
        return "FileTypeAllowlistPlugin";
    }

    @Override
    public String kind() {
        return "plugins.file_type_allowlist.file_type_allowlist.FileTypeAllowlistPlugin";
    }

    @Override
    public String description() {
        return "Allows configured file extensions and MIME types for resource reads";
    }

    @Override
    public String author() {
        return "Clever";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
    }

    @Override
    public Set<String> tags() {
        return Set.of("security", "resource", "file-type", "contextforge-compatible");
    }

    @Override
    public PluginMode mode() {
        return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 30;
    }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        String extension = extension(context.uri());
        if (!config.allowedExtensions().isEmpty()
                && !extension.isEmpty()
                && !matchesAllowedExtension(context.uri(), config.allowedExtensions())) {
            return PluginDecision.deny("Resource file extension is not allowed");
        }
        return PluginDecision.allow(context.payload());
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        // ContextForge-compatible default: missing extension/MIME evidence remains optional. Strict mode makes
        // every configured dimension mandatory at the final response boundary. Explicit conflicting or malformed
        // MIME aliases are rejected in either mode to avoid parser-dependent policy outcomes.
        String extension = extension(context.contentUri());
        if (!config.allowedExtensions().isEmpty()) {
            if (extension.isEmpty()) {
                if (config.strict()) return PluginDecision.deny("Resource file extension is required");
            } else if (!matchesAllowedExtension(context.contentUri(), config.allowedExtensions())) {
                return PluginDecision.deny("Resource file extension is not allowed");
            }
        }
        MimeValue mime = mimeType(context.content());
        if (!mime.valid()) return PluginDecision.deny("Resource MIME type is invalid");
        if (!config.allowedMimeTypes().isEmpty()) {
            if (mime.value() == null) {
                if (config.strict()) return PluginDecision.deny("Resource MIME type is required");
            } else if (!config.allowedMimeTypes().contains(mime.value())) {
                return PluginDecision.deny("Resource MIME type is not allowed");
            }
        }
        return PluginDecision.allow(context.content());
    }

    static String extension(String rawUri) {
        String name = resourceFileName(rawUri);
        if (name.isEmpty()) return "";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static boolean matchesAllowedExtension(String rawUri, Set<String> allowedExtensions) {
        String name = resourceFileName(rawUri).toLowerCase(Locale.ROOT);
        if (name.isEmpty()) return false;
        for (String extension : allowedExtensions) {
            if (name.endsWith(extension)) return true;
        }
        return false;
    }

    private static String resourceFileName(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) return "";
        try {
            URI parsed = URI.create(rawUri);
            // ContextForge's urlparse(...).path preserves percent-encoding. Use rawPath for the same policy
            // evidence so encoded dots/slashes cannot acquire a different file type solely through JDK decoding.
            String path = parsed.getRawPath();
            if (path == null || path.isBlank()) return "";
            int slash = path.lastIndexOf('/');
            String name = path.substring(slash + 1);
            return name.isBlank() ? "" : name;
        } catch (IllegalArgumentException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/FileTypeAllowlistPlugin.java:137", ignored);
            return "";
        }
    }

    private static MimeValue mimeType(JsonNode content) {
        if (content == null || !content.isObject()) return new MimeValue(null, true);
        JsonNode camel = content.get("mimeType");
        JsonNode snake = content.get("mime_type");
        String camelValue = mimeField(camel);
        String snakeValue = mimeField(snake);
        if (mimeFieldInvalid(camel) || mimeFieldInvalid(snake)) return new MimeValue(null, false);
        if (camelValue != null && snakeValue != null && !camelValue.equals(snakeValue)) {
            return new MimeValue(null, false);
        }
        return new MimeValue(camelValue != null ? camelValue : snakeValue, true);
    }

    private static String mimeField(JsonNode value) {
        if (value == null
                || value.isNull()
                || !value.isTextual()
                || value.asText().isBlank()) return null;
        return value.asText().trim().toLowerCase(Locale.ROOT);
    }

    private static boolean mimeFieldInvalid(JsonNode value) {
        return value != null
                && !value.isNull()
                && (!value.isTextual() || value.asText().isBlank());
    }

    private record MimeValue(String value, boolean valid) {}

    public record Config(boolean enabled, Set<String> allowedMimeTypes, Set<String> allowedExtensions, boolean strict) {
        public Config {
            allowedMimeTypes = normalizeMimeTypes(allowedMimeTypes);
            allowedExtensions = normalizeExtensions(allowedExtensions);
        }

        /** Compatibility constructor preserving ContextForge's optional-evidence behavior. */
        public Config(boolean enabled, Set<String> allowedMimeTypes, Set<String> allowedExtensions) {
            this(enabled, allowedMimeTypes, allowedExtensions, false);
        }

        public static Config fromSystem() {
            return new Config(
                    booleanEnv("CLEVER_RESOURCE_FILETYPE_ENABLED", false),
                    csvEnv("CLEVER_RESOURCE_ALLOWED_MIME_TYPES"),
                    csvEnv("CLEVER_RESOURCE_ALLOWED_EXTENSIONS"),
                    booleanEnv("CLEVER_RESOURCE_FILETYPE_STRICT", false));
        }

        private static Set<String> normalizeMimeTypes(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null)
                for (String value : values) {
                    if (value == null || value.isBlank()) continue;
                    String normalized = value.trim().toLowerCase(Locale.ROOT);
                    if (normalized.length() > 255 || normalized.indexOf('/') <= 0) {
                        throw new IllegalArgumentException("invalid allowed MIME type");
                    }
                    out.add(normalized);
                }
            if (out.size() > 512) throw new IllegalArgumentException("at most 512 MIME types may be configured");
            return Set.copyOf(out);
        }

        private static Set<String> normalizeExtensions(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null)
                for (String value : values) {
                    if (value == null || value.isBlank()) continue;
                    String normalized = value.trim().toLowerCase(Locale.ROOT);
                    if (!normalized.startsWith(".")) normalized = "." + normalized;
                    if (normalized.length() > 32 || !normalized.matches("\\.[a-z0-9][a-z0-9._+-]*")) {
                        throw new IllegalArgumentException("invalid allowed file extension");
                    }
                    out.add(normalized);
                }
            if (out.size() > 512) throw new IllegalArgumentException("at most 512 file extensions may be configured");
            return Set.copyOf(out);
        }
    }

    private static boolean booleanEnv(String name, boolean fallback) {
        return parseBooleanSetting(name, icu.funkye.clever.config.RuntimeSettings.getenv(name), fallback);
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static Set<String> csvEnv(String name) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : raw.split(",")) if (!value.isBlank()) out.add(value.trim());
        return Set.copyOf(out);
    }
}
