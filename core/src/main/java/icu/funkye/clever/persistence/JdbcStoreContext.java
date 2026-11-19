package icu.funkye.clever.persistence;

import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;

/** JDBC adapter context shared with store modules. */
public record JdbcStoreContext(DataSource dataSource, DatabaseDialect dialect, SecretCipher secretCipher) {
    public JdbcStoreContext {
        if (dataSource == null || dialect == null || secretCipher == null) {
            throw new IllegalArgumentException("JDBC store context requires dataSource, dialect and secretCipher");
        }
    }
}
