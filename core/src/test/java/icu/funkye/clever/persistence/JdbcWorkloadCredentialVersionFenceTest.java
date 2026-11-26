package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadCredentialRecord;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadCredentialVersionFenceTest {
    @Test
    void scopeChangeCommittedWhileIssuanceWaitsRejectsStaleVersionWithoutCredential() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:workload_version_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(db);
        workloads.create(new WorkloadRecord(
                "w", WorkloadKind.AGENT, "agent", Set.of("tools.read"), Set.of(), Set.of(), true, "admin", 1, 1, 0));
        CountDownLatch lockAttempted = new CountDownLatch(1);
        JdbcWorkloadCredentialStore credentials = new JdbcWorkloadCredentialStore(interceptLock(db, lockAttempted));
        WorkloadCredentialRecord record = new WorkloadCredentialRecord("c", "w", "first", "a".repeat(64), 1, 100, null);
        try (Connection updater = db.getConnection();
                var executor = Executors.newSingleThreadExecutor()) {
            updater.setAutoCommit(false);
            try (PreparedStatement update = updater.prepareStatement(
                    "UPDATE clever_workload SET permissions_json=?, version=version+1 WHERE id=?")) {
                update.setString(1, "[\"tools.read\",\"tools.execute\"]");
                update.setString(2, "w");
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var issued = executor.submit(() -> credentials.createAtWorkloadVersion(record, 0));
            assertThat(lockAttempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(issued.isDone()).isFalse();
            updater.commit();
            assertThatThrownBy(() -> issued.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(credentials.list("w")).isEmpty();
        var service = new WorkloadCredentialService(workloads, credentials);
        // An arbitrary DataSource wrapper cannot establish authoritative cross-store wiring.
        assertThatThrownBy(() -> service.issue("w", "fresh", Duration.ofMinutes(1), 2, 1L))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(credentials.list("w")).isEmpty();
        // The old API remains available for callers without the new precondition.
        assertThat(service.issue("w", "legacy", Duration.ofMinutes(1), 2).token())
                .startsWith("cwk_");
    }

    private static DataSource interceptLock(DataSource target, CountDownLatch attempted) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(method, target, args);
                    if (!method.getName().equals("getConnection")) return result;
                    Connection connection = (Connection) result;
                    return Proxy.newProxyInstance(
                            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
                                Object value = invoke(m, connection, a);
                                if (!m.getName().equals("prepareStatement")
                                        || a == null
                                        || !(a[0] instanceof String sql)
                                        || !sql.equals(
                                                "SELECT enabled,version FROM clever_workload WHERE id=? FOR UPDATE"))
                                    return value;
                                PreparedStatement statement = (PreparedStatement) value;
                                return Proxy.newProxyInstance(
                                        PreparedStatement.class.getClassLoader(),
                                        new Class<?>[] {PreparedStatement.class},
                                        (sp, sm, sa) -> {
                                            if (sm.getName().equals("executeQuery")) attempted.countDown();
                                            return invoke(sm, statement, sa);
                                        });
                            });
                });
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
