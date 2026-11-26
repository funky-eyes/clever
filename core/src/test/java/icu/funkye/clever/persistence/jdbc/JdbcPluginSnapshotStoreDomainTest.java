package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcPluginSnapshotStoreDomainTest {
    @Test
    void acceptsOnlyTheSameFactoryOwnedPool() throws Exception {
        String url = "jdbc:h2:mem:plugin-domain-" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var first = new JdbcStorageBackend(config(url), cipher);
                var second = new JdbcStorageBackend(config(url), cipher)) {
            var domain = JdbcCompositeSnapshotStoreDomain.verify(first.stores());
            assertThat(JdbcPluginSnapshotStoreDomain.verify(first.stores(), domain.primary()))
                    .isEqualTo(new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            var original = first.stores();
            var builder = StoreRegistry.builder();
            original.capabilities().forEach((key, value) -> {
                if (key != PluginRuntimeStore.class) add(builder, key, value);
                else builder.add(PluginRuntimeStore.class, second.stores().require(PluginRuntimeStore.class));
            });
            assertThatThrownBy(() -> JdbcPluginSnapshotStoreDomain.verify(builder.build(), domain.primary()))
                    .isInstanceOf(IllegalStateException.class);
            var loader = new JdbcCompositeSnapshotLoader(
                    domain.primary(),
                    cipher,
                    domain.capabilities(),
                    domain.workload(),
                    JdbcPluginSnapshotStoreDomain.verify(original, domain.primary()));
            var before = loader.load();
            original.require(PluginRuntimeStore.class).setGloballyEnabled(false, "test");
            var after = loader.load();
            assertThat(after.pluginPolicy().runtimeSnapshot().globallyEnabled()).isFalse();
            assertThat(after.pluginPolicy()).isNotSameAs(before.pluginPolicy());
            assertThat(original.find(ToolPluginBindingStore.class)).isPresent();
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void add(StoreRegistry.Builder builder, Class key, Object value) {
        builder.add(key, value);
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
