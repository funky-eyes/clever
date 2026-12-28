package icu.funkye.clever.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Immutable startup configuration: environment overrides an optional operator properties file. */
public final class RuntimeSettings {
    private RuntimeSettings() {}

    private static final class Holder {
        private static final Map<String, String> VALUES = load(System.getenv(), Path.of("."));
    }

    public static String getenv(String key) {
        return Holder.VALUES.get(key);
    }

    public static Map<String, String> getenv() {
        return Holder.VALUES;
    }

    static Map<String, String> load(Map<String, String> environment, Path workingDirectory) {
        Map<String, String> values = new HashMap<>();
        String specified = environment.get("CLEVER_CONFIG_FILE");
        Path file;
        if (specified != null && !specified.isBlank()) {
            file = Path.of(specified);
            if (!file.isAbsolute()) file = workingDirectory.resolve(file);
            if (!Files.isRegularFile(file))
                throw new IllegalArgumentException("CLEVER_CONFIG_FILE must name a readable properties file");
        } else {
            Path packaged = workingDirectory.resolve("conf/clever.properties");
            Path standalone = workingDirectory.resolve("clever.properties");
            Path source = workingDirectory.resolve("core/src/main/resources/clever.properties");
            file = Files.exists(packaged, LinkOption.NOFOLLOW_LINKS)
                    ? packaged
                    : Files.exists(standalone, LinkOption.NOFOLLOW_LINKS)
                            ? standalone
                            : Files.exists(source, LinkOption.NOFOLLOW_LINKS) ? source : null;
            if (file == null
                    && Files.exists(workingDirectory.resolve("application.properties"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(
                        "Rename application.properties to clever.properties or set CLEVER_CONFIG_FILE explicitly");
            }
        }
        if (file != null) {
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/config/RuntimeSettings.java:58", e);
                throw new IllegalArgumentException("Cannot read Clever properties file");
            }
            for (String name : properties.stringPropertyNames()) {
                String key = canonicalKey(name);
                if (values.putIfAbsent(key, properties.getProperty(name)) != null) {
                    throw new IllegalArgumentException("Duplicate Clever configuration key: " + key);
                }
            }
        }
        values.putAll(environment);
        // Legacy environment aliases must still outrank the canonical property.
        for (String[] alias : new String[][] {
            {"ROOT_ALLOWED_SCHEMES", "CLEVER_ROOT_ALLOWED_SCHEMES"},
            {"ROOT_ALLOW_FILE_SCHEME", "CLEVER_ROOT_ALLOW_FILE_SCHEME"},
            {"ROOT_ALLOWED_FILE_PREFIXES", "CLEVER_ROOT_ALLOWED_FILE_PREFIXES"},
            {"DEFAULT_ROOTS", "CLEVER_DEFAULT_ROOTS"},
            {"MCPGATEWAY_TOOL_PREVIEW_ENABLED", "CLEVER_TOOL_PREVIEW_ENABLED"}
        }) {
            if (nonblank(environment.get(alias[0])) && !nonblank(environment.get(alias[1]))) {
                values.put(alias[1], environment.get(alias[0]));
            }
        }
        String profile = environment.get("CLEVER_DISTRIBUTION_PROFILE");
        if ("jvm".equals(profile) || "aot".equals(profile)) {
            boolean explicitUrl = nonblank(values.get("CLEVER_DB_URL"));
            defaultIfBlank(values, "CLEVER_DB_DIALECT", explicitUrl ? "auto" : "postgresql");
            defaultIfBlank(values, "CLEVER_DB_URL", "jdbc:postgresql://127.0.0.1:5432/clever");
            defaultIfBlank(values, "CLEVER_DB_USER", "clever");
            for (String key : new String[] {
                "CLEVER_OAUTH_DISCOVERY_ENABLED",
                "CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED",
                "CLEVER_DCR_ENABLED",
                "CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS",
                "CLEVER_OIDC_JIT_PROVISIONING"
            }) {
                defaultIfBlank(values, key, "false");
            }
        }
        // The bundled clever-defaults.properties is documentation only, never a configuration source.
        // Retain the former built-in values even when no operator properties file is present.
        values.putIfAbsent("CLEVER_HOST", "127.0.0.1");
        values.putIfAbsent("CLEVER_PORT", "6011");
        defaultIfBlank(values, "CLEVER_HTTP3_PORT", values.get("CLEVER_PORT"));
        values.putIfAbsent("CLEVER_AUTH_REQUIRED", "true");
        String estimateKey = "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE";
        values.putIfAbsent(estimateKey, "false");
        if (!"true".equals(values.get(estimateKey)) && !"false".equals(values.get(estimateKey)))
            throw new IllegalArgumentException(estimateKey + " must be true or false");
        String modeKey = "CLEVER_LLM_ACCOUNTING_MODE";
        String mode = llmAccountingMode(values);
        values.put(modeKey, mode);
        if ("database".equals(mode)
                && (nonblank(values.get("CLEVER_LLM_USAGE_JOURNAL_DIR"))
                        || nonblank(values.get("CLEVER_LLM_USAGE_JOURNAL_KEY"))
                        || nonblank(values.get("CLEVER_LLM_USAGE_JOURNAL_CAPACITY")))) {
            throw new IllegalArgumentException(modeKey + "=database requires removing local usage journal settings");
        }
        return Map.copyOf(values);
    }

    /** Apply the same mode selection to startup and direct store configuration. */
    public static String llmAccountingMode(Map<String, String> settings) {
        String mode = settings.getOrDefault("CLEVER_LLM_ACCOUNTING_MODE", "memory");
        if (!"memory".equals(mode) && !"database".equals(mode)) {
            throw new IllegalArgumentException(
                    "CLEVER_LLM_ACCOUNTING_MODE must be memory or database. Replace local with memory for asynchronous billing.");
        }
        return mode;
    }

    private static boolean nonblank(String value) {
        return value != null && !value.isBlank();
    }

    private static void defaultIfBlank(Map<String, String> values, String key, String fallback) {
        if (!nonblank(values.get(key))) values.put(key, fallback);
    }

    private static String canonicalKey(String name) {
        if (name.startsWith("clever.") && name.matches("clever\\.[A-Za-z0-9_.-]+")) {
            return name.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
        }
        if (name.matches("(?:CLEVER_|ROOT_|MCPGATEWAY_)[A-Z0-9_]+") || name.equals("DEFAULT_ROOTS")) return name;
        throw new IllegalArgumentException("Unsupported Clever properties key");
    }
}
