package icu.funkye.clever.grpc;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcMcpToolPreviewLookupTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void targetedPreviewReadsOnlyMatchingSnapshotsAndServerAssociations() throws Exception {
        GrpcServiceRecord health = service("health-id", "health");
        GrpcServiceRecord unrelated = service("billing-id", "billing");
        GrpcMethodDefinition unary = method("Check", false);
        GrpcMethodDefinition streaming = method("Watch", true);
        AtomicReference<GrpcDiscoverySnapshot> current =
                new AtomicReference<>(snapshot(health, true, List.of(unary, streaming)));

        AtomicReference<List<GrpcServiceRecord>> registrations = new AtomicReference<>(List.of(health, unrelated));
        AtomicInteger listReads = new AtomicInteger();
        AtomicInteger getReads = new AtomicInteger();
        AtomicInteger healthSnapshotReads = new AtomicInteger();
        AtomicInteger unaryCalls = new AtomicInteger();

        GrpcServiceStore store = (GrpcServiceStore) Proxy.newProxyInstance(
                GrpcServiceStore.class.getClassLoader(),
                new Class<?>[] {GrpcServiceStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "list" -> {
                        listReads.incrementAndGet();
                        yield registrations.get();
                    }
                    case "get" -> {
                        getReads.incrementAndGet();
                        yield registrations.get().stream()
                                .filter(service -> service.id().equals((String) args[0]))
                                .findFirst();
                    }
                    case "discovery" -> {
                        // The service-name prefix must be checked BEFORE any
                        // snapshot read. The unrelated service is intentionally
                        // configured to fail hard if its discovery is consulted.
                        if (!health.id().equals(args[0])) {
                            throw new AssertionError("Unrelated gRPC Snapshot was read");
                        }
                        healthSnapshotReads.incrementAndGet();
                        yield Optional.of(current.get());
                    }
                    default -> throw new AssertionError("Preview attempted a mutation: " + method.getName());
                });
        GrpcMcpToolProvider provider = new GrpcMcpToolProvider(store, (s, snap, m, a) -> {
            unaryCalls.incrementAndGet();
            throw new AssertionError("Preview invoked a gRPC unary method");
        });

        Principal readOnly = new Principal(
                "readonly", CredentialType.API_TOKEN, Set.of("grpc.read", "tools.preview"), Map.of(), Set.of(), false);
        Principal previewOnly =
                new Principal("preview", CredentialType.API_TOKEN, Set.of("tools.preview"), Map.of(), Set.of(), false);
        String name = GrpcMcpToolProvider.toolName(health, unary);
        String streamingName = GrpcMcpToolProvider.toolName(health, streaming);

        assertThat(provider.findForPreview(name, previewOnly, null)).isEmpty();
        assertThat(provider.findForPreview("a2a_planner", readOnly, null)).isEmpty();
        assertThat(provider.findForPreview(name, readOnly, Set.of())).isEmpty();
        assertThat(listReads).hasValue(0);
        assertThat(getReads).hasValue(0);
        assertThat(healthSnapshotReads).hasValue(0);

        assertThat(provider.findForPreview(name, readOnly, Set.of(unrelated.id())))
                .isEmpty();
        assertThat(listReads).hasValue(0);
        assertThat(getReads).hasValue(1);
        assertThat(healthSnapshotReads).hasValue(0);

        var scoped = provider.findForPreview(name, readOnly, Set.of(health.id()));
        assertThat(scoped).hasSize(1);
        assertThat(scoped.getFirst().toolName()).isEqualTo(name);
        assertThat(scoped.getFirst().method()).isEqualTo(unary);
        assertThat(listReads).hasValue(0);
        assertThat(getReads).hasValue(2);
        assertThat(healthSnapshotReads).hasValue(1);
        assertThat(provider.findForInvoke(name, readOnly)).isEmpty();

        assertThat(provider.findForPreview(name, readOnly, null)).hasSize(1);
        assertThat(listReads).hasValue(1);
        assertThat(healthSnapshotReads).hasValue(2);
        assertThat(provider.findForPreview(streamingName, readOnly, null)).isEmpty();
        assertThat(unaryCalls).hasValue(0);

        // A stale or unreachable snapshot must never be previewed.
        current.set(new GrpcDiscoverySnapshot(
                health.id(), health.version() + 1, true, 1, List.of(unary), "secret-descriptor", 1L));
        assertThat(provider.findForPreview(name, readOnly, Set.of(health.id()))).isEmpty();
        current.set(snapshot(health, false, List.of(unary)));
        assertThat(provider.findForPreview(name, readOnly, Set.of(health.id()))).isEmpty();

        // Return ALL exact candidates so the caller's conflict guard can fail
        // closed. Never pick a first match when the catalog is ambiguous.
        current.set(snapshot(health, true, List.of(unary)));
        registrations.set(List.of(health, health));
        assertThat(provider.findForPreview(name, readOnly, null)).hasSize(2);
        assertThat(unaryCalls).hasValue(0);
    }

    private static GrpcServiceRecord service(String id, String name) {
        return new GrpcServiceRecord(
                id,
                name,
                "127.0.0.1:65534",
                null,
                true,
                false,
                null,
                null,
                JSON.createObjectNode().put("token", "secret"),
                List.of(),
                1000L,
                8192L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                3L);
    }

    private static GrpcMethodDefinition method(String name, boolean serverStreaming) {
        return new GrpcMethodDefinition(
                "example.health.Health",
                name,
                "example.health.Health." + name,
                "example.health.Input",
                "example.health.Output",
                false,
                serverStreaming,
                JSON.createObjectNode().put("type", "object"),
                null);
    }

    private static GrpcDiscoverySnapshot snapshot(
            GrpcServiceRecord service, boolean reachable, List<GrpcMethodDefinition> methods) {
        return new GrpcDiscoverySnapshot(
                service.id(), service.version(), reachable, 1, methods, "secret-descriptor", 1L);
    }
}
