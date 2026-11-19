package icu.funkye.clever.registry;

import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Shared fail-closed authorization preflight for ContextForge's Gateway selector.
 *
 * <p>The metadata-only check is intentionally not a license to dispatch:
 * dynamic direct-proxy Tool invocation still needs protocol, task and
 * pre-dispatch authorization fences before activation.</p>
 */
public final class GatewayDirectProxySelector {
    public static final String HEADER = "x-context-forge-gateway-id";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private GatewayDirectProxySelector() {}

    /** Null means absent. Duplicates and malformed IDs are always errors. */
    public static String selectorId(GatewayRequest request) {
        List<String> values = request.headerValues(HEADER);
        if (values.isEmpty()) return null;
        if (values.size() != 1
                || values.getFirst() == null
                || !ID.matcher(values.getFirst()).matches()) {
            throw new IllegalArgumentException("Invalid direct-proxy Gateway selector");
        }
        return values.getFirst();
    }

    /** Future dispatch must recheck the full registration after this secret-free authorization probe. */
    public static Optional<GatewayPreviewMetadata> authorized(
            RegistryStore store, GatewayRequest request, Principal principal, String permission, boolean serverScoped)
            throws Exception {
        String id = selectorId(request);
        // hasPermission is the coarse gate across global AND team grants;
        // the following PermissionPolicy.can checks this exact Gateway team.
        if (id == null
                || store == null
                || principal == null
                || !principal.authenticated()
                || !principal.hasPermission(permission)
                || serverScoped
                || (principal.workloadIdentity() != null
                        && !principal.workloadIdentity().unrestrictedServers())) {
            return Optional.empty();
        }
        return store.getGatewayPreviewMetadata(id)
                .filter(GatewayPreviewMetadata::enabled)
                .filter(gateway -> gateway.mode() == GatewayMode.DIRECT_PROXY)
                .filter(gateway -> PermissionPolicy.can(
                        principal, permission, gateway.visibility(), gateway.teamId(), gateway.ownerId()));
    }
}
