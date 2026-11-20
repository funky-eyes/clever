package icu.funkye.clever.persistence;

import javax.sql.DataSource;
import java.util.List;

/** Isolated test fixture simulating a distribution with only core migrations. */
public final class CoreOnlySchemaFixture {
    private CoreOnlySchemaFixture() {}

    public static void migrate(DataSource dataSource) throws Exception {
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2, List.of()).migrate();
    }
}
