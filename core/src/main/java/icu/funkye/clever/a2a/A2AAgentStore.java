package icu.funkye.clever.a2a;

import java.util.List;
import java.util.Optional;

/** Durable boundary for A2A agent registration, independent from the concrete storage backend. */
public interface A2AAgentStore {
    List<A2AAgentRecord> list(boolean includeInactive) throws Exception;
    Optional<A2AAgentRecord> get(String id) throws Exception;
    Optional<A2AAgentRecord> findByName(String name) throws Exception;
    A2AAgentRecord create(A2AAgentRecord agent) throws Exception;

    default A2AAgentRecord createAndEnqueueNotification(A2AAgentRecord agent) throws Exception {
        return create(agent);
    }

    A2AAgentRecord update(A2AAgentRecord agent, long expectedVersion) throws Exception;

    default A2AAgentRecord updateAndEnqueueNotification(A2AAgentRecord agent, long expectedVersion)
            throws Exception {
        return update(agent, expectedVersion);
    }

    boolean delete(String id) throws Exception;

    /** Delete only the exact authorized version. JDBC implementations also fence Virtual Server associations. */
    default boolean deleteIfVersion(String id, long expectedVersion) throws Exception {
        Optional<A2AAgentRecord> current = get(id);
        if (current.isEmpty()) return false;
        if (current.get().version() != expectedVersion) {
            throw new IllegalStateException(
                    "A2A agent version conflict before delete: id=" + id
                            + ", expectedVersion=" + expectedVersion
                            + ", actualVersion=" + current.get().version());
        }
        return delete(id);
    }

    default boolean deleteIfVersionAndEnqueueNotification(A2AAgentRecord agent) throws Exception {
        return deleteIfVersion(agent.id(), agent.version());
    }

    default boolean supportsTransactionalNotifications() { return false; }
}
