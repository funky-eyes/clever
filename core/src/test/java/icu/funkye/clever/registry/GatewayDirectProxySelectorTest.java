package icu.funkye.clever.registry;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayDirectProxySelectorTest {
    private static final GatewayPreviewMetadata DIRECT = new GatewayPreviewMetadata(
            "proxy-1", "private-proxy", true, Visibility.PRIVATE, null, "owner-1", 12L, GatewayMode.DIRECT_PROXY);

    @Test
    void acceptsOnlySupportedModesAndSingleStrictSelector() {
        assertThat(GatewayMode.parse(null)).isEqualTo(GatewayMode.CATALOG);
        assertThat(GatewayMode.parse("DIRECT_PROXY")).isEqualTo(GatewayMode.DIRECT_PROXY);
        assertThatThrownBy(() -> GatewayMode.parse("unknown")).isInstanceOf(IllegalArgumentException.class);
        assertThat(GatewayDirectProxySelector.selectorId(request(Map.of()))).isNull();
        assertThat(GatewayDirectProxySelector.selectorId(
                        request(Map.of("X-Context-Forge-Gateway-Id", List.of("proxy-1")))))
                .isEqualTo("proxy-1");
        for (List<String> invalid : List.of(
                List.of(""),
                List.of("proxy-1", "proxy-2"),
                List.of("proxy 1"),
                List.of("proxy/1"),
                List.of("x".repeat(65)))) {
            assertThatThrownBy(() -> GatewayDirectProxySelector.selectorId(
                            request(Map.of("X-Context-Forge-Gateway-Id", invalid))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> GatewayDirectProxySelector.selectorId(request(Map.of(
                        "X-Context-Forge-Gateway-Id", List.of("proxy-1"),
                        "x-context-forge-gateway-id", List.of("proxy-2")))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void authorizationUsesMetadataOnlyAndNeverExpandsPrivateOwnerScope() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(), new Class<?>[] {RegistryStore.class}, (proxy, method, args) -> {
                    if ("getGatewayPreviewMetadata".equals(method.getName())) {
                        reads.incrementAndGet();
                        return switch ((String) args[0]) {
                            case "proxy-1" -> Optional.of(DIRECT);
                            case "catalog" ->
                                Optional.of(new GatewayPreviewMetadata(
                                        "catalog",
                                        "catalog",
                                        true,
                                        Visibility.PUBLIC,
                                        null,
                                        null,
                                        1L,
                                        GatewayMode.CATALOG));
                            default -> Optional.empty();
                        };
                    }
                    throw new AssertionError("Must not enumerate or decrypt Gateway: " + method.getName());
                });
        GatewayRequest request = request(Map.of("X-Context-Forge-Gateway-Id", List.of("proxy-1")));
        Principal owner =
                new Principal("owner-1", CredentialType.SESSION, Set.of("tools.preview"), Set.of("team-a"), false);
        Principal unrelated =
                new Principal("owner-2", CredentialType.SESSION, Set.of("tools.preview"), Set.of("team-a"), false);
        assertThat(GatewayDirectProxySelector.authorized(registry, request, owner, "tools.preview", false))
                .contains(DIRECT);
        int before = reads.get();
        assertThat(GatewayDirectProxySelector.authorized(registry, request, unrelated, "tools.preview", false))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorized(registry, request, owner, "tools.execute", false))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorized(registry, request, owner, "tools.preview", true))
                .isEmpty();
        for (Principal unauthenticated : java.util.Arrays.asList(null, Principal.anonymous())) {
            assertThat(GatewayDirectProxySelector.authorized(
                            registry, request, unauthenticated, "tools.preview", false))
                    .isEmpty();
        }
        Principal unrestrictedOwner = new Principal(
                "owner-1",
                CredentialType.SESSION,
                Set.of("tools.preview"),
                Map.of(),
                Set.of("team-a"),
                false,
                null,
                new WorkloadIdentity("workload-1", WorkloadKind.AGENT, "agent-1", null));
        assertThat(GatewayDirectProxySelector.authorized(registry, request, unrestrictedOwner, "tools.preview", false))
                .contains(DIRECT);
        assertThat(reads.get() - before).isEqualTo(2);
        assertThat(GatewayDirectProxySelector.authorized(registry, request(Map.of()), owner, "tools.preview", false))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorized(
                        registry,
                        request(Map.of("X-Context-Forge-Gateway-Id", List.of("catalog"))),
                        owner,
                        "tools.preview",
                        false))
                .isEmpty();
        var snapshot = new GatewayRecord(
                "proxy-1",
                "private-proxy",
                "https://example.test/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "owner-1",
                Map.of(),
                List.of(),
                0,
                0,
                12,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        assertThat(GatewayDirectProxySelector.authorizedSnapshot(request, owner, "tools.preview", false, snapshot))
                .contains(DIRECT);
        assertThat(GatewayDirectProxySelector.authorizedSnapshot(request, unrelated, "tools.preview", false, snapshot))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorizedSnapshot(request, owner, "tools.execute", false, snapshot))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorizedSnapshot(request, owner, "tools.preview", true, snapshot))
                .isEmpty();
        assertThat(GatewayDirectProxySelector.authorizedSnapshot(
                        request(Map.of("X-Context-Forge-Gateway-Id", List.of("another"))),
                        owner,
                        "tools.preview",
                        false,
                        snapshot))
                .isEmpty();
        assertThat(reads.get() - before).isEqualTo(3);
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/tools/preview/name", null, headers, new byte[0], null);
    }
}
