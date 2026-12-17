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
            var generation = requireSnapshot(snapshots);
            var runtime = generation.pluginRuntime();
            // An absent or unsupported custom runtime store retains its established path.
            if (runtime == null) return null;
            return new Router.McpHttpSelection(
                    new Router.McpHttpSnapshot(
                            generation,
                            () -> {
                                var current = requireSnapshot(snapshots);
                                return generation.samePolicyGeneration(current) ? generation : current;
                            },
                            plugins.globallyEnabled(runtime) ? runtime : null,
                            // Only LLM requests carry a binding; it is filled in after the caller is authenticated.
                            new Router.CallerBinding(),
                            // Identity only: a caller keeps its bound identity across a publication that changed
                            // nothing but other subjects, and loses it across any other change, reverted or not.
                            identity -> requireSnapshot(snapshots).carriesSubjectIdentity(identity)),
                    Router.McpMessageKind.LLM);
        });
    }

    /** A missing snapshot is never treated as "no policy": it fails closed like an expired one. */
    private static JdbcLlmCompositeSnapshotLoader.Snapshot requireSnapshot(
            Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> snapshots) {
        var snapshot = snapshots.get();
        if (snapshot == null) throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        return snapshot;
    }
}
