package icu.funkye.clever.persistence;

/**
 * Durable storage backend boundary. Clever's service graph depends on domain store interfaces, not JDBC/Hikari.
 * A future backend can be added without changing MCP, auth, management, or configuration services.
 */
public interface StorageBackend extends AutoCloseable {
    String backendType();

    String dialect();

    StoreRegistry stores();

    @Override
    void close();
}
