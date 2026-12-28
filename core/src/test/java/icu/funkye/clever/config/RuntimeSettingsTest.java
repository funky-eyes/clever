package icu.funkye.clever.config;

import icu.funkye.clever.snapshot.ProductionSnapshotSettings;
import icu.funkye.clever.snapshot.ShadowSnapshotSettings;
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
    void accountingModeDefaultsToMemoryAndHonorsTheSelectedFileAndEnvironment() throws Exception {
        String key = "CLEVER_LLM_ACCOUNTING_MODE";
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry(key, "memory");
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=local\n");
        Files.writeString(directory.resolve("selected.properties"), "clever.llm.accounting.mode=database\n");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "selected.properties"), directory))
                .containsEntry(key, "database");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "selected.properties", key, "memory"), directory))
                .containsEntry(key, "memory");
        assertThat(RuntimeSettings.load(Map.of(key, "database", "CLEVER_LLM_BUDGET_FAIL_MODE", "closed"), directory))
                .containsEntry(key, "database")
                .containsEntry("CLEVER_LLM_BUDGET_FAIL_MODE", "closed");
    }

    @Test
    void accountingModeRejectsRemovedLocalAndHonorsOverrides() throws Exception {
        String key = "CLEVER_LLM_ACCOUNTING_MODE";
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=local\n");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of(), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageContaining("memory")
                .hasMessageContaining("database");
        for (String mode : new String[] {"memory", "database"}) {
            assertThat(RuntimeSettings.load(Map.of(key, mode), directory)).containsEntry(key, mode);
        }
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=memory\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry(key, "memory");
        assertThat(RuntimeSettings.load(Map.of(key, "database"), directory)).containsEntry(key, "database");
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=database\n");
        assertThat(RuntimeSettings.load(Map.of(key, "memory"), directory)).containsEntry(key, "memory");
        for (String invalid : new String[] {"local", "MEMORY", "memory ", " memory"}) {
            assertThatThrownBy(() -> RuntimeSettings.load(Map.of(key, invalid), directory))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void accountingModeRejectsInvalidEffectiveValuesWithoutEchoingThem() throws Exception {
        String key = "CLEVER_LLM_ACCOUNTING_MODE";
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=secret-value\n");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of(), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageNotContaining("secret-value");
        assertThat(RuntimeSettings.load(Map.of(key, "memory"), directory)).containsEntry(key, "memory");
        for (String invalid : new String[] {"", " ", "DATABASE", "local ", "async"}) {
            assertThatThrownBy(() -> RuntimeSettings.load(Map.of(key, invalid), directory))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void estimatedUsageExclusionDefaultsOffAndHonorsTheEffectiveSetting() throws Exception {
        String key = "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE";
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry(key, "false");
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.quota.exclude.estimated.usage=true\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry(key, "true");
        assertThat(RuntimeSettings.load(Map.of(key, "false"), directory)).containsEntry(key, "false");
    }

    @Test
    void estimatedUsageExclusionRejectsAmbiguousValuesForBothAccountingModes() {
        String key = "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE";
        for (String mode : new String[] {"memory", "database"}) {
            for (String invalid : new String[] {"", " ", "TRUE", "True", "true ", "1", "private-value"}) {
                assertThatThrownBy(() -> RuntimeSettings.load(
                                Map.of("CLEVER_LLM_ACCOUNTING_MODE", mode, key, invalid), directory))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(key + " must be true or false");
            }
        }
    }

    @Test
    void accountingModeReservesJournalSettingsForLocalDelivery() throws Exception {
        String mode = "CLEVER_LLM_ACCOUNTING_MODE";
        String journal = "CLEVER_LLM_USAGE_JOURNAL_";
        Files.writeString(directory.resolve("clever.properties"), "clever.llm.accounting.mode=database\n");
        for (String suffix : new String[] {"DIR", "KEY", "CAPACITY"}) {
            assertThatThrownBy(() -> RuntimeSettings.load(Map.of(journal + suffix, "private-value"), directory))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("journal")
                    .hasMessageNotContaining("private-value");
        }
        assertThat(RuntimeSettings.load(Map.of(journal + "KEY", "", journal + "DIR", " "), directory))
                .containsEntry(mode, "database");
        assertThat(RuntimeSettings.load(Map.of(mode, "memory", journal + "CAPACITY", "500"), directory))
                .containsEntry(journal + "CAPACITY", "500");
    }

    @Test
    void http3PortDefaultsToEffectiveTcpPortAndPreservesOverrides() throws Exception {
        assertThat(RuntimeSettings.load(Map.of(), directory))
                .containsEntry("CLEVER_PORT", "6011")
                .containsEntry("CLEVER_HTTP3_PORT", "6011");
        Files.writeString(directory.resolve("clever.properties"), "clever.port=9001\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry("CLEVER_HTTP3_PORT", "9001");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_PORT", "9002"), directory))
                .containsEntry("CLEVER_HTTP3_PORT", "9002");
        Files.writeString(directory.resolve("clever.properties"), "clever.port=9001\nclever.http3.port=9443\n");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_PORT", "9002"), directory))
                .containsEntry("CLEVER_HTTP3_PORT", "9443");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_HTTP3_PORT", "9444"), directory))
                .containsEntry("CLEVER_HTTP3_PORT", "9444");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_PORT", "9002", "CLEVER_HTTP3_PORT", ""), directory))
                .containsEntry("CLEVER_HTTP3_PORT", "9002");
    }

    @Test
    void snapshotSettingsRespectPropertiesAndEnvironmentPrecedence() throws Exception {
        Files.writeString(
                directory.resolve("clever.properties"),
                "clever.snapshot.shadow.enabled=true\nclever.snapshot.max.staleness.ms=3000\n");
        ShadowSnapshotSettings file = ShadowSnapshotSettings.from(RuntimeSettings.load(Map.of(), directory));
        assertThat(file.enabled()).isTrue();
        assertThat(file.maxStaleness().toMillis()).isEqualTo(3000);
        assertThat(file.refreshInterval().toMillis()).isEqualTo(750);

        ShadowSnapshotSettings overridden = ShadowSnapshotSettings.from(RuntimeSettings.load(
                Map.of("CLEVER_SNAPSHOT_SHADOW_ENABLED", "false", "CLEVER_SNAPSHOT_MAX_STALENESS_MS", "2000"),
                directory));
        assertThat(overridden.enabled()).isFalse();
        assertThat(overridden.maxStaleness().toMillis()).isEqualTo(2000);
        assertThat(overridden.refreshInterval().toMillis()).isEqualTo(500);
        assertThatThrownBy(() -> ShadowSnapshotSettings.from(
                        RuntimeSettings.load(Map.of("CLEVER_SNAPSHOT_MAX_STALENESS_MS", "0"), directory)))
                .isInstanceOf(IllegalArgumentException.class);

        Files.writeString(
                directory.resolve("clever.properties"),
                "clever.snapshot.max.staleness.ms=30000\nclever.snapshot.refresh.interval.ms=900\n"
                        + "clever.snapshot.outage.max.age.ms=90000\n");
        var production = ProductionSnapshotSettings.from(RuntimeSettings.load(Map.of(), directory));
        assertThat(production.maxStaleness().toMillis()).isEqualTo(30000);
        assertThat(production.refreshInterval().toMillis()).isEqualTo(900);
        assertThat(production.outageMaxAge().toMillis()).isEqualTo(90000);
        var override = ProductionSnapshotSettings.from(RuntimeSettings.load(
                Map.of("CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS", "1200", "CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS", "0"),
                directory));
        assertThat(override.maxStaleness()).isEqualTo(production.maxStaleness());
        assertThat(override.refreshInterval().toMillis()).isEqualTo(1200);
        assertThat(override.outageMaxAge().isZero()).isTrue();
        assertThat(ProductionSnapshotSettings.from(Map.of()).outageMaxAge().toHours())
                .isEqualTo(1);
        assertThatThrownBy(() -> ProductionSnapshotSettings.from(Map.of("CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS", "-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void standalonePropertiesAndEnvironmentHaveExplicitPrecedence() throws Exception {
        Files.writeString(
                directory.resolve("clever.properties"),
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
    void codeDefaultsAreOverriddenByOneExternalFileAndEnvironment() throws Exception {
        assertThat(RuntimeSettings.load(Map.of(), directory))
                .containsEntry("CLEVER_HOST", "127.0.0.1")
                .containsEntry("CLEVER_PORT", "6011")
                .containsEntry("CLEVER_AUTH_REQUIRED", "true")
                .doesNotContainKeys("CLEVER_JWT_SECRET", "CLEVER_BOOTSTRAP_ADMIN_PASSWORD");
        // This value is present in the bundled example but must not be read automatically.
        assertThat(RuntimeSettings.load(Map.of(), directory)).doesNotContainKey("CLEVER_SNAPSHOT_MAX_STALENESS_MS");
        Files.writeString(directory.resolve("clever.properties"), "clever.port=9000\nclever.host=localhost\n");
        Files.createDirectory(directory.resolve("conf"));
        Files.writeString(directory.resolve("conf/clever.properties"), "clever.port=9001\n");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_HOST", "example"), directory))
                .containsEntry("CLEVER_PORT", "9001")
                .containsEntry("CLEVER_HOST", "example")
                .containsEntry("CLEVER_AUTH_REQUIRED", "true");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "clever.properties"), directory))
                .containsEntry("CLEVER_PORT", "9000")
                .containsEntry("CLEVER_HOST", "localhost");
    }

    @Test
    void sourceTreePropertiesAreAnIdeFallbackAndExamplesAreNeverAutoLoaded() throws Exception {
        Path source = directory.resolve("core/src/main/resources");
        Files.createDirectories(source);
        Files.writeString(source.resolve("clever-defaults.properties"), "clever.port=8123\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry("CLEVER_PORT", "6011");

        Files.writeString(source.resolve("clever.properties"), "clever.port=8200\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry("CLEVER_PORT", "8200");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_PORT", "8300"), directory))
                .containsEntry("CLEVER_PORT", "8300");

        Files.writeString(directory.resolve("clever.properties"), "clever.port=8400\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry("CLEVER_PORT", "8400");
        Files.createDirectory(directory.resolve("conf"));
        Files.writeString(directory.resolve("conf/clever.properties"), "clever.port=8500\n");
        assertThat(RuntimeSettings.load(Map.of(), directory)).containsEntry("CLEVER_PORT", "8500");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "clever.properties"), directory))
                .containsEntry("CLEVER_PORT", "8400");
    }

    @Test
    void legacyFilenameRequiresExplicitMigration() throws Exception {
        Files.writeString(directory.resolve("application.properties"), "clever.port=9000\n");
        assertThatThrownBy(() -> RuntimeSettings.load(Map.of(), directory))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Rename application.properties to clever.properties");
        assertThat(RuntimeSettings.load(Map.of("CLEVER_CONFIG_FILE", "application.properties"), directory))
                .containsEntry("CLEVER_PORT", "9000");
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
        Files.writeString(directory.resolve("clever.properties"), "clever.port=8080\n");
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
        Files.writeString(directory.resolve("clever.properties"), "clever.root.allow.file.scheme=false\n");
        assertThat(RuntimeSettings.load(Map.of("ROOT_ALLOW_FILE_SCHEME", "true"), directory))
                .containsEntry("CLEVER_ROOT_ALLOW_FILE_SCHEME", "true");
    }
}
