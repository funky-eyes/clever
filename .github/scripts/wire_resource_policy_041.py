from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

files = {
    "core/src/main/java/icu/funkye/clever/plugins/builtin/FileTypeAllowlistPlugin.java": r'''package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** ContextForge-compatible resource file type allowlist for URI extensions and returned MIME types. */
public final class FileTypeAllowlistPlugin implements CleverPlugin {
    private final Config config;

    public FileTypeAllowlistPlugin() {
        this(Config.fromSystem());
    }

    public FileTypeAllowlistPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
    }

    @Override public String name() { return "FileTypeAllowlistPlugin"; }
    @Override public String kind() { return "plugins.file_type_allowlist.file_type_allowlist.FileTypeAllowlistPlugin"; }
    @Override public String description() { return "Allows configured file extensions and MIME types for resource reads"; }
    @Override public String author() { return "Clever"; }
    @Override public String version() { return "1.0.0"; }
    @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH); }
    @Override public Set<String> tags() { return Set.of("security", "resource", "file-type", "contextforge-compatible"); }
    @Override public PluginMode mode() { return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED; }
    @Override public int priority() { return 30; }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        String extension = extension(context.uri());
        if (!config.allowedExtensions().isEmpty() && !extension.isEmpty()
                && !config.allowedExtensions().contains(extension)) {
            return PluginDecision.deny("Resource file extension is not allowed");
        }
        return PluginDecision.allow(context.payload());
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        String mime = mimeType(context.content());
        if (!config.allowedMimeTypes().isEmpty() && mime != null
                && !config.allowedMimeTypes().contains(mime.toLowerCase(Locale.ROOT))) {
            return PluginDecision.deny("Resource MIME type is not allowed");
        }
        return PluginDecision.allow(context.content());
    }

    static String extension(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) return "";
        try {
            URI parsed = URI.create(rawUri);
            String path = parsed.getPath();
            if (path == null || path.isBlank()) return "";
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            if (dot < 0 || dot <= slash || dot == path.length() - 1) return "";
            return path.substring(dot).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static String mimeType(JsonNode content) {
        if (content == null || !content.isObject()) return null;
        JsonNode value = content.get("mimeType");
        if (value == null || value.isNull()) value = content.get("mime_type");
        if (value == null || !value.isTextual() || value.asText().isBlank()) return null;
        return value.asText().trim();
    }

    public record Config(boolean enabled, Set<String> allowedMimeTypes, Set<String> allowedExtensions) {
        public Config {
            allowedMimeTypes = normalizeMimeTypes(allowedMimeTypes);
            allowedExtensions = normalizeExtensions(allowedExtensions);
        }

        public static Config fromSystem() {
            return new Config(booleanEnv("CLEVER_RESOURCE_FILETYPE_ENABLED", false),
                    csvEnv("CLEVER_RESOURCE_ALLOWED_MIME_TYPES"),
                    csvEnv("CLEVER_RESOURCE_ALLOWED_EXTENSIONS"));
        }

        private static Set<String> normalizeMimeTypes(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null) for (String value : values) {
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
            if (values != null) for (String value : values) {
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
        String raw = System.getenv(name);
        return raw == null || raw.isBlank() ? fallback : Boolean.parseBoolean(raw.trim());
    }

    private static Set<String> csvEnv(String name) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : raw.split(",")) if (!value.isBlank()) out.add(value.trim());
        return Set.copyOf(out);
    }
}
''',
    "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java": r'''package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import java.net.IDN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * ContextForge-compatible resource policy: protocol/domain gates, bounded payload size and text redaction.
 * URI authorization remains owned by RegistryMcpGatewayService before and after any plugin rewrite.
 */
public final class ResourceFilterPlugin implements CleverPlugin {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Config config;

    public ResourceFilterPlugin() {
        this(Config.fromSystem());
    }

    public ResourceFilterPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
    }

    @Override public String name() { return "ResourceFilterPlugin"; }
    @Override public String kind() { return "plugins.resource_filter.resource_filter.ResourceFilterPlugin"; }
    @Override public String description() { return "Validates resource URIs, bounds content and redacts configured text patterns"; }
    @Override public String author() { return "Clever"; }
    @Override public String version() { return "1.0.0"; }
    @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH); }
    @Override public Set<String> tags() { return Set.of("security", "resource", "filter", "contextforge-compatible"); }
    @Override public PluginMode mode() { return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED; }
    @Override public int priority() { return 35; }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        URI parsed;
        try {
            parsed = URI.create(context.uri());
        } catch (IllegalArgumentException invalid) {
            return PluginDecision.deny("Resource URI is invalid");
        }
        String scheme = parsed.getScheme();
        if (scheme == null || scheme.isBlank()) return PluginDecision.deny("Resource URI must include a protocol");
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!config.allowedProtocols().isEmpty() && !config.allowedProtocols().contains(scheme)) {
            return PluginDecision.deny("Resource protocol is not allowed");
        }
        String host = canonicalHost(parsed.getHost());
        if (!host.isEmpty() && blockedHost(host, config.blockedDomains())) {
            return PluginDecision.deny("Resource domain is blocked");
        }
        return PluginDecision.allow(context.payload());
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        JsonNode source = context.content();
        if (source == null || !source.isObject()) return PluginDecision.allow(source);
        ObjectNode out = (ObjectNode) source.deepCopy();
        JsonNode textNode = out.get("text");
        if (textNode != null && textNode.isTextual()) {
            String text = textNode.asText();
            if (text.getBytes(StandardCharsets.UTF_8).length > config.maxContentBytes()) {
                return PluginDecision.deny("Resource content exceeds maximum size");
            }
            String filtered = text;
            for (CompiledFilter filter : config.compiledFilters()) {
                filtered = filter.pattern().matcher(filtered).replaceAll(Matcher.quoteReplacement(filter.replacement()));
            }
            if (!filtered.equals(text)) out.put("text", filtered);
        }
        JsonNode blobNode = out.get("blob");
        if (blobNode != null && blobNode.isTextual()) {
            long estimatedDecodedBytes = ((long) blobNode.asText().length() * 3L) / 4L;
            if (estimatedDecodedBytes > config.maxContentBytes()) {
                return PluginDecision.deny("Resource blob exceeds maximum size");
            }
        }
        return PluginDecision.allow(out);
    }

    static String canonicalHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return "";
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return "";
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.matches("[0-9]+")) {
            try {
                long value = Long.parseLong(host);
                if (value >= 0 && value <= 0xffff_ffffL) {
                    return ((value >>> 24) & 255) + "." + ((value >>> 16) & 255) + "."
                            + ((value >>> 8) & 255) + "." + (value & 255);
                }
            } catch (NumberFormatException ignored) { }
        }
        if (host.indexOf(':') >= 0) return host;
        try { return IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT); }
        catch (IllegalArgumentException ignored) { return host; }
    }

    private static boolean blockedHost(String host, Set<String> blocked) {
        for (String candidate : blocked) {
            if (host.equals(candidate) || host.endsWith("." + candidate)) return true;
        }
        return false;
    }

    public record ContentFilter(String pattern, String replacement) {
        public ContentFilter {
            if (pattern == null || pattern.isBlank() || pattern.length() > 512) {
                throw new IllegalArgumentException("resource content filter pattern must be 1..512 characters");
            }
            replacement = replacement == null ? "***" : replacement;
            if (replacement.length() > 4096) throw new IllegalArgumentException("resource filter replacement is too long");
            try { Pattern.compile(pattern, Pattern.CASE_INSENSITIVE); }
            catch (PatternSyntaxException invalid) { throw new IllegalArgumentException("invalid resource content filter regex"); }
        }
    }

    private record CompiledFilter(Pattern pattern, String replacement) { }

    public record Config(boolean enabled, int maxContentBytes, Set<String> allowedProtocols,
                         Set<String> blockedDomains, List<ContentFilter> contentFilters) {
        public Config {
            if (maxContentBytes < 1 || maxContentBytes > 16 * 1024 * 1024) {
                throw new IllegalArgumentException("max resource content bytes must be between 1 and 16777216");
            }
            allowedProtocols = normalizeProtocols(allowedProtocols);
            blockedDomains = normalizeDomains(blockedDomains);
            contentFilters = List.copyOf(contentFilters == null ? List.of() : contentFilters);
            if (contentFilters.size() > 32) throw new IllegalArgumentException("at most 32 resource content filters may be configured");
        }

        List<CompiledFilter> compiledFilters() {
            return contentFilters.stream().map(filter -> new CompiledFilter(
                    Pattern.compile(filter.pattern(), Pattern.CASE_INSENSITIVE), filter.replacement())).toList();
        }

        public static Config fromSystem() {
            return new Config(booleanEnv("CLEVER_RESOURCE_FILTER_ENABLED", false),
                    integerEnv("CLEVER_RESOURCE_MAX_CONTENT_BYTES", 1_048_576),
                    csvEnvOrDefault("CLEVER_RESOURCE_ALLOWED_PROTOCOLS", Set.of("file", "http", "https")),
                    csvEnv("CLEVER_RESOURCE_BLOCKED_DOMAINS"),
                    filtersEnv("CLEVER_RESOURCE_CONTENT_FILTERS_JSON"));
        }

        private static Set<String> normalizeProtocols(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null) for (String value : values) {
                if (value == null || value.isBlank()) continue;
                String normalized = value.trim().toLowerCase(Locale.ROOT);
                if (!normalized.matches("[a-z][a-z0-9+.-]{0,31}")) throw new IllegalArgumentException("invalid resource protocol");
                out.add(normalized);
            }
            if (out.size() > 64) throw new IllegalArgumentException("at most 64 resource protocols may be configured");
            return Set.copyOf(out);
        }

        private static Set<String> normalizeDomains(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null) for (String value : values) {
                String normalized = canonicalHost(value);
                if (normalized.isEmpty() || normalized.length() > 253) throw new IllegalArgumentException("invalid blocked resource domain");
                out.add(normalized);
            }
            if (out.size() > 4096) throw new IllegalArgumentException("at most 4096 blocked resource domains may be configured");
            return Set.copyOf(out);
        }
    }

    private static boolean booleanEnv(String name, boolean fallback) {
        String raw = System.getenv(name);
        return raw == null || raw.isBlank() ? fallback : Boolean.parseBoolean(raw.trim());
    }

    private static int integerEnv(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(name + " must be an integer"); }
    }

    private static Set<String> csvEnv(String name) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : raw.split(",")) if (!value.isBlank()) out.add(value.trim());
        return Set.copyOf(out);
    }

    private static Set<String> csvEnvOrDefault(String name, Set<String> fallback) {
        Set<String> value = csvEnv(name);
        return value.isEmpty() ? fallback : value;
    }

    private static List<ContentFilter> filtersEnv(String name) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isArray()) throw new IllegalArgumentException(name + " must be a JSON array");
            List<ContentFilter> result = new ArrayList<>();
            for (JsonNode item : root) {
                if (!item.isObject() || !item.path("pattern").isTextual()) {
                    throw new IllegalArgumentException(name + " entries require a string pattern");
                }
                JsonNode replacement = item.get("replacement");
                if (replacement != null && !replacement.isNull() && !replacement.isTextual()) {
                    throw new IllegalArgumentException(name + " replacement must be a string");
                }
                result.add(new ContentFilter(item.path("pattern").asText(),
                        replacement == null || replacement.isNull() ? "***" : replacement.asText()));
            }
            return List.copyOf(result);
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new IllegalArgumentException(name + " is invalid JSON");
        }
    }
}
''',
    "core/src/test/java/icu/funkye/clever/plugins/FileTypeAllowlistPluginTest.java": r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FileTypeAllowlistPluginTest {
    private final FileTypeAllowlistPlugin plugin = new FileTypeAllowlistPlugin(
            new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".md", "txt")));

    @Test
    void blocksDisallowedExtensionBeforeFetch() {
        var context = new ResourcePreFetchContext("https://docs.example/report.EXE?download=1",
                JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void acceptsConfiguredExtensionCaseInsensitively() {
        var context = new ResourcePreFetchContext("https://docs.example/README.MD",
                JsonNodeFactory.instance.objectNode(), null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isTrue();
    }

    @Test
    void blocksDisallowedMimeAfterFetch() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/readme.md");
        content.put("mimeType", "application/octet-stream");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext("https://docs.example/readme.md", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isFalse();
    }

    @Test
    void acceptsConfiguredMimeCaseInsensitively() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/readme.md");
        content.put("mime_type", "TEXT/PLAIN");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext("https://docs.example/readme.md", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isTrue();
    }
}
''',
    "core/src/test/java/icu/funkye/clever/plugins/ResourceFilterPluginTest.java": r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResourceFilterPluginTest {
    private final ResourceFilterPlugin plugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
            true, 128, Set.of("https"), Set.of("blocked.example"),
            List.of(new ResourceFilterPlugin.ContentFilter("secret\\s*=\\s*[^\\s]+", "secret=***"))));

    @Test
    void blocksProtocolOutsideAllowlist() {
        var context = new ResourcePreFetchContext("file:///etc/passwd", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void blocksCanonicalHostAndSubdomainsEvenWithUserInfo() {
        var direct = new ResourcePreFetchContext("https://good.example@BLOCKED.example./a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        var child = new ResourcePreFetchContext("https://api.blocked.example/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(direct).allowed()).isFalse();
        assertThat(plugin.onResourcePreFetch(child).allowed()).isFalse();
    }

    @Test
    void canonicalizesIntegerIpv4BlocklistEntries() {
        ResourceFilterPlugin ipPlugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 128, Set.of("https"), Set.of("127.0.0.1"), List.of()));
        var context = new ResourcePreFetchContext("https://2130706433/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(ipPlugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void redactsTextWithoutChangingOtherResourceContentFields() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "name=alice secret = hunter2");
        var context = new ResourcePostFetchContext("https://docs.example/a.txt", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        PluginDecision decision = plugin.onResourcePostFetch(context);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().path("text").asText()).isEqualTo("name=alice secret=***");
        assertThat(decision.value().path("mimeType").asText()).isEqualTo("text/plain");
    }

    @Test
    void usesUtf8ByteLimitRatherThanJavaCharacterCount() {
        ResourceFilterPlugin tiny = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 3, Set.of("https"), Set.of(), List.of()));
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "éé");
        var context = new ResourcePostFetchContext("https://docs.example/a.txt", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(tiny.onResourcePostFetch(context).allowed()).isFalse();
    }
}
''',
    "core/src/test/java/icu/funkye/clever/plugins/PluginPipelineResourcePolicyTest.java": r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginPipelineResourcePolicyTest {
    @Test
    void resourcePoliciesRunThroughBoundedRealPipeline() throws Exception {
        var fileTypes = new FileTypeAllowlistPlugin(
                new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".txt")));
        var filter = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 64, Set.of("https"), Set.of("blocked.example"), List.of()));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(fileTypes, filter)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.beforeResource("https://blocked.example/a.txt",
                    JsonNodeFactory.instance.objectNode(), null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("blocked");

            assertThatThrownBy(() -> pipeline.beforeResource("https://docs.example/a.exe",
                    JsonNodeFactory.instance.objectNode(), null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class);

            ObjectNode result = JsonNodeFactory.instance.objectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", "https://docs.example/a.txt");
            content.put("mimeType", "application/octet-stream");
            content.put("text", "hello");
            assertThatThrownBy(() -> pipeline.afterResource("https://docs.example/a.txt", result, null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class);
        }
    }
}
'''
}

for relative, content in files.items():
    path = ROOT / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")

app = ROOT / "core/src/main/java/icu/funkye/clever/CleverApplication.java"
text = app.read_text(encoding="utf-8")
needle = "import icu.funkye.clever.plugins.builtin.CircuitBreakerPlugin;\n"
replacement = needle + "import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;\n"
if "FileTypeAllowlistPlugin" not in text:
    text = text.replace(needle, replacement, 1)
needle = "import icu.funkye.clever.plugins.builtin.RateLimiterPlugin;\n"
replacement = needle + "import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;\n"
if "ResourceFilterPlugin" not in text:
    text = text.replace(needle, replacement, 1)
needle = "        configuredPlugins.add(new SchemaGuardPlugin());\n"
replacement = needle + "        configuredPlugins.add(new FileTypeAllowlistPlugin());\n        configuredPlugins.add(new ResourceFilterPlugin());\n"
if "configuredPlugins.add(new FileTypeAllowlistPlugin())" not in text:
    if needle not in text:
        raise SystemExit("CleverApplication plugin insertion anchor not found")
    text = text.replace(needle, replacement, 1)
app.write_text(text, encoding="utf-8")
