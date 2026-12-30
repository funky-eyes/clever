package icu.funkye.clever;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.CoreJdbcStoreModule;
import icu.funkye.clever.persistence.CoreOnlySchemaFixture;
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.snapshot.ShadowSnapshotSettings;
import icu.funkye.clever.snapshot.ShadowSnapshotSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShadowSnapshotLifecycleTest {
    @Test
    void settingsAreStrictAndSupportConfiguredStaleness() {
        assertThat(ShadowSnapshotSettings.from(Map.of()).enabled()).isFalse();
        assertThat(ShadowSnapshotSettings.from(Map.of()).maxStaleness().toMillis())
                .isEqualTo(5000);
        assertThat(ShadowSnapshotSettings.from(Map.of()).refreshInterval().toMillis())
                .isEqualTo(5000);
        var configured = ShadowSnapshotSettings.from(
                Map.of(ShadowSnapshotSettings.ENABLED, "true", ShadowSnapshotSettings.MAX_STALENESS, "2000"));
        assertThat(configured.enabled()).isTrue();
        assertThat(configured.maxStaleness().toMillis()).isEqualTo(2000);
        assertThat(configured.refreshInterval().toMillis()).isEqualTo(500);
        assertThat(ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.MAX_STALENESS, "2"))
                        .maxStaleness()
                        .toMillis())
                .isEqualTo(2);
        for (String invalid : new String[] {"", "0", "1", "-1", " 5000", "1.5", "999999999999999999999999"}) {
            assertThatThrownBy(() -> ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.MAX_STALENESS, invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.ENABLED, "yes")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void globalSettingsUseFiveSecondsIncludingExplicitEqualBounds() {
        var production = icu.funkye.clever.snapshot.ProductionSnapshotSettings.from(Map.of());
        assertThat(production.refreshInterval()).isEqualTo(java.time.Duration.ofSeconds(5));
        assertThat(production.maxStaleness()).isEqualTo(production.refreshInterval());
        var explicit = ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.REFRESH_INTERVAL, "5000"));
        assertThat(explicit.refreshInterval()).isEqualTo(production.refreshInterval());
        assertThat(ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.REFRESH_INTERVAL, "250"))
                        .refreshInterval()
                        .toMillis())
                .isEqualTo(250);
    }

    @Test
    void extendingFreshnessDoesNotSlowDownRefresh() {
        var extended = ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.MAX_STALENESS, "30000"));
        assertThat(extended.maxStaleness().toMillis()).isEqualTo(30000);
        assertThat(extended.refreshInterval().toMillis()).isEqualTo(5000);
        for (String invalid : new String[] {"", "0", "-1", "1.5", "5001", "999999999999999999999999"}) {
            assertThatThrownBy(
                            () -> ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.REFRESH_INTERVAL, invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(ShadowSnapshotSettings.REFRESH_INTERVAL);
        }
    }

    @Test
    void optionalSourceStartsOnlyWhenEnabledAndClosesWithLifecycle() throws Exception {
        CountDownLatch loaded = new CountDownLatch(1);
        StoreRegistry stores = StoreRegistry.builder()
                .add(ShadowSnapshotSource.class, () -> {
                    loaded.countDown();
                    return "snapshot";
                })
                .build();
        try (var disabledLifecycle = new ApplicationLifecycle()) {
            assertThat(ApplicationComponents.openShadowSnapshot(
                            ShadowSnapshotSettings.from(Map.of()), stores, disabledLifecycle))
                    .isNull();
            assertThat(loaded.getCount()).isEqualTo(1);
        }
        var lifecycle = new ApplicationLifecycle();
        BoundedSnapshot<Object> snapshot = ApplicationComponents.openShadowSnapshot(
                ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.ENABLED, "true")), stores, lifecycle);
        assertThat(snapshot).isNotNull();
        assertThat(loaded.await(3, TimeUnit.SECONDS)).isTrue();
        lifecycle.close();
        assertThatThrownBy(snapshot::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        try (var noCapabilityLifecycle = new ApplicationLifecycle()) {
            assertThatThrownBy(() -> ApplicationComponents.openShadowSnapshot(
                            ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.ENABLED, "true")),
                            StoreRegistry.builder().build(),
                            noCapabilityLifecycle))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void realCoreModuleLoadsShadowWithoutOptionalTables() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:shadow-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (HikariDataSource ds = new HikariDataSource(config);
                var lifecycle = new ApplicationLifecycle()) {
            // Isolated schema fixture deliberately loads only core migrations to model absent optional modules.
            CoreOnlySchemaFixture.migrate(ds);
            try (var c = ds.getConnection();
                    var rs = c.getMetaData().getTables(null, null, "clever_local_tool", null)) {
                assertThat(rs.next()).isFalse();
            }
            var builder = StoreRegistry.builder();
            new CoreJdbcStoreModule()
                    .register(
                            builder,
                            new JdbcStoreContext(
                                    ds, StandardDatabaseDialect.H2, SecretCipher.fromBase64(Optional.empty())));
            var snapshot = ApplicationComponents.openShadowSnapshot(
                    ShadowSnapshotSettings.from(Map.of(ShadowSnapshotSettings.ENABLED, "true")),
                    builder.build(),
                    lifecycle);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Object value = null;
            while (value == null && System.nanoTime() < deadline) {
                try {
                    value = snapshot.get();
                } catch (BoundedSnapshot.SnapshotUnavailableException ignored) {
                    Thread.sleep(10);
                }
            }
            assertThat(value).isNotNull();
            assertThat(snapshot.refreshFailures()).isZero();
        }
    }
}
