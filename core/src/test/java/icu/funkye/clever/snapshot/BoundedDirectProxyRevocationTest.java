package icu.funkye.clever.snapshot;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedDirectProxyRevocationTest {
    @Test
    void independentReadersRejectRevokedGatewayOnRefreshOrExpiry() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:bounded-direct-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        new JdbcRegistryStore(ds, cipher)
                .createGateway(new GatewayRecord(
                        "g",
                        "direct",
                        "https://example.invalid/mcp",
                        "streamable-http",
                        "open",
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        Map.of(),
                        List.of(),
                        1,
                        1,
                        1,
                        0,
                        0,
                        0,
                        GatewayMode.DIRECT_PROXY));
        var loader = new JdbcCompositeSnapshotLoader(
                ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false));
        var nanos = new AtomicLong();
        var millis = new AtomicLong(1_000_000);
        var failSecondRefresh = new AtomicBoolean();
        var principal = new Principal("user", CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        var request = new GatewayRequest(
                        "POST", "/mcp", "", Map.of("X-Context-Forge-Gateway-Id", List.of("g")), new byte[0], null)
                .withPrincipal(principal);
        try (var first = new BoundedSnapshot<>(
                        loader::load, Duration.ofSeconds(1), Duration.ofSeconds(5), nanos::get, millis::get);
                var second = new BoundedSnapshot<>(
                        () -> {
                            if (failSecondRefresh.get()) throw new IllegalStateException("test database unavailable");
                            return loader.load();
                        },
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(5),
                        nanos::get,
                        millis::get)) {
            first.refresh();
            second.refresh();
            assertThat(GatewayDirectProxySelector.authorizedSnapshot(
                            request,
                            principal,
                            "tools.execute",
                            false,
                            second.get().catalog().getGateway("g").orElseThrow()))
                    .isPresent();
            try (var connection = ds.getConnection();
                    var statement = connection.prepareStatement("UPDATE clever_gateway SET enabled=FALSE WHERE id=?")) {
                statement.setString(1, "g");
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            failSecondRefresh.set(true);
            nanos.set(Duration.ofMillis(4_998).toNanos());
            millis.addAndGet(4_998);
            assertThat(GatewayDirectProxySelector.authorizedSnapshot(
                            request,
                            principal,
                            "tools.execute",
                            false,
                            second.get().catalog().getGateway("g").orElseThrow()))
                    .isPresent();
            first.refresh();
            second.refresh();
            assertThat(GatewayDirectProxySelector.authorizedSnapshot(
                            request,
                            principal,
                            "tools.execute",
                            false,
                            first.get().catalog().getGateway("g").orElseThrow()))
                    .isEmpty();
            nanos.set(Duration.ofSeconds(5).toNanos());
            millis.addAndGet(2);
            assertThatThrownBy(second::get).isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        }
    }
}
