package icu.funkye.clever.persistence;

import javax.sql.DataSource;

/** Test-only access to package-private migration wiring without widening the production API. */
public final class JdbcSchemaMigratorTestAccess {
    private JdbcSchemaMigratorTestAccess() {}

    public static JdbcSchemaMigrator create(
            DataSource dataSource,
            DatabaseDialect dialect,
            Iterable<JdbcMigrationModule> extensionModules) {
        return new JdbcSchemaMigrator(dataSource, dialect, extensionModules);
    }
}
