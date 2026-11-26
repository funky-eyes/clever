package icu.funkye.clever.persistence;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcRateLimitMigrationTest {
    @Test
    void historicalMigrationsRemainDiscoverableAndIdempotent() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:rate_limit_history;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var migrator =
                new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.MYSQL, List.of(new RateLimitJdbcModule()));
        migrator.migrate();
        migrator.migrate();
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='rate-limit'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(2);
        }
    }
}
