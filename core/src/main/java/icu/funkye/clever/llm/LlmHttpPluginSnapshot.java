package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.routing.Router;

import java.util.function.Supplier;

/** Binds the HTTP hook policy to the same LLM authorization and routing generation. */
public final class LlmHttpPluginSnapshot {
    private LlmHttpPluginSnapshot() {}

    public static void configure(
            Router router, PluginPipeline plugins, Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshots) {
        router.configureLlmHttpSnapshot((request, rejected) -> {
            var generation = snapshots.get();
            var runtime = generation.pluginRuntime();
            // An absent or unsupported custom runtime store retains its established path.
            if (runtime == null) return null;
            return new Router.McpHttpSelection(
                    new Router.McpHttpSnapshot(
                            generation,
                            () -> {
                                var current = snapshots.get();
                                return generation.samePolicyGeneration(current) ? generation : current;
                            },
                            plugins.globallyEnabled(runtime) ? runtime : null),
                    Router.McpMessageKind.LLM);
        });
    }
}
