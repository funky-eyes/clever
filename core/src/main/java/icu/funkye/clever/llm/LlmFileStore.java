package icu.funkye.clever.llm;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Durable ownership of provider files. File bytes stay with the provider. */
public interface LlmFileStore {
    int MAX_LOOKUP_IDS = 16;

    record Entry(
            String id,
            String teamId,
            String alias,
            String modelId,
            String providerId,
            long providerVersion,
            String upstreamId,
            String filename,
            String purpose,
            long bytes,
            long createdAt,
            String status,
            Long expiresAt) {}

    record Page(List<Entry> data, boolean hasMore) {
        public Page {
            data = List.copyOf(data);
        }
    }

    void insert(Entry file) throws SQLException;

    /** Background-only conflict check for a provider's file identifier. */
    default boolean hasFileBinding(String providerId, String upstreamId) throws SQLException {
        throw new UnsupportedOperationException();
    }

    /** Loads an ownership binding. The caller must verify the current alias and provider before dispatch. */
    Optional<Entry> find(String teamId, String id) throws SQLException;

    /** Resolves the exact ownership binding and current Files grant together. */
    default Optional<Entry> findVisible(String teamId, String callerId, String id) throws SQLException {
        return Optional.ofNullable(findVisible(teamId, callerId, Set.of(id)).get(id));
    }

    /** Reads the current visibility of a bounded set in one storage snapshot. */
    default Map<String, Entry> findVisible(String teamId, String callerId, Set<String> ids) throws SQLException {
        return Map.of();
    }

    /** Checks that a generated file's source job is currently visible. An existing ordinary upload has no job to check. */
    boolean originVisible(String teamId, String callerId, String id) throws SQLException;

    /** Returns currently authorized file metadata. An invisible or unknown cursor throws NoSuchElementException. */
    Page list(String teamId, String callerId, String purpose, String after, boolean ascending, int limit)
            throws SQLException;

    boolean remove(String teamId, String id) throws SQLException;
}
