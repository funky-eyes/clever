package icu.funkye.clever.persistence;

import icu.funkye.clever.mcpapps.AppBridgeSessionStore;
import icu.funkye.clever.mcpapps.JdbcAppBridgeSessionStore;

/** Runtime store registration for MCP Apps. The historical AppBridge table remains a core migration. */
public final class McpAppsJdbcModule implements JdbcStoreModule {
    @Override public String id() { return "mcp_apps"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(AppBridgeSessionStore.class, new JdbcAppBridgeSessionStore(context.dataSource()));
    }
}
