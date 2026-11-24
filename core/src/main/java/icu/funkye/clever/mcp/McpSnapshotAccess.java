package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.routing.GatewayRequest;

import java.util.Objects;

/** Obtains one fresh data-plane generation and reauthenticates its caller. */
@FunctionalInterface
public interface McpSnapshotAccess {
    View current(GatewayRequest request) throws Exception;

    /** Obtain current authority again, optionally reusing only a previously verified credential. */
    default View current(GatewayRequest request, View previous) throws Exception {
        return current(request);
    }

    record View(
            JdbcCompositeSnapshotLoader.Snapshot snapshot,
            Principal principal,
            AuthService.VerifiedLocalToken verified) {
        public View(JdbcCompositeSnapshotLoader.Snapshot snapshot, Principal principal) {
            this(snapshot, principal, null);
        }

        public View {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(principal, "principal");
        }
    }
}
