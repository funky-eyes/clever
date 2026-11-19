package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class PluginPipelineAgentBindingTest {
    @Test
    void bindingActivatesDisabledPluginAndPassesConfig() throws Exception {
        BoundPlugin plugin = new BoundPlugin(false);
        FakeStore store = new FakeStore(binding(PluginMode.ENFORCE, "fail", "{\"tag\":\"bound\"}"));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofSeconds(1)),
                null,
                store)) {
            ObjectNode params = JsonNodeFactory.instance.objectNode().put("input", "x");
            AgentInvocationInput result = pipeline.beforeAgent(
                    "id-1",
                    "finance-agent",
                    "team-a",
                    params,
                    JsonNodeFactory.instance.objectNode(),
                    Principal.bootstrap(),
                    "server",
                    "model");
            assertThat(result.parameters().path("tag").asText()).isEqualTo("bound");
        }
    }

    @Test
    void exactDisabledBindingSuppressesGlobalPlugin() throws Exception {
        BoundPlugin global = new BoundPlugin(true);
        FakeStore store = new FakeStore(binding(PluginMode.DISABLED, "fail", "{}"));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(global)),
                new PluginExecutionSettings(Duration.ofSeconds(1)),
                null,
                store)) {
            AgentInvocationInput result = pipeline.beforeAgent(
                    "id-1",
                    "finance-agent",
                    "team-a",
                    JsonNodeFactory.instance.objectNode(),
                    JsonNodeFactory.instance.objectNode(),
                    Principal.bootstrap(),
                    "server",
                    "model");
            assertThat(result.parameters().has("global")).isFalse();
        }
    }

    @Test
    void disableOnErrorPersistsDisableAndContinues() throws Exception {
        BoundPlugin plugin = new BoundPlugin(false, true);
        FakeStore store = new FakeStore(binding(PluginMode.ENFORCE, "disable", "{}"));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofSeconds(1)),
                null,
                store)) {
            pipeline.beforeAgent(
                    "id-1",
                    "finance-agent",
                    "team-a",
                    JsonNodeFactory.instance.objectNode(),
                    JsonNodeFactory.instance.objectNode(),
                    Principal.bootstrap(),
                    "server",
                    "model");
            assertThat(store.disabled.get()).isTrue();
        }
    }

    private static A2AAgentPluginBindingStore.Binding binding(PluginMode mode, String onError, String config) {
        return new A2AAgentPluginBindingStore.Binding(
                "binding-1",
                "team-a",
                "finance-agent",
                "BoundAgentPlugin",
                mode,
                25,
                config,
                onError,
                null,
                1,
                "a",
                1,
                "a",
                1);
    }

    private static final class BoundPlugin implements CleverPlugin {
        private final boolean globallyEnabled;
        private final boolean fail;

        private BoundPlugin(boolean globallyEnabled) {
            this(globallyEnabled, false);
        }

        private BoundPlugin(boolean globallyEnabled, boolean fail) {
            this.globallyEnabled = globallyEnabled;
            this.fail = fail;
        }

        @Override
        public String name() {
            return "BoundAgentPlugin";
        }

        @Override
        public Set<PluginHook> hooks() {
            return Set.of(PluginHook.AGENT_PRE_INVOKE);
        }

        @Override
        public PluginMode mode() {
            return globallyEnabled ? PluginMode.ENFORCE : PluginMode.DISABLED;
        }

        @Override
        public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context, JsonNode config) {
            if (fail) throw new IllegalStateException("secret failure");
            ObjectNode payload = context.mutablePayload();
            if (globallyEnabled) ((ObjectNode) payload.get("parameters")).put("global", true);
            if (config != null && config.has("tag"))
                ((ObjectNode) payload.get("parameters"))
                        .put("tag", config.get("tag").asText());
            return PluginDecision.allow(payload);
        }
    }

    private static final class FakeStore implements A2AAgentPluginBindingStore {
        private final Binding binding;
        private final AtomicBoolean disabled = new AtomicBoolean();

        private FakeStore(Binding binding) {
            this.binding = binding;
        }

        @Override
        public Binding upsert(Seed seed, String actor) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Binding> list(String teamId, String bindingReferenceId) {
            return List.of(binding);
        }

        @Override
        public List<Binding> resolve(String teamId, String agentName) {
            return List.of(binding);
        }

        @Override
        public Optional<Binding> findById(String id) {
            return Optional.of(binding);
        }

        @Override
        public Optional<Binding> deleteById(String id) {
            return Optional.of(binding);
        }

        @Override
        public List<Binding> deleteByReference(String ref) {
            return List.of(binding);
        }

        @Override
        public Optional<Binding> disableById(String id, String actor) {
            disabled.set(true);
            return Optional.of(binding);
        }
    }
}
