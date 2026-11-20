package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import icu.funkye.clever.auth.Principal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginPipelineRuntimeReadTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @Test
    void absentHooksWithoutApplicableBindingsDoNotReadRuntimeState() throws Exception {
        CountingRuntime runtime = new CountingRuntime(true);
        try (PluginPipeline pipeline = pipeline(runtime, plugin(Set.of(PluginHook.HTTP_PRE_REQUEST)), null, null)) {
            pipeline.beforeTool("tool", JSON.objectNode(), Principal.bootstrap(), "server", "model");
            pipeline.beforeAgent(
                    "agent", JSON.objectNode(), JSON.objectNode(), Principal.bootstrap(), "server", "model");
        }
        assertThat(runtime.reads).hasValue(0);
    }

    @Test
    void installedHooksReadRuntimeOnceAndHonorGlobalDisable() throws Exception {
        CountingRuntime runtime = new CountingRuntime(true);
        CleverPlugin plugin = plugin(Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.AGENT_PRE_INVOKE));
        try (PluginPipeline pipeline = pipeline(runtime, plugin, null, null)) {
            assertThatThrownBy(() ->
                            pipeline.beforeTool("tool", JSON.objectNode(), Principal.bootstrap(), "server", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("denied");
            assertThatThrownBy(() -> pipeline.beforeAgent(
                            "agent", JSON.objectNode(), JSON.objectNode(), Principal.bootstrap(), "server", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("denied");
            assertThat(runtime.reads).hasValue(2);
            runtime.enabled = false;
            pipeline.beforeTool("tool", JSON.objectNode(), Principal.bootstrap(), "server", "model");
            pipeline.beforeAgent(
                    "agent", JSON.objectNode(), JSON.objectNode(), Principal.bootstrap(), "server", "model");
            assertThat(runtime.reads).hasValue(4);
        }
    }

    @Test
    void missingEnforcingTeamBindingsStillFailClosedAndGlobalDisableSkipsBindings() throws Exception {
        CountingRuntime runtime = new CountingRuntime(true);
        ToolBindings tools = new ToolBindings();
        AgentBindings agents = new AgentBindings();
        try (PluginPipeline pipeline = pipeline(runtime, plugin(Set.of(PluginHook.HTTP_PRE_REQUEST)), tools, agents)) {
            assertThatThrownBy(() -> pipeline.beforeTool(
                            "tool", JSON.objectNode(), Principal.bootstrap(), "server", "model", "team"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("Bound tool plugin is unavailable");
            assertThatThrownBy(() -> pipeline.beforeAgent(
                            "id",
                            "agent",
                            "team",
                            JSON.objectNode(),
                            JSON.objectNode(),
                            Principal.bootstrap(),
                            "server",
                            "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("Bound A2A plugin is unavailable");
            assertThat(runtime.reads).hasValue(2);
            assertThat(tools.reads).hasValue(1);
            assertThat(agents.reads).hasValue(1);
            runtime.enabled = false;
            pipeline.beforeTool("tool", JSON.objectNode(), Principal.bootstrap(), "server", "model", "team");
            pipeline.beforeAgent(
                    "id",
                    "agent",
                    "team",
                    JSON.objectNode(),
                    JSON.objectNode(),
                    Principal.bootstrap(),
                    "server",
                    "model");
            assertThat(runtime.reads).hasValue(4);
            assertThat(tools.reads).hasValue(1);
            assertThat(agents.reads).hasValue(1);
        }
    }

    private static PluginPipeline pipeline(
            CountingRuntime runtime, CleverPlugin plugin, ToolBindings tools, AgentBindings agents) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin), runtime),
                new PluginExecutionSettings(Duration.ofSeconds(1)),
                tools,
                agents);
    }

    private static CleverPlugin plugin(Set<PluginHook> hooks) {
        return new CleverPlugin() {
            public String name() {
                return "test";
            }

            public Set<PluginHook> hooks() {
                return hooks;
            }

            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                return PluginDecision.deny("denied");
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                return PluginDecision.deny("denied");
            }
        };
    }

    private static final class CountingRuntime implements PluginRuntimeStore {
        final AtomicInteger reads = new AtomicInteger();
        boolean enabled;

        CountingRuntime(boolean enabled) {
            this.enabled = enabled;
        }

        public Snapshot snapshot() {
            reads.incrementAndGet();
            return new Snapshot(enabled, Map.of(), 1);
        }

        public Snapshot setGloballyEnabled(boolean enabled, String actor) {
            throw new UnsupportedOperationException();
        }

        public Snapshot setPluginMode(String name, PluginMode mode, String actor) {
            throw new UnsupportedOperationException();
        }

        public Snapshot clearPluginMode(String name, String actor) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class ToolBindings implements ToolPluginBindingStore {
        final AtomicInteger reads = new AtomicInteger();

        public List<Binding> resolve(Set<String> teams, String name) {
            reads.incrementAndGet();
            return List.of(new Binding(
                    "id", "team", "tool", "missing", PluginMode.ENFORCE, 1, "{}", null, 1, "actor", 1, "actor", 1));
        }

        public List<Binding> upsert(List<Seed> seeds, List<PruneScope> scopes, String actor) {
            throw new UnsupportedOperationException();
        }

        public List<Binding> list(String team, String reference) {
            throw new UnsupportedOperationException();
        }

        public Optional<Binding> deleteById(String id) {
            throw new UnsupportedOperationException();
        }

        public List<Binding> deleteByReference(String reference) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class AgentBindings implements A2AAgentPluginBindingStore {
        final AtomicInteger reads = new AtomicInteger();

        public List<Binding> resolve(String team, String name) {
            reads.incrementAndGet();
            return List.of(new Binding(
                    "id",
                    "team",
                    "agent",
                    "missing",
                    PluginMode.ENFORCE,
                    1,
                    "{}",
                    "fail",
                    null,
                    1,
                    "actor",
                    1,
                    "actor",
                    1));
        }

        public Binding upsert(Seed seed, String actor) {
            throw new UnsupportedOperationException();
        }

        public List<Binding> list(String team, String reference) {
            throw new UnsupportedOperationException();
        }

        public Optional<Binding> findById(String id) {
            throw new UnsupportedOperationException();
        }

        public Optional<Binding> deleteById(String id) {
            throw new UnsupportedOperationException();
        }

        public List<Binding> deleteByReference(String reference) {
            throw new UnsupportedOperationException();
        }

        public Optional<Binding> disableById(String id, String actor) {
            throw new UnsupportedOperationException();
        }
    }
}
