package icu.funkye.clever.llm;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Durable provider affinity, input ownership and last verified public state of asynchronous LLM jobs. */
public interface LlmJobStore {
    record Input(String publicId, String upstreamId, String alias, String modelId) {}

    /** Provider-reported usage is nullable. The trained model's provider name is private to the binding. */
    record Snapshot(
            String json,
            String status,
            boolean terminal,
            Long inputTokens,
            Long outputTokens,
            Long trainedTokens,
            String trainedModel) {
        public Snapshot {
            if (json.getBytes(StandardCharsets.UTF_8).length > 60 * 1024)
                throw new IllegalArgumentException("Job snapshot exceeds the maximum size");
        }
    }

    record Entry(
            String id,
            String kind,
            String teamId,
            String callerId,
            String alias,
            String modelId,
            String providerId,
            long providerVersion,
            String providerModel,
            String upstreamId,
            Map<String, Input> inputs,
            long createdAt,
            long revision,
            Snapshot snapshot) {
        public Entry {
            inputs = Map.copyOf(inputs);
            if (inputs.isEmpty() && !"video".equals(kind)) throw new IllegalArgumentException("Job input is required");
        }
    }

    record Page(List<Entry> data, boolean hasMore) {
        public Page {
            data = List.copyOf(data);
        }
    }

    void insert(Entry job, List<LlmFileStore.Entry> outputs) throws SQLException;

    default void insert(Entry job) throws SQLException {
        insert(job, List.of());
    }

    /** Team-owned binding for subsequent grant/rotation checks. This lookup alone does not authorize delivery. */
    Optional<Entry> findBound(String teamId, String kind, String id) throws SQLException;

    /** Background-only conflict check for a provider's video identifier. */
    default boolean hasVideoBinding(String providerId, String upstreamId) throws SQLException {
        throw new UnsupportedOperationException();
    }

    /** Background-only conflict check for a provider job identifier. */
    default boolean hasJobBinding(String kind, String providerId, String upstreamId) throws SQLException {
        throw new UnsupportedOperationException();
    }

    Optional<Entry> find(String teamId, String callerId, String kind, String id) throws SQLException;

    /** Newest first. A cursor must itself be currently visible to this caller for this kind. */
    Page list(String teamId, String callerId, String kind, String after, int limit) throws SQLException;

    /** Includes deleted outputs whose original job/file binding still exists. */
    boolean knowsOutput(String teamId, String jobId, String publicId, String upstreamId) throws SQLException;

    void rememberEvents(String teamId, String jobId, Map<String, String> publicToNative) throws SQLException;

    Optional<String> eventCursor(String teamId, String jobId, String publicId) throws SQLException;

    /** Atomically publish a snapshot and its output file bindings. The first terminal snapshot is immutable. */
    Entry update(Entry observed, Snapshot value, List<LlmFileStore.Entry> outputs) throws SQLException;

    default Entry update(Entry observed, Snapshot value) throws SQLException {
        return update(observed, value, List.of());
    }
}
