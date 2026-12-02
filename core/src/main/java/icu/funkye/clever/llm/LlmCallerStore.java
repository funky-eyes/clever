package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Explicit model grants and lifecycle state for a caller token. Deleting a model removes its grants. */
public interface LlmCallerStore {
    int MAX_GRANTS = 100;

    void issue(ApiTokenRecord record, Set<String> modelIds) throws Exception;

    record Settings(long version, boolean suspended, Long revokedAt, List<String> modelIds) {}

    Settings settings(String tokenId) throws SQLException;

    void update(ApiTokenRecord record, long version, Set<String> modelIds, Boolean suspended) throws SQLException;

    record Alias(String id, String name, LlmModelNetworks networks) {
        public Alias(String id, String name) {
            this(id, name, LlmModelNetworks.NONE);
        }
    }

    List<Alias> discover(String tokenId, String team) throws SQLException;

    LlmRegistry.Route resolveGranted(String tokenId, String team, String alias) throws SQLException;

    List<LlmRegistry.Route> candidates(String tokenId, String team, String alias) throws SQLException;

    record PassthroughMount(String id, String alias, long version, LlmPassthroughMatch match) {}

    default Optional<PassthroughMount> passthroughMount(String team, String host, String path) throws SQLException {
        return Optional.empty();
    }

    default Map<String, LlmRoutingSignal> routingSignals(
            List<LlmRegistry.Route> routes, LlmRoutingSignal.Kind kind, boolean streaming) throws SQLException {
        return Map.of();
    }

    default LlmHealthStore healthStore() {
        throw new UnsupportedOperationException("LLM target health store is unavailable");
    }

    default <T> T dispatchGranted(
            String tokenId,
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            String localTokenOwner,
            UpstreamTargetPolicy targets,
            Recheck caller,
            LlmRegistry.Dispatch<T> send)
            throws Exception {
        return account == null
                ? dispatchGranted(tokenId, route, targets, caller, send)
                : dispatchGranted(tokenId, route, account, targets, caller, send);
    }

    @FunctionalInterface
    interface Recheck {
        void run() throws Exception;
    }

    <T> T dispatchGranted(
            String tokenId,
            LlmRegistry.Route route,
            UpstreamTargetPolicy targets,
            Recheck caller,
            LlmRegistry.Dispatch<T> send)
            throws Exception;

    default <T> T dispatchGranted(
            String tokenId,
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            UpstreamTargetPolicy targets,
            Recheck caller,
            LlmRegistry.Dispatch<T> send)
            throws Exception {
        if (account != null) throw new LlmProviderAccountStore.Unavailable();
        return dispatchGranted(tokenId, route, targets, caller, send);
    }
}
