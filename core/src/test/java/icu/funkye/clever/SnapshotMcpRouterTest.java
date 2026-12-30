package icu.funkye.clever;

import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotMcpRouterTest {
    @Test
    void rejectsAmbiguousMcpAuthorityModes() {
        assertThatThrownBy(() -> ProductionSnapshotSettings.from(Map.of("CLEVER_MCP_AUTHORIZATION_MODE", "local")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProductionSnapshotSettings.from(
                        Map.of("CLEVER_MCP_AUTHORIZATION_MODE", "memory", "CLEVER_SNAPSHOT_ENABLED", "false")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void extensionNotificationClassificationRequiresTheFullProtocolValidator() {
        var headers = Map.of(
                "Content-Type", List.of("application/json"), "Accept", List.of("application/json, text/event-stream"));
        java.util.function.Predicate<String> classified =
                body -> icu.funkye.clever.mcp.McpGatewayHandler.isExtensionNotification(new GatewayRequest(
                        "POST", "/mcp", "", headers, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), null));
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}"))
                .isTrue();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"notifications/progress\"}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"notifications/progress\"}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\"}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .isFalse();
        assertThat(classified.test(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":null}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"method\":\"x\"}"))
                .isFalse();
        assertThat(classified.test("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"} {}"))
                .isFalse();
    }

    @Test
    void oidcRoutingRequiresExplicitEligibilityAndStaleSnapshotFailsClosed() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var selectorCalls = new java.util.concurrent.atomic.AtomicInteger();
        var router = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.empty(),
                () -> true,
                () -> true,
                false,
                ignored -> false,
                request -> {
                    selectorCalls.incrementAndGet();
                    return true;
                });
        assertThat(router.handle(request("tools/list", "Bearer external.oidc.token", false))
                        .status())
                .isEqualTo(204);
        assertThat(selectorCalls).hasValue(1);
        var fallback = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.empty(),
                () -> true,
                () -> true,
                false,
                ignored -> false,
                ignored -> false);
        assertThat(fallback.handle(request("tools/list", "Bearer external.oidc.token", false))
                        .status())
                .isEqualTo(205);
        var stale = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.empty(),
                () -> true,
                () -> true,
                false,
                ignored -> false,
                ignored -> {
                    throw new BoundedSnapshot.SnapshotUnavailableException();
                });
        assertThat(stale.handle(request("tools/list", "Bearer external.oidc.token", false))
                        .status())
                .isEqualTo(503);
    }

    @Test
    void productionSettingsAreStrictAndUseConfiguredAge() {
        var defaults = ProductionSnapshotSettings.from(Map.of());
        assertThat(defaults.enabled()).isTrue();
        assertThat(defaults.explicit()).isFalse();
        assertThat(defaults.delegation()).isEqualTo(ProductionSnapshotSettings.Delegation.MEMORY);
        var memory = ProductionSnapshotSettings.from(Map.of(ProductionSnapshotSettings.AUTHORIZATION_MODE, "memory"));
        assertThat(memory.explicit()).isTrue();
        assertThat(memory.delegation()).isEqualTo(ProductionSnapshotSettings.Delegation.MEMORY);
        var live = ProductionSnapshotSettings.from(Map.of(ProductionSnapshotSettings.AUTHORIZATION_MODE, "database"));
        assertThat(live.delegation()).isEqualTo(ProductionSnapshotSettings.Delegation.DATABASE);
        assertThat(new ProductionSnapshotSettings(
                        live.enabled(),
                        live.explicit(),
                        live.maxStaleness(),
                        live.refreshInterval(),
                        live.outageMaxAge()))
                .isEqualTo(live);
        assertThat(defaults.maxStaleness().toMillis()).isEqualTo(5000);
        var selected = ProductionSnapshotSettings.from(
                Map.of("CLEVER_SNAPSHOT_ENABLED", "false", "CLEVER_SNAPSHOT_MAX_STALENESS_MS", "2000"));
        assertThat(selected.enabled()).isFalse();
        assertThat(selected.delegation()).isEqualTo(ProductionSnapshotSettings.Delegation.DATABASE);
        assertThat(selected.explicit()).isTrue();
        assertThat(selected.maxStaleness().toMillis()).isEqualTo(2000);
        assertThat(selected.refreshInterval().toMillis()).isEqualTo(500);
        assertThatThrownBy(() -> ProductionSnapshotSettings.from(Map.of("CLEVER_SNAPSHOT_ENABLED", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unsupportedStorageIsNotMisrepresentedAsAValidSnapshotDomain() throws Exception {
        var core = new ApplicationComponents.Core(
                null,
                null,
                null,
                null,
                null,
                StoreRegistry.builder().build(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        try (var lifecycle = new ApplicationLifecycle()) {
            assertThat(ApplicationRoutes.openProductionSnapshot(
                            core, null, lifecycle, ProductionSnapshotSettings.from(Map.of())))
                    .isNull();
            assertThatThrownBy(() -> ApplicationRoutes.openProductionSnapshot(
                            core,
                            null,
                            lifecycle,
                            ProductionSnapshotSettings.from(Map.of("CLEVER_SNAPSHOT_ENABLED", "true"))))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(ApplicationRoutes.openProductionSnapshot(
                            core,
                            null,
                            lifecycle,
                            ProductionSnapshotSettings.from(Map.of("CLEVER_SNAPSHOT_ENABLED", "false"))))
                    .isNull();
        }
    }

    @Test
    void unsupportedBindingsUseLegacyButUnavailableSnapshotNeverFallsBack() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var legacy = new java.util.concurrent.atomic.AtomicInteger();
        var router = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> {
                    legacy.incrementAndGet();
                    return GatewayResponse.empty(205);
                },
                jwt,
                false,
                Optional.empty(),
                () -> false);
        assertThat(router.handle(request("tools/list", null, false)).status()).isEqualTo(205);
        var stale = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> {
                    legacy.incrementAndGet();
                    return GatewayResponse.empty(205);
                },
                jwt,
                false,
                Optional.empty(),
                () -> {
                    throw new BoundedSnapshot.SnapshotUnavailableException();
                });
        assertThat(stale.handle(request("tools/list", null, false)).status()).isEqualTo(503);
        assertThat(legacy).hasValue(1);
        var thrownByLegacy = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> {
                    throw new BoundedSnapshot.SnapshotUnavailableException();
                },
                jwt,
                false,
                Optional.empty(),
                () -> false);
        assertThatThrownBy(() -> thrownByLegacy.handle(request("tools/list", null, false)))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
    }

    @Test
    void directProxyNeverDispatchesWhenInitialSelectionFailsEvenIfItImmediatelyRecovers() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        long now = Instant.now().getEpochSecond();
        var token = new icu.funkye.clever.auth.ApiTokenRecord(
                java.util.UUID.randomUUID().toString(),
                "human-owner",
                "delegated",
                java.util.Set.of("tools.read"),
                java.util.Set.of(),
                false,
                now,
                now + 3600,
                null);
        String bearer = "Bearer " + jwt.issueApiToken(token);
        var selections = new java.util.concurrent.atomic.AtomicInteger();
        var cachedCalls = new java.util.concurrent.atomic.AtomicInteger();
        var legacyCalls = new java.util.concurrent.atomic.AtomicInteger();
        var router = new SnapshotMcpRouter(
                request -> {
                    cachedCalls.incrementAndGet();
                    return GatewayResponse.empty(204);
                },
                request -> {
                    legacyCalls.incrementAndGet();
                    return GatewayResponse.empty(205);
                },
                jwt,
                false,
                Optional.empty(),
                () -> true,
                false,
                request -> {
                    if (selections.getAndIncrement() == 0) throw new BoundedSnapshot.SnapshotUnavailableException();
                    // After recovery a human-delegated API token must take its JDBC path.
                    return false;
                });
        var request = request("tools/list", bearer, true);
        assertThat(router.handle(request).status()).isEqualTo(503);
        assertThat(cachedCalls).hasValue(0);
        assertThat(legacyCalls).hasValue(0);
        assertThat(selections).hasValue(1);
        assertThat(router.handle(request).status()).isEqualTo(205);
        assertThat(cachedCalls).hasValue(0);
        assertThat(legacyCalls).hasValue(1);
    }

    @Test
    void legacyHttpSelectionPinsBusinessRouteEvenIfSnapshotBecomesEligible() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var business = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty(),
                () -> true,
                false,
                request -> true);
        var http = new icu.funkye.clever.routing.Router();
        http.configureMcpHttpSnapshot((incoming, rejected) -> new icu.funkye.clever.routing.Router.McpHttpSelection(
                null, icu.funkye.clever.routing.Router.McpMessageKind.DIRECT_LEGACY));
        var request = request("tools/call", null, true);
        assertThat(business.handle(request).status()).isEqualTo(204);
        assertThat(http.withMcpHttpSnapshot(request, null, () -> business.handle(request))
                        .status())
                .isEqualTo(205);
    }

    @Test
    void selectedHttpSnapshotCannotFallBackWhenBusinessPolicyBecomesIneligible() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var cachedCalls = new java.util.concurrent.atomic.AtomicInteger();
        var legacyCalls = new java.util.concurrent.atomic.AtomicInteger();
        var business = new SnapshotMcpRouter(
                request -> {
                    cachedCalls.incrementAndGet();
                    return GatewayResponse.empty(204);
                },
                request -> {
                    legacyCalls.incrementAndGet();
                    return GatewayResponse.empty(205);
                },
                jwt,
                false,
                Optional.empty(),
                () -> false);
        var generation = new Object();
        var http = new icu.funkye.clever.routing.Router();
        http.configureMcpHttpSnapshot((incoming, rejected) -> new icu.funkye.clever.routing.Router.McpHttpSelection(
                new icu.funkye.clever.routing.Router.McpHttpSnapshot(generation, () -> generation),
                icu.funkye.clever.routing.Router.McpMessageKind.OTHER));
        var request = request("tools/call", null, false);
        assertThat(http.withMcpHttpSnapshot(request, null, () -> business.handle(request))
                        .status())
                .isEqualTo(503);
        assertThat(cachedCalls).hasValue(0);
        assertThat(legacyCalls).hasValue(0);
    }

    @Test
    void directProxyUsesSnapshotOnlyWhenEligibleAndFailsClosedWhenStale() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var eligible = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty(),
                () -> true,
                false,
                request -> true);
        assertThat(eligible.handle(request("tools/list", null, true)).status()).isEqualTo(204);
        assertThat(eligible.handle(request("tools/call", null, true)).status()).isEqualTo(204);
        assertThat(eligible.handle(request("server/discover", null, true)).status())
                .isEqualTo(205);
        var unsupported = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty(),
                () -> true,
                false,
                request -> false);
        assertThat(unsupported.handle(request("tools/call", null, true)).status())
                .isEqualTo(205);
        var stale = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty(),
                () -> true,
                false,
                request -> {
                    throw new BoundedSnapshot.SnapshotUnavailableException();
                });
        assertThat(stale.handle(request("tools/call", null, true)).status()).isEqualTo(503);
        var staleWithOidc = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(503),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.empty(),
                () -> true,
                false,
                request -> {
                    throw new BoundedSnapshot.SnapshotUnavailableException();
                });
        assertThat(staleWithOidc
                        .handle(request("tools/call", "Bearer external.oidc.token", true))
                        .status())
                .isEqualTo(205);
        assertThat(staleWithOidc.handle(request("tools/call", null, true)).status())
                .isEqualTo(503);
    }

    @Test
    void routesOnlyStrictlyValidatedCancellationNotifications() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var router = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty());
        String valid = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}";
        assertThat(router.handle(notification(valid, true, false)).status()).isEqualTo(204);
        assertThat(router.handle(notification(valid, false, false)).status()).isEqualTo(204);
        assertThat(router.handle(notification(valid, true, true)).status()).isEqualTo(205);
        assertThat(router.handle(notification(
                                valid.replace("notifications/cancelled", "notifications/other"), true, false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(notification(
                                valid.replace("\"requestId\":1", "\"requestId\":1,\"requestId\":2"), true, false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(notification(valid + "{}", true, false)).status())
                .isEqualTo(205);
        assertThat(router.handle(notification(valid.replace("\"method\":", "\"id\":1,\"method\":"), true, false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(notification(valid.replace("\"method\":", "\"id\":1,\"method\":"), false, false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(notification(valid + "{}", false, false)).status())
                .isEqualTo(205);
        assertThat(router.handle(notification(valid, false, true)).status()).isEqualTo(205);
        var oidcRouter = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.empty());
        var external = notification(valid, true, false);
        var externalHeaders = new java.util.HashMap<>(external.headers());
        externalHeaders.put("authorization", List.of("Bearer external.oidc.token"));
        var externalRequest = new GatewayRequest("POST", "/mcp", "", externalHeaders, external.body(), null);
        assertThat(oidcRouter.handle(externalRequest).status()).isEqualTo(205);
    }

    @Test
    void extensionNotificationKeepsSelectionFailuresAndDoesNotRetryThroughLegacy() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var request = notification(
                        """
                {"jsonrpc":"2.0","method":"notifications/progress","params":{}}
                """,
                        false,
                        false)
                .withHeaders(Map.of(
                        "Content-Type", List.of("application/json"),
                        "Accept", List.of("application/json, text/event-stream"),
                        "Authorization", List.of("Bearer external.oidc.token")));
        var rejected = new icu.funkye.clever.auth.AuthenticationException("invalid");
        var source = SnapshotMcpRouter.bindPromptView(ignored -> {
            throw new AssertionError("a failed selection must not be retried");
        });
        for (RuntimeException failure : List.of(
                new SnapshotMcpRouter.AuthenticationRejected(rejected),
                new icu.funkye.clever.routing.Router.McpHttpAuthenticationRejected(),
                new BoundedSnapshot.SnapshotUnavailableException())) {
            var router = new SnapshotMcpRouter(
                    req -> {
                        assertThatThrownBy(() -> source.current(req))
                                .isSameAs(
                                        failure instanceof SnapshotMcpRouter.AuthenticationRejected
                                                ? rejected
                                                : failure);
                        return GatewayResponse.empty(
                                failure instanceof SnapshotMcpRouter.AuthenticationRejected ? 401 : 503);
                    },
                    ignored -> {
                        throw new AssertionError("legacy");
                    },
                    jwt,
                    true,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    false,
                    ignored -> false,
                    ignored -> {
                        throw failure;
                    },
                    source,
                    ignored -> false,
                    ignored -> false,
                    ignored -> true);
            assertThat(router.handle(request).status())
                    .isEqualTo(failure instanceof BoundedSnapshot.SnapshotUnavailableException ? 503 : 401);
        }
        assertThatThrownBy(() -> source.current(request)).isInstanceOf(AssertionError.class);
    }

    private static GatewayRequest notification(String body, boolean methodHeader, boolean direct) {
        var headers = new java.util.HashMap<String, List<String>>();
        headers.put("Content-Type", List.of("application/json"));
        headers.put("Accept", List.of("application/json, text/event-stream"));
        if (methodHeader) headers.put("Mcp-Method", List.of("notifications/cancelled"));
        if (direct) headers.put("X-Context-Forge-Gateway-Id", List.of("gateway"));
        return new GatewayRequest(
                "POST", "/mcp", "", headers, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), null);
    }

    @Test
    void a2aInvocationsUseTheSameBoundedSnapshotRoute() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        var router = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                false,
                Optional.empty());
        for (var names : List.of(List.of("a2a_planner"), List.of("=?base64?YTJhX3BsYW5uZXI=?="))) {
            var req = new GatewayRequest(
                    "POST",
                    "/mcp",
                    "",
                    Map.of("Mcp-Method", List.of("tools/call"), "Mcp-Name", names),
                    new byte[0],
                    null);
            assertThat(router.handle(req).status()).as(names.toString()).isEqualTo(204);
        }
        var ordinary = new GatewayRequest(
                "POST",
                "/mcp",
                "",
                Map.of("Mcp-Method", List.of("tools/call"), "Mcp-Name", List.of("immediate")),
                new byte[0],
                null);
        assertThat(router.handle(ordinary).status()).isEqualTo(204);
    }

    @Test
    void routesLocalToolsButPreservesExternalOidcDirectProxyAndOtherMethods() throws Exception {
        var jwt = new LocalJwtService(Optional.of("01234567890123456789012345678901"));
        long now = Instant.now().getEpochSecond();
        String local = jwt.issueSessionToken("user", null, now, now + 60);
        var router = new SnapshotMcpRouter(
                request -> GatewayResponse.empty(204),
                request -> GatewayResponse.empty(205),
                jwt,
                true,
                Optional.of("bootstrap-token"));
        assertThat(router.handle(request("tools/list", null, false)).status()).isEqualTo(204);
        assertThat(router.handle(request("server/discover", "Bearer " + local, false))
                        .status())
                .isEqualTo(204);
        // The unsigned header selects the snapshot handler, which must still authenticate the token.
        String forged = local.substring(0, local.lastIndexOf('.') + 1) + "AA";
        assertThat(router.handle(request("tools/list", "Bearer " + forged, false))
                        .status())
                .isEqualTo(204);
        // Oversized but valid local headers are still routed through the verified fallback.
        String header = java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("{\"alg\":\"HS256\",\"padding\":\"" + "a".repeat(2500) + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String claims = local.split("\\.")[1];
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(
                "01234567890123456789012345678901".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        mac.doFinal((header + "." + claims).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        String oversizedHeaderToken = header + "." + claims + "." + signature;
        assertThat(router.handle(request("tools/list", "Bearer " + oversizedHeaderToken, false))
                        .status())
                .isEqualTo(204);
        assertThat(router.handle(request("server/discover", "Bearer external.oidc.token", false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(request("server/discover", "Bearer " + local, true))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(request("tools/call", "Bearer " + local, false))
                        .status())
                .isEqualTo(204);
        assertThat(router.handle(request("tools/call", "Bearer bootstrap-token", false))
                        .status())
                .isEqualTo(204);
        assertThat(router.handle(request("tools/call", "Bearer cwk_test", false))
                        .status())
                .isEqualTo(204);
        assertThat(router.handle(request("tools/call", "Bearer external.oidc.token", false))
                        .status())
                .isEqualTo(205);
        assertThat(router.handle(request("tools/call", "Bearer " + local, true)).status())
                .isEqualTo(205);
        assertThat(router.handle(request("resources/list", "Bearer " + local, false))
                        .status())
                .isEqualTo(205);
    }

    private static GatewayRequest request(String method, String auth, boolean direct) {
        var headers = new java.util.HashMap<String, List<String>>();
        headers.put("Mcp-Method", List.of(method));
        if (auth != null) headers.put("Authorization", List.of(auth));
        if (direct) headers.put("X-Context-Forge-Gateway-Id", List.of("gateway"));
        return new GatewayRequest("POST", "/mcp", "", headers, new byte[0], null);
    }
}
