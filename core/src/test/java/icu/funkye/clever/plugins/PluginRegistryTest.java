package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class PluginRegistryTest {
    @Test
    void snapshotGlobalResolutionHonorsConfiguredDefaultAndDurableOverrideWithoutStoreReads() {
        var reads = new AtomicInteger();
        PluginRuntimeStore store = new PluginRuntimeStore() {
            public Snapshot snapshot() {
                reads.incrementAndGet();
                throw new AssertionError("must not read store");
            }

            public Snapshot setGloballyEnabled(boolean enabled, String actor) {
                throw new AssertionError();
            }

            public Snapshot setPluginMode(String name, PluginMode mode, String actor) {
                throw new AssertionError();
            }

            public Snapshot clearPluginMode(String name, String actor) {
                throw new AssertionError();
            }
        };
        for (boolean configured : List.of(false, true)) {
            var registry = new PluginRegistry(configured, List.of(), store);
            try (var pipeline = new PluginPipeline(registry, PluginExecutionSettings.fromSystem())) {
                assertThat(pipeline.globallyEnabled(new PluginRuntimeStore.Snapshot(null, Map.of(), 0)))
                        .isEqualTo(configured);
                assertThat(pipeline.globallyEnabled(new PluginRuntimeStore.Snapshot(true, Map.of(), 1)))
                        .isTrue();
                assertThat(pipeline.globallyEnabled(new PluginRuntimeStore.Snapshot(false, Map.of(), 2)))
                        .isFalse();
            }
        }
        assertThat(reads).hasValue(0);
    }

    @Test
    void absentHookSkipsStoreButInstalledDisabledHookStillTracksRuntimeChanges() {
        class RuntimeStore implements PluginRuntimeStore {
            final AtomicInteger reads = new AtomicInteger();
            Snapshot current = new Snapshot(true, Map.of(), 0);

            public Snapshot snapshot() {
                reads.incrementAndGet();
                return current;
            }

            public Snapshot setGloballyEnabled(boolean enabled, String actor) {
                return current = new Snapshot(enabled, current.modes(), current.version() + 1);
            }

            public Snapshot setPluginMode(String name, PluginMode mode, String actor) {
                return current = new Snapshot(current.globallyEnabled(), Map.of(name, mode), current.version() + 1);
            }

            public Snapshot clearPluginMode(String name, String actor) {
                return current = new Snapshot(current.globallyEnabled(), Map.of(), current.version() + 1);
            }
        }
        RuntimeStore store = new RuntimeStore();
        PluginRegistry registry = new PluginRegistry(
                true,
                List.of(plugin("gate", PluginMode.DISABLED, 1, Set.of(PluginHook.HTTP_PRE_REQUEST), Set.of())),
                store);
        assertThat(registry.runtimePlugins(PluginHook.HTTP_POST_REQUEST)).isEmpty();
        assertThat(store.reads).hasValue(0);
        assertThat(registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST)).isEmpty();
        store.setPluginMode("gate", PluginMode.ENFORCE, "test");
        assertThat(registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST)).hasSize(1);
        store.setGloballyEnabled(false, "test");
        assertThat(registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST)).isEmpty();
        store.setGloballyEnabled(true, "test");
        assertThat(registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST)).hasSize(1);
        assertThat(store.reads).hasValue(4);
    }

    @Test
    void discoveryIsOrderedAndSearchableWithoutConfigurationExposure() {
        CleverPlugin later =
                plugin("Audit", PluginMode.PERMISSIVE, 50, Set.of(PluginHook.HTTP_POST_REQUEST), Set.of("audit"));
        CleverPlugin first = plugin(
                "PII Filter", PluginMode.ENFORCE, 10, Set.of(PluginHook.TOOL_PRE_INVOKE), Set.of("security", "pii"));
        PluginRegistry registry = new PluginRegistry(true, List.of(later, first));

        assertThat(registry.plugins()).extracting(PluginDescriptor::name).containsExactly("PII Filter", "Audit");
        assertThat(registry.search("filter", null, null, null))
                .extracting(PluginDescriptor::name)
                .containsExactly("PII Filter");
        assertThat(registry.search(null, PluginMode.PERMISSIVE, null, null))
                .extracting(PluginDescriptor::name)
                .containsExactly("Audit");
        assertThat(registry.search(null, null, PluginHook.TOOL_PRE_INVOKE, "PII"))
                .extracting(PluginDescriptor::name)
                .containsExactly("PII Filter");
    }

    @Test
    void disabledPluginIsReportedDisabled() {
        PluginRegistry registry =
                new PluginRegistry(false, List.of(plugin("Off", PluginMode.DISABLED, 1, Set.of(), Set.of())));
        assertThat(registry.globallyEnabled()).isFalse();
        assertThat(registry.plugins().getFirst().status()).isEqualTo("disabled");
    }

    private static CleverPlugin plugin(
            String name, PluginMode mode, int priority, Set<PluginHook> hooks, Set<String> tags) {
        return new CleverPlugin() {
            public String name() {
                return name;
            }

            public String description() {
                return name + " plugin";
            }

            public String author() {
                return "clever";
            }

            public String version() {
                return "1.0.0";
            }

            public PluginMode mode() {
                return mode;
            }

            public int priority() {
                return priority;
            }

            public Set<PluginHook> hooks() {
                return hooks;
            }

            public Set<String> tags() {
                return tags;
            }
        };
    }
}
