package icu.funkye.clever.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeSettingsTest {
    @TempDir
    Path directory;

    @Test
    void standalonePropertiesAndEnvironmentHaveExplicitPrecedence() throws Exception {
        Files.writeString(
                directory.resolve("application.properties"),
                "clever.jwt.secret=file-secret\n"
                        + "clever.bootstrap-admin.username=admin\n"
                        + "clever.bootstrap.admin.password=\\ leading\\ \n"
                        + "clever.port=9001\nclever.auth.required=true\n");
        Map<String, String> values = RuntimeSettings.load(Map.of("CLEVER_PORT", "9002"), directory);
        assertThat(values)
                .containsEntry("CLEVER_JWT_SECRET", "file-secret")
                .containsEntry("CLEVER_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .containsEntry("CLEVER_BOOTSTRAP_ADMIN_PASSWORD", " leading ")
                .containsEntry("CLEVER_AUTH_REQUIRED", "true")
                .containsEntry("CLEVER_PORT", "9002");
    }

    @Test
    void packagePropertiesOverrideDistributionDefaultsButEnvironmentWins() throws Exception {
        Files.createDirectory(directory.resolve("conf"));
        Files.writeString(
                directory.resolve("conf/clever.properties"),
                """
                clever.db.url=jdbc:mysql://db:3306/clever
                clever.oauth.discovery.enabled=true
                clever.jwt.secret=from-file
                """);
        Map<String, String> jvm = RuntimeSettings.load(
                Map.of("CLEVER_DISTRIBUTION_PROFILE", "jvm", "CLEVER_JWT_SECRET", "from-environment"), directory);
        assertThat(jvm)
                .containsEntry("CLEVER_DB_URL", "jdbc:mysql://db:3306/clever")
                .containsEntry("CLEVER_DB_DIALECT", "auto")
                .containsEntry("CLEVER_DB_USER", "clever")
                .containsEntry("CLEVER_OAUTH_DISCOVERY_ENABLED", "true")
                .containsEntry("CLEVER_DCR_ENABLED", "false")
                .containsEntry("CLEVER_JWT_SECRET", "from-environment");
        Map<String, String> aot = RuntimeSettings.load(Map.of("CLEVER_DISTRIBUTION_PROFILE", "aot"), directory);
        assertThat(aot)
                .containsEntry("CLEVER_DCR_ENABLED", "false")
                .containsEntry("CLEVER_OAUTH_DISCOVERY_ENABLED", "true");
    }

    @Test
    void explicitFileAndInvalidInputFailClosedWithoutLeakingValues() throws Exception {
        Files.writeString(directory.resolve("application.properties"), "clever.port=8080\n");
        Files.writeString(directory.resolve("selected.properties"), "clever.port=9090\n");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "selected.properties"), directory))
                .containsEntry("CLEVER_PORT", "9090");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "missing"), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_CONFIG_FILE");
        Files.writeString(directory.resolve("selected.properties"), "clever.port=1\nCLEVER_PORT=2\n");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "selected.properties"), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate");
        Files.writeString(directory.resolve("selected.properties"), "secret-value-without-a-key\n");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "selected.properties"), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-value");
    }

    @Test
    void legacyEnvironmentAliasOverridesItsCanonicalProperty() throws Exception {
        Files.writeString(directory.resolve("application.properties"), "clever.root.allow.file.scheme=false\n");
        assertThat(RuntimeSettings.load(Map.of("ROOT_ALLOW_FILE_SCHEME", "true"), directory))
                .containsEntry("CLEVER_ROOT_ALLOW_FILE_SCHEME", "true");
    }
}
