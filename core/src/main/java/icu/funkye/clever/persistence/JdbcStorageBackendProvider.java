package icu.funkye.clever.persistence;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.security.SecretCipher;

/** Built-in provider for PostgreSQL, MySQL/MariaDB and H2 through JDBC. */
public final class JdbcStorageBackendProvider implements StorageBackendProvider {
    @Override
    public String type() {
        return "jdbc";
    }

    @Override
    public StorageBackend open(CleverConfig config, SecretCipher secretCipher) throws Exception {
        return new JdbcStorageBackend(config, secretCipher);
    }

    @Override
    public StorageBackend open(CleverConfig config, SecretCipher secretCipher, PlatformRuntimeMetrics metrics)
            throws Exception {
        return new JdbcStorageBackend(config, secretCipher, metrics);
    }
}
