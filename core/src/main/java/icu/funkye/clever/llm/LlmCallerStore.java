package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/** Explicit grants are immutable for the lifetime of a token. Deleting a model removes its grants. */
public interface LlmCallerStore {
    int MAX_GRANTS = 100;

    void issue(ApiTokenRecord record, Set<String> modelIds) throws Exception;

    List<String> grantedIds(String tokenId) throws SQLException;

    record Alias(String id, String name) {}

    List<Alias> discover(String tokenId, String team) throws SQLException;

    LlmRegistry.Route resolveGranted(String tokenId, String team, String alias) throws SQLException;

    List<LlmRegistry.Route> candidates(String tokenId, String team, String alias) throws SQLException;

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
}
