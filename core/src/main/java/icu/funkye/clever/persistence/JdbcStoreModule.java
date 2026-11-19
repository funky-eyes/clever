package icu.funkye.clever.persistence;

/** SPI for JDBC-backed durable capabilities. Modules register domain store interfaces, not concrete types. */
public interface JdbcStoreModule {
    String id();

    void register(StoreRegistry.Builder stores, JdbcStoreContext context) throws Exception;
}
