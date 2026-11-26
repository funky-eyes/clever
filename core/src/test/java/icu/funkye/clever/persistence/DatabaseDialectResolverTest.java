package icu.funkye.clever.persistence;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseDialectResolverTest {
    @Test
    void detectsSupportedProducts() throws Exception {
        assertThat(DatabaseDialectResolver.detect("PostgreSQL", "jdbc:postgresql://db/clever"))
                .isEqualTo(StandardDatabaseDialect.POSTGRESQL);
        assertThat(DatabaseDialectResolver.detect("MySQL", "jdbc:mysql://db/clever"))
                .isEqualTo(StandardDatabaseDialect.MYSQL);
        assertThat(DatabaseDialectResolver.detect("MariaDB", "jdbc:mariadb://db/clever"))
                .isEqualTo(StandardDatabaseDialect.MYSQL);
        assertThat(DatabaseDialectResolver.detect("H2", "jdbc:h2:mem:clever")).isEqualTo(StandardDatabaseDialect.H2);
    }

    @Test
    void rejectsUnknownDatabaseInsteadOfGuessingPostgres() {
        assertThatThrownBy(() -> DatabaseDialectResolver.detect("SomeDB", "jdbc:somedb:clever"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("Unsupported JDBC database product");
    }

    @Test
    void rejectsAliasCollisionsAcrossExternalDialectProviders() {
        DatabaseDialectProvider one = provider("one", Set.of("shared"));
        DatabaseDialectProvider two = provider("two", Set.of("shared"));

        assertThatThrownBy(() -> DatabaseDialectResolver.normalizeProviders(List.of(one, two)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate JDBC dialect alias 'shared'");
    }

    private static DatabaseDialectProvider provider(String id, Set<String> aliases) {
        DatabaseDialect dialect = new DatabaseDialect() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String generatedBigintPrimaryKey() {
                return "BIGINT";
            }
        };
        return new DatabaseDialectProvider() {
            @Override
            public DatabaseDialect dialect() {
                return dialect;
            }

            @Override
            public Set<String> aliases() {
                return aliases;
            }

            @Override
            public boolean matches(String productName, String jdbcUrl) {
                return false;
            }
        };
    }
}
