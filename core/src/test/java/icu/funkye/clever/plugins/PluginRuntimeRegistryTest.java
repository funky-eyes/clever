package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class PluginRuntimeRegistryTest {
    @Test
    void runtimeGlobalAndModeOverridesApplyWithoutRebuildingRegistry() {
        AtomicReference<PluginRuntimeStore.Snapshot> state =
                new AtomicReference<>(new PluginRuntimeStore.Snapshot(null, Map.of(), 0));
        PluginRuntimeStore store = store(state);
        CleverPlugin disabled = new CleverPlugin() {
            @Override
            public String name() {
                return "dynamic";
            }

            @Override
            public PluginMode mode() {
                return PluginMode.DISABLED;
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }
        };
        PluginRegistry registry = new PluginRegistry(true, Set.of(disabled), store);

        assertThat(registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)).isEmpty();
        state.set(new PluginRuntimeStore.Snapshot(true, Map.of("dynamic", PluginMode.ENFORCE), 1));
        assertThat(registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE))
                .singleElement()
                .satisfies(runtime -> assertThat(runtime.mode()).isEqualTo(PluginMode.ENFORCE));
        assertThat(registry.plugins()).singleElement().satisfies(plugin -> {
            assertThat(plugin.mode()).isEqualTo("enforce");
            assertThat(plugin.status()).isEqualTo("enabled");
        });

        state.set(new PluginRuntimeStore.Snapshot(false, Map.of("dynamic", PluginMode.ENFORCE), 2));
        assertThat(registry.globallyEnabled()).isFalse();
        assertThat(registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)).isEmpty();
        // Installed code remains discoverable so bindings/admin APIs can be managed while execution is globally off.
        assertThat(registry.supportsToolBinding("dynamic")).isTrue();
    }

    @Test
    void storeFailureFallsBackToConfiguredState() {
        CleverPlugin enabled = new CleverPlugin() {
            @Override
            public String name() {
                return "configured";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }
        };
        PluginRuntimeStore broken = new PluginRuntimeStore() {
            @Override
            public Snapshot snapshot() {
                throw new IllegalStateException("jdbc password=secret");
            }

            @Override
            public Snapshot setGloballyEnabled(boolean e, String a) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Snapshot setPluginMode(String n, PluginMode m, String a) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Snapshot clearPluginMode(String n, String a) {
                throw new UnsupportedOperationException();
            }
        };
        PluginRegistry registry = new PluginRegistry(true, Set.of(enabled), broken);
        assertThat(registry.globallyEnabled()).isTrue();
        assertThat(registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)).hasSize(1);
    }

    private static PluginRuntimeStore store(AtomicReference<PluginRuntimeStore.Snapshot> state) {
        return new PluginRuntimeStore() {
            @Override
            public Snapshot snapshot() {
                return state.get();
            }

            @Override
            public Snapshot setGloballyEnabled(boolean enabled, String actor) {
                Snapshot old = state.get();
                Snapshot next = new Snapshot(enabled, old.modes(), old.version() + 1);
                state.set(next);
                return next;
            }

            @Override
            public Snapshot setPluginMode(String name, PluginMode mode, String actor) {
                Snapshot old = state.get();
                Snapshot next =
                        new Snapshot(old.globallyEnabled(), Map.of(name.toLowerCase(), mode), old.version() + 1);
                state.set(next);
                return next;
            }

            @Override
            public Snapshot clearPluginMode(String name, String actor) {
                Snapshot old = state.get();
                Snapshot next = new Snapshot(old.globallyEnabled(), Map.of(), old.version() + 1);
                state.set(next);
                return next;
            }
        };
    }
}
