package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcCompositeSnapshotStoreDomainTest {
    private static final List<Class<?>> REQUIRED = List.of(
            RegistryStore.class, ServerStore.class, IdentityStore.class, SessionTokenStore.class, ApiTokenStore.class);
    private static final List<Class<?>> OPTIONAL = List.of(
            LocalCatalogStore.class,
            A2AAgentStore.class,
            GrpcServiceStore.class,
            WorkloadStore.class,
            WorkloadCredentialStore.class);

    @Test
    void acceptsOnlyAnEntireFactoryOwnedTransactionDomain() throws Exception {
        String url = "jdbc:h2:mem:domain-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var first = new JdbcStorageBackend(config(url), cipher);
                var second = new JdbcStorageBackend(config(url), cipher)) {
            var stores = first.stores();
            var verified = JdbcCompositeSnapshotStoreDomain.verify(stores);
            assertThat(verified.primary()).isNotNull();
            assertThat(verified.capabilities())
                    .isEqualTo(new JdbcToolDiscoverySnapshotData.Capabilities(true, true, true));
            assertThat(verified.workload()).isTrue();
            var included = JdbcCompositeSnapshotLoader.forVerifiedResourcePrompts(stores, cipher)
                    .load();
            assertThat(included.resourcesAndPrompts()).isNotNull();
            assertThat(included.resourcesAndPrompts().hasLocalCatalog()).isTrue();

            var llm = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var llmFirst = llm.load();
            assertThat(llmFirst.sameData(llm.load())).isTrue();
            for (var type : List.of(
                    LlmCallerStore.class, LlmRegistry.class, LlmProviderAccountStore.class, LlmUsageStore.class)) {
                assertThatThrownBy(() -> JdbcLlmCompositeSnapshotLoader.forVerifiedStores(
                                copy(stores, type, second.stores().require(type))))
                        .as("different LLM transaction domain for %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> JdbcLlmCompositeSnapshotLoader.forVerifiedStores(copy(stores, type, null)))
                        .as("missing LLM store %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
            }

            var noLocal = copy(stores, LocalCatalogStore.class, null);
            var withoutLocal = JdbcCompositeSnapshotLoader.forVerifiedResourcePrompts(noLocal, cipher)
                    .load();
            assertThat(withoutLocal.resourcesAndPrompts()).isNotNull();
            assertThat(withoutLocal.resourcesAndPrompts().hasLocalCatalog()).isFalse();
            assertThatThrownBy(() -> withoutLocal.resourcesAndPrompts().listLocalResources(true))
                    .isInstanceOf(IllegalStateException.class);
            for (var type : List.of(
                    PluginRuntimeStore.class,
                    ToolPluginBindingStore.class,
                    A2AAgentPluginBindingStore.class,
                    GatewayGovernanceStore.class)) {
                assertThatThrownBy(() -> JdbcCompositeSnapshotLoader.forVerifiedResourcePrompts(
                                copy(stores, type, second.stores().require(type)), cipher))
                        .as("different policy pool for %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
                Object wrapper =
                        Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> null);
                assertThatThrownBy(() -> JdbcCompositeSnapshotLoader.forVerifiedResourcePrompts(
                                copy(stores, type, wrapper), cipher))
                        .as("untrusted policy wrapper for %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
            }

            assertThat(JdbcCompositeSnapshotStoreDomain.verify(copy(stores, LocalCatalogStore.class, null))
                            .capabilities())
                    .isEqualTo(new JdbcToolDiscoverySnapshotData.Capabilities(false, true, true));
            assertThat(JdbcCompositeSnapshotStoreDomain.verify(copy(stores, A2AAgentStore.class, null))
                            .capabilities())
                    .isEqualTo(new JdbcToolDiscoverySnapshotData.Capabilities(true, false, true));
            assertThat(JdbcCompositeSnapshotStoreDomain.verify(copy(stores, GrpcServiceStore.class, null))
                            .capabilities())
                    .isEqualTo(new JdbcToolDiscoverySnapshotData.Capabilities(true, true, false));
            var noWorkloads = copy(copy(stores, WorkloadStore.class, null), WorkloadCredentialStore.class, null);
            assertThat(JdbcCompositeSnapshotStoreDomain.verify(noWorkloads).workload())
                    .isFalse();

            javax.sql.DataSource arbitrary = (javax.sql.DataSource) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {javax.sql.DataSource.class}, (p, m, a) -> null);
            assertThatThrownBy(() -> JdbcCompositeSnapshotStoreDomain.verify(
                            copy(stores, RegistryStore.class, new JdbcRegistryStore(arbitrary, cipher))))
                    .as("untrusted primary data source")
                    .isInstanceOf(IllegalStateException.class);

            for (var type : REQUIRED) {
                assertThatThrownBy(() -> JdbcCompositeSnapshotStoreDomain.verify(copy(stores, type, null)))
                        .as("required store %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
            }
            for (var type : java.util.stream.Stream.concat(REQUIRED.stream(), OPTIONAL.stream())
                    .toList()) {
                assertThatThrownBy(() -> JdbcCompositeSnapshotStoreDomain.verify(
                                copy(stores, type, second.stores().require(type))))
                        .as("different pool for %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
                Object wrapper =
                        Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> null);
                assertThatThrownBy(() -> JdbcCompositeSnapshotStoreDomain.verify(copy(stores, type, wrapper)))
                        .as("untrusted wrapper for %s", type.getSimpleName())
                        .isInstanceOf(IllegalStateException.class);
            }
            assertThatThrownBy(() -> JdbcCompositeSnapshotStoreDomain.verify(copy(stores, WorkloadStore.class, null)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() ->
                            JdbcCompositeSnapshotStoreDomain.verify(copy(stores, WorkloadCredentialStore.class, null)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void llmSnapshotSurvivesTemporaryOutageAndRejectsRotatedCredentialAfterRefresh() throws Exception {
        String url = "jdbc:h2:mem:llm-domain-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(
                Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("llm-owner", null, null, "hash", false, List.of());
            var team =
                    identities.createTeam("llm-team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var provider = new LlmRegistry.Provider(
                    "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
            registry.createProvider(provider, "old-secret");
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            long now = java.time.Instant.now().getEpochSecond();
            var token = new icu.funkye.clever.auth.ApiTokenRecord(
                    "caller",
                    owner.id(),
                    "caller",
                    java.util.Set.of("llm.invoke"),
                    java.util.Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, java.util.Set.of(model.id()));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var offline = new java.util.concurrent.atomic.AtomicBoolean();
            var failed = new java.util.concurrent.CountDownLatch(1);
            try (var snapshots = new icu.funkye.clever.snapshot.BoundedSnapshot<>(
                    () -> {
                        if (offline.get()) {
                            failed.countDown();
                            throw new java.sql.SQLTransientConnectionException("simulated outage");
                        }
                        return loader.load();
                    },
                    java.time.Duration.ofMillis(50),
                    java.time.Duration.ofMillis(500),
                    JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                    java.time.Duration.ofSeconds(5))) {
                snapshots.start();
                JdbcLlmCompositeSnapshotLoader.Snapshot initial = null;
                long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while (initial == null && System.nanoTime() < end) {
                    try {
                        initial = snapshots.get();
                    } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        Thread.sleep(10);
                    }
                }
                assertThat(initial).isNotNull();
                var selected = initial.routes().resolve("caller", team, "chat").getFirst();
                var policy = new icu.funkye.clever.upstream.UpstreamTargetPolicy(java.util.Set.of("127.0.0.1"), false);
                offline.set(true);
                assertThat(failed.await(3, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                registry.updateProvider(provider, true, "new-secret");
                var old = snapshots.get();
                assertThat(old.<String>dispatch(
                                "caller",
                                selected,
                                null,
                                owner.id(),
                                policy,
                                () -> {},
                                (actual, adapter, endpoint, secret) -> secret))
                        .isEqualTo("old-secret");
                offline.set(false);
                JdbcLlmCompositeSnapshotLoader.Snapshot refreshed = null;
                end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < end) {
                    var candidate = snapshots.get();
                    if (!candidate.sameData(old)) {
                        refreshed = candidate;
                        break;
                    }
                    Thread.sleep(20);
                }
                assertThat(refreshed).isNotNull();
                var current = refreshed.routes().resolve("caller", team, "chat").getFirst();
                assertThat(current.providerVersion()).isGreaterThan(selected.providerVersion());
                assertThat(refreshed.<String>dispatch(
                                "caller",
                                current,
                                null,
                                owner.id(),
                                policy,
                                () -> {},
                                (actual, adapter, endpoint, secret) -> secret))
                        .isEqualTo("new-secret");
                var latest = refreshed;
                assertThatThrownBy(() -> latest.dispatch(
                                "caller",
                                selected,
                                null,
                                owner.id(),
                                policy,
                                () -> {},
                                (actual, adapter, endpoint, secret) -> secret))
                        .isInstanceOf(LlmRegistry.Conflict.class);
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static StoreRegistry copy(StoreRegistry source, Class<?> type, Object replacement) {
        var builder = StoreRegistry.builder();
        source.capabilities().forEach((key, value) -> {
            if (key != type) builder.add((Class) key, value);
            else if (replacement != null) builder.add((Class) key, replacement);
        });
        return builder.build();
    }

    private static CleverConfig config(String url) throws Exception {
        CleverConfig defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "databaseMaxPoolSize" -> 5;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}
