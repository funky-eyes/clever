package icu.funkye.clever.persistence;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcTransactionAuthorityTest {
    @Test
    void metricsWrapperOrCallerSuppliedMarkerCannotMintFactoryAuthority() {
        DataSource custom = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, method, args) -> null);
        var metrics = PlatformRuntimeMetrics.disabled();
        assertThat(JdbcStorageBackend.isAuthoritativeTransactionDomain(custom)).isFalse();
        assertThat(JdbcStorageBackend.isAuthoritativeTransactionDomain(new JdbcMetricsDataSource(custom, metrics)))
                .isFalse();
        assertThat(JdbcStorageBackend.isAuthoritativeTransactionDomain(
                        new JdbcMetricsDataSource(custom, metrics, new Object())))
                .isFalse();
    }
}
