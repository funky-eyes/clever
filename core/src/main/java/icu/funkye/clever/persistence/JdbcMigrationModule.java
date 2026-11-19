package icu.funkye.clever.persistence;

import java.util.List;

/**
 * Extension point for JDBC-backed store capabilities to own their schema independently.
 * Modules are discovered through {@link java.util.ServiceLoader}; core always runs first.
 */
public interface JdbcMigrationModule {
    String id();

    List<JdbcMigration> migrations(DatabaseDialect dialect);
}
