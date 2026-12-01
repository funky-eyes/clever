package icu.funkye.clever.a2a;

import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;

import java.util.Objects;

/**
 * Shared A2A registration fence for direct API and legacy MCP Tool dispatch.
 * The authoritative store read verifies identity, version, effective transport
 * configuration, enablement, scope and current permission. A store failure
 * stops dispatch, independently of the production MCP snapshot's outage window.
 *
 * <p>This prevents calls whose credentials changed before dispatch. It does not
 * revoke requests that already left the process or make the read/send atomic.</p>
 */
public final class A2ARegistrationFence {
    private A2ARegistrationFence() {}

    public static boolean matches(A2AAgentStore store, A2AAgentRecord resolved, Principal caller) throws Exception {
        if (resolved == null || caller == null) return false;
        A2AAgentRecord current = store.get(resolved.id()).orElse(null);
        return current != null
                && Objects.equals(current.id(), resolved.id())
                && Objects.equals(current.name(), resolved.name())
                && current.version() == resolved.version()
                // Legacy or out-of-band writers may mutate transport settings
                // without bumping version. Never send stale credentials or
                // the previously resolved endpoint in that case.
                && Objects.equals(current.endpointUrl(), resolved.endpointUrl())
                && Objects.equals(current.agentType(), resolved.agentType())
                && Objects.equals(current.protocolVersion(), resolved.protocolVersion())
                && Objects.equals(current.passthroughHeaders(), resolved.passthroughHeaders())
                && Objects.equals(current.authType(), resolved.authType())
                && Objects.equals(current.authConfig(), resolved.authConfig())
                && Objects.equals(current.timeoutMs(), resolved.timeoutMs())
                && current.enabled()
                && current.visibility() == resolved.visibility()
                && Objects.equals(current.teamId(), resolved.teamId())
                && Objects.equals(current.ownerId(), resolved.ownerId())
                && PermissionPolicy.can(
                        caller, "a2a.invoke", current.visibility(), current.teamId(), current.ownerId());
    }
}
