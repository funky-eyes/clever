package icu.funkye.clever;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Routes supported MCP methods to snapshots; unsupported modes retain their established handler. */
final class SnapshotMcpRouter implements GatewayHandler {
    private static final ScopedValue<McpSnapshotAccess.View> PROMPT_VIEW = ScopedValue.newInstance();
    private static final ScopedValue<Exception> PROMPT_FAILURE = ScopedValue.newInstance();
    private static final Set<String> REQUEST_HEADERS = Set.of(
            "tools/list",
            "tools/call",
            "server/discover",
            "resources/list",
            "resources/templates/list",
            "resources/read",
            "prompts/list",
            "prompts/get");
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
    private final McpSnapshotAccess promptAccess;
    private final Predicate<McpSnapshotAccess.View> promptSafe;
    private final Predicate<McpSnapshotAccess.View> resourceSafe;
    private final Predicate<McpSnapshotAccess.View> notificationSafe;
    private final java.util.function.BiPredicate<McpSnapshotAccess.View, GatewayRequest> exactFetchSafe;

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
                oidcSafe,
                null,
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
            Predicate<GatewayRequest> oidcSafe,
            McpSnapshotAccess promptAccess,
            Predicate<McpSnapshotAccess.View> promptSafe) {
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
                oidcSafe,
                promptAccess,
                promptSafe,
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
            Predicate<GatewayRequest> oidcSafe,
            McpSnapshotAccess promptAccess,
            Predicate<McpSnapshotAccess.View> promptSafe,
            Predicate<McpSnapshotAccess.View> resourceSafe) {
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
                oidcSafe,
                promptAccess,
                promptSafe,
                resourceSafe,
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
            Predicate<GatewayRequest> oidcSafe,
            McpSnapshotAccess promptAccess,
            Predicate<McpSnapshotAccess.View> promptSafe,
            Predicate<McpSnapshotAccess.View> resourceSafe,
            Predicate<McpSnapshotAccess.View> notificationSafe) {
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
                oidcSafe,
                promptAccess,
                promptSafe,
                resourceSafe,
                notificationSafe,
                null);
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
            Predicate<GatewayRequest> oidcSafe,
            McpSnapshotAccess promptAccess,
            Predicate<McpSnapshotAccess.View> promptSafe,
            Predicate<McpSnapshotAccess.View> resourceSafe,
            Predicate<McpSnapshotAccess.View> notificationSafe,
            java.util.function.BiPredicate<McpSnapshotAccess.View, GatewayRequest> exactFetchSafe) {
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
        this.promptAccess = promptAccess;
        this.promptSafe = promptSafe;
        this.resourceSafe = resourceSafe;
        this.notificationSafe = notificationSafe;
        this.exactFetchSafe = exactFetchSafe;
    }

    /** Bind the initial authenticated selection to every subsequent access in the synchronous handler. */
    static McpSnapshotAccess bindPromptView(McpSnapshotAccess delegate) {
        return new McpSnapshotAccess() {
            @Override
            public View current(GatewayRequest request) throws Exception {
                if (PROMPT_FAILURE.isBound()) throw PROMPT_FAILURE.get();
                return bound(delegate.current(request));
            }

            @Override
            public View current(GatewayRequest request, View previous) throws Exception {
                if (PROMPT_FAILURE.isBound()) throw PROMPT_FAILURE.get();
                return bound(delegate.current(request, previous));
            }
        };
    }

    private static McpSnapshotAccess.View bound(McpSnapshotAccess.View current) {
        icu.funkye.clever.routing.Router.requireMcpHttpSnapshot(current.snapshot());
        if (!PROMPT_VIEW.isBound()) return current;
        var selected = PROMPT_VIEW.get();
        if (selected.snapshot() != current.snapshot() || !selected.principal().equals(current.principal()))
            throw new SnapshotUnavailableException();
        return selected;
    }

    /** Carries an already verified authentication rejection through the predicate boundary. */
    static final class AuthenticationRejected extends RuntimeException {
        final icu.funkye.clever.auth.AuthenticationException failure;

        AuthenticationRejected(icu.funkye.clever.auth.AuthenticationException failure) {
            this.failure = failure;
        }
    }

    @Override
    public GatewayResponse handle(GatewayRequest request) throws Exception {
        if (icu.funkye.clever.routing.Router.mcpMessageKind()
                        == icu.funkye.clever.routing.Router.McpMessageKind.SNAPSHOT_AUTH_REJECTED
                || icu.funkye.clever.routing.Router.mcpMessageKind()
                        == icu.funkye.clever.routing.Router.McpMessageKind.LOCAL_AUTH_REJECTED)
            return icu.funkye.clever.routing.Router.mcpAuthenticationRejected();
        // A legacy HTTP hook selection cannot switch to a snapshot after the hook runs.
        if (icu.funkye.clever.routing.Router.mcpMessageKind()
                == icu.funkye.clever.routing.Router.McpMessageKind.LOCAL_LEGACY) return legacy.handle(request);
        // An ineligible HTTP plugin selection must pin the established business route as well;
        // otherwise a later snapshot refresh can mix legacy HTTP hooks with snapshot dispatch.
        if (icu.funkye.clever.routing.Router.mcpMessageKind()
                == icu.funkye.clever.routing.Router.McpMessageKind.DIRECT_LEGACY) return legacy.handle(request);
        if (promptAccess != null && mayBeExtensionNotification(request) && isExtensionNotification(request)) {
            if (!request.headerValues(GatewayDirectProxySelector.HEADER).isEmpty()) return legacyOrUnavailable(request);
            boolean eligible;
            try {
                eligible = !oidcConfigured || usesLocalCredential(request) || oidcSafe.test(request);
            } catch (AuthenticationRejected rejected) {
                return ScopedValue.where(PROMPT_FAILURE, rejected.failure).call(() -> cached.handle(request));
            } catch (icu.funkye.clever.routing.Router.McpHttpAuthenticationRejected invalid) {
                return icu.funkye.clever.routing.Router.mcpAuthenticationRejected();
            } catch (SnapshotUnavailableException unavailable) {
                return ScopedValue.where(PROMPT_FAILURE, unavailable).call(() -> cached.handle(request));
            }
            if (!eligible) return legacyOrUnavailable(request);
            McpSnapshotAccess.View selected;
            try {
                selected = promptAccess.current(request);
            } catch (Exception unavailableOrUnauthenticated) {
                return ScopedValue.where(PROMPT_FAILURE, unavailableOrUnauthenticated)
                        .call(() -> cached.handle(request));
            }
            if (!notificationSafe.test(selected)) return legacyOrUnavailable(request);
            return ScopedValue.where(PROMPT_VIEW, selected).call(() -> cached.handle(request));
        }
        boolean snapshot;
        try {
            snapshot = useSnapshot(request);
        } catch (AuthenticationRejected rejected) {
            return ScopedValue.where(PROMPT_FAILURE, rejected.failure).call(() -> cached.handle(request));
        } catch (icu.funkye.clever.routing.Router.McpHttpAuthenticationRejected invalid) {
            return icu.funkye.clever.routing.Router.mcpAuthenticationRejected();
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/SnapshotMcpRouter.java:127", unavailable);
            // A later snapshot may already have recovered. Never skip the failed routing proof.
            return icu.funkye.clever.routing.Router.mcpSnapshotUnavailable();
        }
        if (!snapshot) return legacyOrUnavailable(request);
        String method = request.header("mcp-method");
        if (resourceLists && ("prompts/get".equals(method) || "resources/read".equals(method))) {
            if (promptAccess == null) return legacyOrUnavailable(request);
            McpSnapshotAccess.View selected;
            try {
                selected = promptAccess.current(request);
            } catch (Exception unavailableOrUnauthenticated) {
                // Preserve the initial failure: a second successful load could select
                // an incompatible generation without the routing proof.
                return ScopedValue.where(PROMPT_FAILURE, unavailableOrUnauthenticated)
                        .call(() -> cached.handle(request));
            }
            boolean eligible = exactFetchSafe != null
                    ? exactFetchSafe.test(selected, request)
                    : ("prompts/get".equals(method) ? promptSafe : resourceSafe).test(selected);
            if (!eligible) return legacyOrUnavailable(request);
            return ScopedValue.where(PROMPT_VIEW, selected).call(() -> cached.handle(request));
        }
        boolean safe;
        try {
            boolean bindingIndependent = method == null
                    || "tools/list".equals(method)
                    || "server/discover".equals(method)
                    || "notifications/cancelled".equals(method);
            safe = (bindingIndependent ? bindingIndependentPolicySafe : policySafe).getAsBoolean();
        } catch (SnapshotUnavailableException unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/SnapshotMcpRouter.java:141", unavailable);
            // Do not retry selection in the handler after the original policy proof failed.
            return icu.funkye.clever.routing.Router.mcpSnapshotUnavailable();
        }
        return safe ? cached.handle(request) : legacyOrUnavailable(request);
    }

    private GatewayResponse legacyOrUnavailable(GatewayRequest request) throws Exception {
        return icu.funkye.clever.routing.Router.hasSelectedMcpHttpSnapshot()
                ? icu.funkye.clever.routing.Router.mcpSnapshotUnavailable()
                : legacy.handle(request);
    }

    /** Avoid parsing normal, known request methods a second time on the hot path. */
    private static boolean mayBeExtensionNotification(GatewayRequest request) {
        var methods = request.headerValues("mcp-method");
        return methods.size() <= 1 && (methods.isEmpty() || !REQUEST_HEADERS.contains(methods.getFirst()));
    }

    private static boolean isExtensionNotification(GatewayRequest request) {
        var classified = icu.funkye.clever.routing.Router.mcpMessageKind();
        return classified == null
                ? McpGatewayHandler.isExtensionNotification(request)
                : classified == icu.funkye.clever.routing.Router.McpMessageKind.EXTENSION;
    }

    private static boolean isCancelledNotification(GatewayRequest request) {
        var classified = icu.funkye.clever.routing.Router.mcpMessageKind();
        return classified == null
                ? McpGatewayHandler.isCancelledNotification(request)
                : classified == icu.funkye.clever.routing.Router.McpMessageKind.CANCELLATION;
    }

    // Shared by HTTP hook selection so both stages use exactly the same routing qualification.
    boolean useSnapshot(GatewayRequest request) {
        List<String> methods = request.headerValues("mcp-method");
        if (methods.size() > 1) return false;
        String method = methods.isEmpty() ? "notifications/cancelled" : methods.getFirst();
        if (resourceLists
                ? !(method.equals("resources/list")
                        || method.equals("resources/templates/list")
                        || method.equals("prompts/list")
                        || method.equals("prompts/get")
                        || method.equals("resources/read"))
                : !(method.equals("tools/list")
                        || method.equals("tools/call")
                        || method.equals("server/discover")
                        || (method.equals("notifications/cancelled") && isCancelledNotification(request))))
            return false;
        if (oidcConfigured && !usesLocalCredential(request) && !oidcSafe.test(request)) return false;
        if (!request.headerValues(GatewayDirectProxySelector.HEADER).isEmpty()
                && (resourceLists
                        || !(method.equals("tools/list") || method.equals("tools/call"))
                        || !directSafe.test(request))) return false;
        return true;
    }

    boolean usesLocalCredential(GatewayRequest request) {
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
