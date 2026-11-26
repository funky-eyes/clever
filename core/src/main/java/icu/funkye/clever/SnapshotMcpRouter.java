package icu.funkye.clever;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Routes supported MCP methods to snapshots; unsupported modes retain their established handler. */
final class SnapshotMcpRouter implements GatewayHandler {
    private final GatewayHandler cached;
    private final GatewayHandler legacy;
    private final LocalJwtService jwt;
    private final boolean oidcConfigured;
    private final Optional<String> bootstrap;
    private final BooleanSupplier policySafe;
    private final BooleanSupplier bindingIndependentPolicySafe;
    private final boolean resourceLists;
    private final Predicate<GatewayRequest> directSafe;
    private final Predicate<GatewayRequest> oidcSafe;

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap) {
        this(cached, legacy, jwt, oidcConfigured, bootstrap, () -> true);
    }

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap,
            BooleanSupplier policySafe) {
        this(cached, legacy, jwt, oidcConfigured, bootstrap, policySafe, false);
    }

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap,
            BooleanSupplier policySafe,
            boolean resourceLists) {
        this(cached, legacy, jwt, oidcConfigured, bootstrap, policySafe, resourceLists, ignored -> false);
    }

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap,
            BooleanSupplier policySafe,
            boolean resourceLists,
            Predicate<GatewayRequest> directSafe) {
        this(cached, legacy, jwt, oidcConfigured, bootstrap, policySafe, policySafe, resourceLists, directSafe);
    }

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap,
            BooleanSupplier policySafe,
            BooleanSupplier bindingIndependentPolicySafe,
            boolean resourceLists,
            Predicate<GatewayRequest> directSafe) {
        this(
                cached,
                legacy,
                jwt,
                oidcConfigured,
                bootstrap,
                policySafe,
                bindingIndependentPolicySafe,
                resourceLists,
                directSafe,
                ignored -> false);
    }

    SnapshotMcpRouter(
            GatewayHandler cached,
            GatewayHandler legacy,
            LocalJwtService jwt,
            boolean oidcConfigured,
            Optional<String> bootstrap,
            BooleanSupplier policySafe,
            BooleanSupplier bindingIndependentPolicySafe,
            boolean resourceLists,
            Predicate<GatewayRequest> directSafe,
            Predicate<GatewayRequest> oidcSafe) {
        this.cached = cached;
        this.legacy = legacy;
        this.jwt = jwt;
        this.oidcConfigured = oidcConfigured;
        this.bootstrap = bootstrap;
        this.policySafe = policySafe;
        this.bindingIndependentPolicySafe = bindingIndependentPolicySafe;
        this.resourceLists = resourceLists;
        this.directSafe = directSafe;
        this.oidcSafe = oidcSafe;
    }

    @Override
    public GatewayResponse handle(GatewayRequest request) throws Exception {
        boolean snapshot;
        try {
            snapshot = useSnapshot(request);
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/SnapshotMcpRouter.java:127", unavailable);
            return cached.handle(request);
        }
        if (!snapshot) return legacy.handle(request);
        boolean safe;
        try {
            String method = request.header("mcp-method");
            boolean bindingIndependent = method == null
                    || "tools/list".equals(method)
                    || "server/discover".equals(method)
                    || "notifications/cancelled".equals(method);
            safe = (bindingIndependent ? bindingIndependentPolicySafe : policySafe).getAsBoolean();
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/SnapshotMcpRouter.java:141", unavailable);
            // The snapshot-aware handler returns 503; never downgrade stale state to JDBC.
            return cached.handle(request);
        }
        return (safe ? cached : legacy).handle(request);
    }

    private boolean useSnapshot(GatewayRequest request) {
        List<String> methods = request.headerValues("mcp-method");
        if (methods.size() > 1) return false;
        String method = methods.isEmpty() ? "notifications/cancelled" : methods.getFirst();
        if (resourceLists
                ? !(method.equals("resources/list")
                        || method.equals("resources/templates/list")
                        || method.equals("prompts/list"))
                : !(method.equals("tools/list")
                        || method.equals("tools/call")
                        || method.equals("server/discover")
                        || (method.equals("notifications/cancelled")
                                && McpGatewayHandler.isCancelledNotification(request)))) return false;
        if (oidcConfigured && !usesLocalCredential(request) && !oidcSafe.test(request)) return false;
        if (!request.headerValues(GatewayDirectProxySelector.HEADER).isEmpty()
                && (resourceLists
                        || !(method.equals("tools/list") || method.equals("tools/call"))
                        || !directSafe.test(request))) return false;
        return true;
    }

    private boolean usesLocalCredential(GatewayRequest request) {
        List<String> authorizations = request.headerValues("authorization");
        if (authorizations.isEmpty()) return true;
        if (authorizations.size() != 1) return false;
        String authorization = authorizations.getFirst();
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) return false;
        String token = authorization.substring(7).trim();
        if (token.startsWith(WorkloadCredentialService.TOKEN_PREFIX)) return true;
        if (bootstrap.isPresent()
                && MessageDigest.isEqual(
                        token.getBytes(StandardCharsets.UTF_8),
                        bootstrap.orElseThrow().getBytes(StandardCharsets.UTF_8))) return true;
        // This unsigned hint only selects a handler; snapshot authentication still verifies the JWT.
        // It avoids a redundant full signature/claims verification for ordinary local credentials.
        if (AuthService.isLocalJwtAlgorithm(token)) return true;
        try {
            jwt.verify(token);
            return true;
        } catch (AuthenticationException invalidOrExternal) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/SnapshotMcpRouter.java:189", invalidOrExternal);
            // External OIDC authentication still uses its original verification and provisioning path.
            return false;
        }
    }
}
