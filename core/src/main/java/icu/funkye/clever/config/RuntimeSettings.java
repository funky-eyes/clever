package icu.funkye.clever.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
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
            file = Files.exists(packaged, LinkOption.NOFOLLOW_LINKS)
                    ? packaged
                    : Files.exists(standalone, LinkOption.NOFOLLOW_LINKS) ? standalone : null;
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
        // Profile defaults outrank bundled defaults; neither may override operator settings.
        Properties defaults = new Properties();
        try (InputStream input = RuntimeSettings.class.getResourceAsStream("/clever-defaults.properties")) {
            if (input == null) throw new IllegalStateException("Missing bundled clever-defaults.properties");
            try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                defaults.load(reader);
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Cannot read bundled clever-defaults.properties", e);
        }
        Map<String, String> bundled = new HashMap<>();
        for (String name : defaults.stringPropertyNames()) {
            String key = canonicalKey(name);
            if (bundled.putIfAbsent(key, defaults.getProperty(name)) != null) {
                throw new IllegalStateException("Duplicate bundled Clever configuration key: " + key);
            }
        }
        bundled.forEach(values::putIfAbsent);
        return Map.copyOf(values);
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
