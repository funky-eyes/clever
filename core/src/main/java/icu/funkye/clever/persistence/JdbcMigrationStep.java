package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.SQLException;

/** One idempotent JDBC schema transition. */
@FunctionalInterface
public interface JdbcMigrationStep {
    void apply(Connection connection) throws SQLException;
}
