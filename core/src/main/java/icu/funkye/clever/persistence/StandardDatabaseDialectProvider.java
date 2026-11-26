package icu.funkye.clever.persistence;

import java.util.Locale;
import java.util.Set;

/** Built-in PostgreSQL/MySQL/H2 dialect detectors. */
public enum StandardDatabaseDialectProvider implements DatabaseDialectProvider {
    POSTGRESQL(StandardDatabaseDialect.POSTGRESQL, Set.of("postgres", "postgresql", "pgsql")) {
        @Override
        public boolean matches(String productName, String jdbcUrl) {
            return lower(productName).contains("postgresql") || lower(jdbcUrl).startsWith("jdbc:postgresql:");
        }
    },
    MYSQL(StandardDatabaseDialect.MYSQL, Set.of("mysql", "mariadb")) {
        @Override
        public boolean matches(String productName, String jdbcUrl) {
            String product = lower(productName);
            String url = lower(jdbcUrl);
            return product.contains("mysql")
                    || product.contains("mariadb")
                    || url.startsWith("jdbc:mysql:")
                    || url.startsWith("jdbc:mariadb:");
        }
    },
    H2(StandardDatabaseDialect.H2, Set.of("h2")) {
        @Override
        public boolean matches(String productName, String jdbcUrl) {
            return lower(productName).contains("h2") || lower(jdbcUrl).startsWith("jdbc:h2:");
        }
    };

    private final DatabaseDialect dialect;
    private final Set<String> aliases;

    StandardDatabaseDialectProvider(DatabaseDialect dialect, Set<String> aliases) {
        this.dialect = dialect;
        this.aliases = Set.copyOf(aliases);
    }

    @Override
    public DatabaseDialect dialect() {
        return dialect;
    }

    @Override
    public Set<String> aliases() {
        return aliases;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
