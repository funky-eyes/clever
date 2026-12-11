package icu.funkye.clever.a2a;

import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;

import java.util.Objects;

/**
 * A2A registration comparison for both dispatch paths. The legacy path reads the
 * authoritative store before dispatch. Verified direct invocation supplies the
 * registration and caller from the current data-plane snapshot.
 *
 * <p>This prevents calls whose credentials changed before dispatch. It does not
 * revoke requests that already left the process or make the read/send atomic.</p>
 */
public final class A2ARegistrationFence {
    private A2ARegistrationFence() {}

    public static boolean matches(A2AAgentStore store, A2AAgentRecord resolved, Principal caller) throws Exception {
        if (resolved == null || caller == null) return false;
        return matchesRegistration(resolved, store.get(resolved.id()).orElse(null), caller);
    }

    static boolean matchesRegistration(A2AAgentRecord resolved, A2AAgentRecord current, Principal caller) {
        if (current == null || !current.enabled() || !Objects.equals(current.id(), resolved.id())) return false;
        if (!PermissionPolicy.can(caller, "a2a.invoke", current.visibility(), current.teamId(), current.ownerId())) {
            if (caller.authenticated()) SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
            return false;
        }
        return Objects.equals(current.name(), resolved.name())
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
                && current.visibility() == resolved.visibility()
                && Objects.equals(current.teamId(), resolved.teamId())
                && Objects.equals(current.ownerId(), resolved.ownerId());
    }
}
