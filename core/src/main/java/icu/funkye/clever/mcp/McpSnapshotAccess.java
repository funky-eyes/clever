package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.routing.GatewayRequest;

import java.util.Objects;

/** Obtains one fresh data-plane generation and reauthenticates its caller. */
@FunctionalInterface
public interface McpSnapshotAccess {
    View current(GatewayRequest request) throws Exception;

    record View(JdbcCompositeSnapshotLoader.Snapshot snapshot, Principal principal) {
        public View {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(principal, "principal");
        }
    }
}
